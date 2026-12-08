package com.aibyjohannes.alfred.core.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSkillSpecTest {
    @Test
    fun `validateName enforces agentskills io Unicode lowercase hyphen rules`() {
        assertTrue(AgentSkillSpec.validateName("pdf-processing", "pdf-processing").isEmpty())
        assertTrue(AgentSkillSpec.validateName("bücher-suche", "bücher-suche").isEmpty())
        assertTrue(AgentSkillSpec.validateName("a1-b2", "a1-b2").isEmpty())

        assertTrue(AgentSkillSpec.validateName("PDF-Processing").isNotEmpty())
        assertTrue(AgentSkillSpec.validateName("-leading").isNotEmpty())
        assertTrue(AgentSkillSpec.validateName("trailing-").isNotEmpty())
        assertTrue(AgentSkillSpec.validateName("double--hyphen").isNotEmpty())
        assertTrue(AgentSkillSpec.validateName("under_score").isNotEmpty())
        assertTrue(AgentSkillSpec.validateName("a".repeat(65)).isNotEmpty())
        assertTrue(AgentSkillSpec.validateName("my-skill", "other-folder").isNotEmpty())
    }

    @Test
    fun `validateStrict checks optional spec fields and rejects unknown top-level keys`() {
        val valid = """
            ---
            name: repo-audit
            description: Audit repositories for policy issues. Use when reviewing repo hygiene.
            license: Apache-2.0
            compatibility: Requires git in PATH.
            metadata:
              author: example-org
              version: "1.0"
            allowed-tools: Bash(git:*) Read
            ---

            # Repo Audit
        """.trimIndent()
        assertEquals(emptyList<String>(), AgentSkillSpec.validateStrict(valid, parentDirName = "repo-audit"))

        val withUnknownField = """
            ---
            name: repo-audit
            description: Valid description
            author: should-be-inside-metadata
            ---
        """.trimIndent()
        assertTrue(
            AgentSkillSpec.validateStrict(withUnknownField, "repo-audit")
                .any { "Unexpected fields" in it && "author" in it }
        )

        val withNonStringMetadataValue = """
            ---
            name: repo-audit
            description: Valid description
            metadata:
              version: 1.0
            ---
        """.trimIndent()
        assertTrue(
            AgentSkillSpec.validateStrict(withNonStringMetadataValue, "repo-audit")
                .any { "metadata" in it }
        )

        val withLongCompatibility = """
            ---
            name: repo-audit
            description: Valid description
            compatibility: ${"x".repeat(501)}
            ---
        """.trimIndent()
        assertTrue(
            AgentSkillSpec.validateStrict(withLongCompatibility, "repo-audit")
                .any { "Compatibility exceeds 500" in it }
        )

        val withNonStringName = """
            ---
            name: 123
            description: Valid description
            ---
        """.trimIndent()
        assertTrue(
            AgentSkillSpec.validateStrict(withNonStringName)
                .any { "Field 'name' must be a string" in it }
        )
    }

    @Test
    fun `splitFrontmatter handles BOM CR endings trailing spaces and EOF closing delimiter`() {
        val raw = "\uFEFF---  \rname: eof-skill\rdescription: No trailing newline\r---"
        val split = AgentSkillSpec.splitFrontmatter(raw)
        assertNotNull(split)
        assertEquals("name: eof-skill\ndescription: No trailing newline", split!!.frontmatter)
        assertEquals("", split.body)
    }

    @Test
    fun `parseForDiscovery recovers unquoted colons warns on mismatches and filters opt-out skills`() {
        val malformedColons = """
            ---
            name: pdf-helper
            description: Use this skill when: the user asks about PDFs
            ---

            Read PDFs carefully.
        """.trimIndent()
        val recovered = AgentSkillSpec.parseForDiscovery(malformedColons, "pdf-helper", "skills/pdf-helper/SKILL.md")
        assertTrue(recovered is SkillDiscoveryResult.Loaded)
        val loaded = (recovered as SkillDiscoveryResult.Loaded).document
        assertEquals("pdf-helper", loaded.summary.name)
        assertEquals("Use this skill when: the user asks about PDFs", loaded.summary.description)
        assertTrue(loaded.summary.warnings.any { "unquoted colons" in it })

        val mismatchedDir = """
            ---
            name: declared-name
            description: Valid description
            ---
            Body
        """.trimIndent()
        val mismatched = AgentSkillSpec.parseForDiscovery(mismatchedDir, "different-folder")
        assertTrue(mismatched is SkillDiscoveryResult.Loaded)
        val mismatchedDoc = (mismatched as SkillDiscoveryResult.Loaded).document
        assertEquals("declared-name", mismatchedDoc.summary.name)
        assertTrue(mismatchedDoc.summary.warnings.any { "must match" in it })

        val optedOut = """
            ---
            name: manual-only
            description: Only run when invoked directly
            disable-model-invocation: true
            ---
            Body
        """.trimIndent()
        assertTrue(AgentSkillSpec.parseForDiscovery(optedOut, "manual-only") is SkillDiscoveryResult.Filtered)

        val missingDescription = """
            ---
            name: no-desc
            ---
            Body
        """.trimIndent()
        assertTrue(AgentSkillSpec.parseForDiscovery(missingDescription, "no-desc") is SkillDiscoveryResult.Invalid)
    }

    @Test
    fun `buildSkillDocument emits strictly valid YAML including optional fields and special characters`() {
        val doc = AgentSkillSpec.buildSkillDocument(
            name = "meeting-prep",
            description = "Prepare notes: review agenda & goals",
            instructions = "# Meeting Prep\n\nFollow the checklist.",
            options = SkillSpecOptions(
                license = "Apache-2.0",
                compatibility = "Requires network access",
                metadata = linkedMapOf("author" to "johannes", "version" to "1.0"),
                allowedTools = "Read WebSearchTool"
            )
        )

        assertEquals(emptyList<String>(), AgentSkillSpec.validateStrict(doc, parentDirName = "meeting-prep"))
        val loaded = (AgentSkillSpec.parseForDiscovery(doc, "meeting-prep") as SkillDiscoveryResult.Loaded).document
        assertEquals("Prepare notes: review agenda & goals", loaded.summary.description)
        assertEquals("Apache-2.0", loaded.summary.license)
        assertEquals("Requires network access", loaded.summary.compatibility)
        assertEquals(mapOf("author" to "johannes", "version" to "1.0"), loaded.summary.metadata)
        assertEquals("Read WebSearchTool", loaded.summary.allowedTools)
    }

    @Test
    fun `rewriteTopLevelName preserves nested metadata name keys`() {
        val original = """
            ---
            metadata:
              name: keep-this-nested-value
              version: "1.0"
            name: old-skill
            description: Keep everything else
            ---

            # Body
        """.trimIndent()

        val rewritten = AgentSkillSpec.rewriteTopLevelName(original, "new-skill")

        assertTrue(rewritten.contains("  name: keep-this-nested-value"))
        assertTrue(rewritten.contains("\nname: new-skill\n"))
        assertEquals(emptyList<String>(), AgentSkillSpec.validateStrict(rewritten, parentDirName = "new-skill"))
    }

    @Test
    fun `formatSkillsCatalog escapes XML special characters`() {
        val catalog = AgentSkillSpec.formatSkillsCatalog(
            skills = listOf(
                SkillSummary(
                    id = "notes",
                    name = "notes",
                    description = "Draft <clean> notes & \"summaries\""
                )
            ),
            readSkillTool = "ReadSkillTool",
            readReferenceTool = "ReadSkillReferenceTool",
            managementTools = listOf("CreateSkillTool", "UpdateSkillTool")
        )

        assertTrue(catalog.contains("<available_skills>"))
        assertTrue(catalog.contains("<name>notes</name>"))
        assertTrue(catalog.contains("<description>Draft &lt;clean&gt; notes &amp; &quot;summaries&quot;</description>"))
        assertTrue(catalog.contains("</available_skills>"))
    }
}

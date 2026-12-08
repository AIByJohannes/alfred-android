package com.aibyjohannes.alfred.data.local

import com.aibyjohannes.alfred.core.skills.AgentSkillSpec
import com.aibyjohannes.alfred.core.skills.SkillSpecOptions
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StorageSkillClientTest {
    @Test
    fun `discovers valid and lenient skills while skipping invalid or opted-out entries`() = runTest {
        val root = Files.createTempDirectory("alfred-skills").toFile()
        val storage = FileChatHistoryStorage(root)
        storage.writeText(
            listOf("skills", "meeting-prep", "SKILL.md"),
            "---\nname: meeting-prep\ndescription: Prepare for meetings\n---\n\nFollow the agenda."
        )
        storage.writeText(
            listOf("skills", "wrong-folder", "SKILL.md"),
            "---\nname: another-name\ndescription: Leniently loaded despite folder mismatch\n---\nBody"
        )
        storage.writeText(
            listOf("skills", "colon-yaml", "SKILL.md"),
            "---\nname: colon-yaml\ndescription: Use when: user needs YAML recovery\n---\nBody"
        )
        storage.writeText(
            listOf("skills", "hidden-skill", "SKILL.md"),
            "---\nname: hidden-skill\ndescription: Opted out\ndisable-model-invocation: true\n---\nBody"
        )
        storage.writeText(listOf("skills", "missing-frontmatter", "SKILL.md"), "Instructions only")
        storage.writeText(
            listOf("skills", "missing-description", "SKILL.md"),
            "---\nname: missing-description\n---\nNo description"
        )

        val result = StorageSkillClient(storage).listSkills().getOrThrow()

        assertEquals(listOf("another-name", "colon-yaml", "meeting-prep"), result.map { it.name })
        assertEquals("Prepare for meetings", result.single { it.name == "meeting-prep" }.description)
        assertTrue(result.single { it.name == "another-name" }.warnings.isNotEmpty())
        assertTrue(result.single { it.name == "colon-yaml" }.warnings.isNotEmpty())
    }

    @Test
    fun `refreshes externally edited skill metadata`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-refresh").toFile()
        val storage = FileChatHistoryStorage(root)
        val path = listOf("skills", "writer", "SKILL.md")
        storage.writeText(path, "---\nname: writer\ndescription: First description\n---\nBody")
        val client = StorageSkillClient(storage)
        assertEquals("First description", client.listSkills().getOrThrow().single().description)

        storage.writeText(path, "---\nname: writer\ndescription: Updated description\n---\nBody")

        assertEquals("Updated description", client.listSkills().getOrThrow().single().description)
    }

    @Test
    fun `readSkill wraps instructions and enumerates bundled resources without eager loading`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-read").toFile()
        val storage = FileChatHistoryStorage(root)
        val skill = """
            ---
            name: researcher
            description: Research topics
            compatibility: Requires internet access
            license: MIT
            ---

            Read references/source.md
        """.trimIndent()
        storage.writeText(listOf("skills", "researcher", "SKILL.md"), skill)
        storage.writeText(listOf("skills", "researcher", "references", "source.md"), "Source details")
        storage.writeText(listOf("skills", "researcher", "assets", "schema.json"), "{\"ok\":true}")
        storage.writeText(listOf("skills", "researcher", "scripts", "extract.py"), "print('hi')")
        val client = StorageSkillClient(storage)

        val activated = client.readSkill("researcher").getOrThrow()

        assertTrue(activated.startsWith("<skill_content name=\"researcher\">"))
        assertTrue(activated.contains("Read references/source.md"))
        assertTrue(activated.contains("Compatibility: Requires internet access"))
        assertTrue(activated.contains("License: MIT"))
        assertTrue(activated.contains("Skill directory: skills/researcher"))
        assertTrue(activated.contains("<file>assets/schema.json</file>"))
        assertTrue(activated.contains("<file>references/source.md</file>"))
        assertTrue(activated.contains("<file>scripts/extract.py</file>"))
        assertFalse(activated.contains("Source details"))
        assertEquals("Source details", client.readReference("researcher", "references/source.md").getOrThrow())
        assertEquals("{\"ok\":true}", client.readReference("researcher", "assets/schema.json").getOrThrow())
        assertEquals("print('hi')", client.readReference("researcher", "scripts/extract.py").getOrThrow())
    }

    @Test
    fun `rejects traversal binary files and oversized documents`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-safe").toFile()
        val storage = FileChatHistoryStorage(root)
        storage.writeText(
            listOf("skills", "safe-skill", "SKILL.md"),
            "---\nname: safe-skill\ndescription: Safe skill\n---\nBody"
        )
        storage.writeText(listOf("skills", "safe-skill", "large.txt"), "x".repeat(128 * 1024 + 1))
        storage.writeText(listOf("skills", "safe-skill", "assets", "image.png"), "not-text")
        storage.writeText(listOf("skills", "safe-skill", "assets", "nul.dat"), "abc\u0000def")
        val client = StorageSkillClient(storage)

        assertTrue(client.readReference("safe-skill", "../secret.md").isFailure)
        assertTrue(client.readReference("safe-skill", "assets/image.png").isFailure)
        assertTrue(client.readReference("safe-skill", "assets/nul.dat").isFailure)
        assertTrue(client.readReference("safe-skill", "large.txt").isFailure)
    }

    @Test
    fun `missing skills directory is created and returns empty catalog`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-empty").toFile()

        val result = StorageSkillClient(FileChatHistoryStorage(root)).listSkills().getOrThrow()

        assertTrue(result.isEmpty())
        assertTrue(root.resolve("skills").isDirectory)
    }

    @Test
    fun `creates valid skill with optional spec fields and lists it immediately`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-create").toFile()
        val client = StorageSkillClient(FileChatHistoryStorage(root))

        val result = client.createSkill(
            skillId = "writing-docs",
            description = "Write project documentation. Use when drafting guides.",
            instructions = "# Writing Docs\n\nFollow the local style.",
            options = SkillSpecOptions(
                license = "Apache-2.0",
                compatibility = "Works offline",
                metadata = mapOf("author" to "johannes", "version" to "1.0"),
                allowedTools = "Read"
            )
        )

        assertTrue(result.isSuccess)
        val summary = client.listSkills().getOrThrow().single()
        assertEquals("writing-docs", summary.name)
        assertEquals("Apache-2.0", summary.license)
        assertEquals("Works offline", summary.compatibility)
        assertEquals(mapOf("author" to "johannes", "version" to "1.0"), summary.metadata)
        assertEquals("Read", summary.allowedTools)
        assertTrue(summary.warnings.isEmpty())

        val rawFile = File(root, "skills/writing-docs/SKILL.md").readText()
        assertEquals(emptyList<String>(), AgentSkillSpec.validateStrict(rawFile, parentDirName = "writing-docs"))
    }

    @Test
    fun `createSkill rejects duplicate invalid names empty description invalid options and oversized skills`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-create-invalid").toFile()
        val client = StorageSkillClient(FileChatHistoryStorage(root))
        assertTrue(client.createSkill("valid-skill", "Valid description", "Body").isSuccess)

        assertTrue(client.createSkill("valid-skill", "Duplicate", "Body").isFailure)
        assertTrue(client.createSkill("InvalidSkill", "Invalid id", "Body").isFailure)
        assertTrue(client.createSkill("bad--name", "Double hyphen", "Body").isFailure)
        assertTrue(client.createSkill("empty-description", "   ", "Body").isFailure)
        assertTrue(
            client.createSkill(
                "long-compat",
                "Valid",
                "Body",
                SkillSpecOptions(compatibility = "x".repeat(501))
            ).isFailure
        )
        assertTrue(client.createSkill("large-skill", "Large", "x".repeat(128 * 1024 + 1)).isFailure)
    }

    @Test
    fun `updates existing skill frontmatter and body while preserving bundled resources`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-update").toFile()
        val client = StorageSkillClient(FileChatHistoryStorage(root))
        client.createSkill("guide-writer", "Initial description", "# Old Body").getOrThrow()
        client.writeReference("guide-writer", "references/style.md", "Style rules").getOrThrow()

        val result = client.updateSkill(
            skillId = "guide-writer",
            description = "Updated description for guides",
            instructions = "# New Body\n\nSee references/style.md.",
            options = SkillSpecOptions(license = "MIT")
        )

        assertTrue(result.isSuccess)
        val summary = client.listSkills().getOrThrow().single()
        assertEquals("Updated description for guides", summary.description)
        assertEquals("MIT", summary.license)
        val activated = client.readSkill("guide-writer").getOrThrow()
        assertTrue(activated.contains("# New Body"))
        assertTrue(activated.contains("<file>references/style.md</file>"))
        assertEquals("Style rules", client.readReference("guide-writer", "references/style.md").getOrThrow())
    }

    @Test
    fun `renames skill updates top-level frontmatter preserves metadata name and references`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-rename").toFile()
        val storage = FileChatHistoryStorage(root)
        val client = StorageSkillClient(storage)
        storage.writeText(
            listOf("skills", "old-skill", "SKILL.md"),
            "---\nmetadata:\n  name: nested-value\nname: old-skill\ndescription: Old description\n---\n\nRead references/guide.md"
        )
        client.writeReference("old-skill", "references/guide.md", "Reference text").getOrThrow()

        val result = client.renameSkill("old-skill", "new-skill")

        assertTrue(result.isSuccess)
        assertFalse(File(root, "skills/old-skill").exists())
        val summary = client.listSkills().getOrThrow().single()
        assertEquals("new-skill", summary.name)
        assertEquals("nested-value", summary.metadata["name"])
        assertEquals("Reference text", client.readReference("new-skill", "references/guide.md").getOrThrow())
    }

    @Test
    fun `renameSkill rejects missing source and destination collisions`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-rename-invalid").toFile()
        val client = StorageSkillClient(FileChatHistoryStorage(root))
        client.createSkill("source-skill", "Source", "Body").getOrThrow()
        client.createSkill("target-skill", "Target", "Body").getOrThrow()

        assertTrue(client.renameSkill("missing-skill", "new-skill").isFailure)
        assertTrue(client.renameSkill("source-skill", "target-skill").isFailure)
        assertTrue(client.renameSkill("source-skill", "InvalidSkill").isFailure)
    }

    @Test
    fun `writes valid bundled resources and rejects root scripts binary files and SKILL md overwrites`() = runTest {
        val root = Files.createTempDirectory("alfred-skills-reference-write").toFile()
        val client = StorageSkillClient(FileChatHistoryStorage(root))
        client.createSkill("safe-skill", "Safe skill", "Read references/guide.md").getOrThrow()

        assertTrue(client.writeReference("safe-skill", "references/guide.md", "Guide").isSuccess)
        assertTrue(client.writeReference("safe-skill", "assets/template.json", "{\"a\":1}").isSuccess)
        assertTrue(client.writeReference("safe-skill", "scripts/helper.py", "print(1)").isSuccess)
        assertTrue(client.writeReference("safe-skill", "notes.txt", "Notes").isSuccess)
        assertEquals("Guide", client.readReference("safe-skill", "references/guide.md").getOrThrow())
        assertEquals("{\"a\":1}", client.readReference("safe-skill", "assets/template.json").getOrThrow())
        assertEquals("print(1)", client.readReference("safe-skill", "scripts/helper.py").getOrThrow())
        assertEquals("Notes", client.readReference("safe-skill", "notes.txt").getOrThrow())

        assertTrue(client.writeReference("safe-skill", "../secret.md", "No").isFailure)
        assertTrue(client.writeReference("safe-skill", "/absolute.md", "No").isFailure)
        assertTrue(client.writeReference("safe-skill", "references\\guide.md", "No").isFailure)
        assertTrue(client.writeReference("safe-skill", "script.sh", "No root scripts").isFailure)
        assertTrue(client.writeReference("safe-skill", "helper.py", "No root scripts").isFailure)
        assertTrue(client.writeReference("safe-skill", "assets/photo.png", "No binaries").isFailure)
        assertTrue(client.writeReference("safe-skill", "SKILL.md", "No").isFailure)
        assertTrue(client.writeReference("safe-skill", "skill.md", "No").isFailure)
        assertTrue(client.writeReference("safe-skill", "large.txt", "x".repeat(128 * 1024 + 1)).isFailure)
    }
}

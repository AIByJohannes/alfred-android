package com.aibyjohannes.alfred.data.local

import com.aibyjohannes.alfred.core.skills.AgentSkillSpec
import com.aibyjohannes.alfred.core.skills.ParsedSkillDocument
import com.aibyjohannes.alfred.core.skills.SkillClient
import com.aibyjohannes.alfred.core.skills.SkillDiscoveryResult
import com.aibyjohannes.alfred.core.skills.SkillSpecOptions
import com.aibyjohannes.alfred.core.skills.SkillSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class StorageSkillClient(
    private val storage: ChatHistoryStorage
) : SkillClient {
    private data class DiscoveredSkill(
        val directoryName: String,
        val skillFileName: String,
        val document: ParsedSkillDocument
    )

    override suspend fun listSkills(): Result<List<SkillSummary>> = withContext(Dispatchers.IO) {
        runCatching {
            discoverSkills().map { it.document.summary }
        }
    }

    override suspend fun readSkill(skillId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(skillId)
            val (resources, truncated) = listBundledResources(discovered.directoryName)
            AgentSkillSpec.formatActivatedSkill(
                document = discovered.document,
                skillDirectory = "${SKILLS_ROOT.joinToString("/")}/${discovered.directoryName}",
                resources = resources,
                resourcesTruncated = truncated
            )
        }
    }

    override suspend fun readReference(skillId: String, path: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(skillId)
            val segments = validateResourcePath(path, forWrite = false)
            readBoundedText(SKILLS_ROOT + discovered.directoryName + segments)
        }
    }

    override suspend fun createSkill(
        skillId: String,
        description: String,
        instructions: String,
        options: SkillSpecOptions
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedId = AgentSkillSpec.normalizeName(skillId)
            requireStrictSkillName(normalizedId)
            requireDocumentWithinLimit(instructions)
            storage.ensureDirectory(SKILLS_ROOT)
            if (skillDirectoryExists(normalizedId)) {
                throw IllegalArgumentException("Skill already exists: $normalizedId")
            }
            val skillText = AgentSkillSpec.buildSkillDocument(
                name = normalizedId,
                description = description,
                instructions = instructions,
                options = options
            )
            val strictErrors = AgentSkillSpec.validateStrict(skillText, parentDirName = normalizedId)
            require(strictErrors.isEmpty()) { strictErrors.joinToString("; ") }
            requireDocumentWithinLimit(skillText)
            val skillPath = SKILLS_ROOT + listOf(normalizedId, AgentSkillSpec.SKILL_FILE_NAME)
            storage.createFileExclusive(skillPath, MARKDOWN_MIME_TYPE)
            storage.writeText(skillPath, skillText, MARKDOWN_MIME_TYPE)
            if (loadFromDirectory(normalizedId) == null) {
                throw IllegalStateException("Created skill is invalid: $normalizedId")
            }
            "Created skill: $normalizedId"
        }
    }

    override suspend fun updateSkill(
        skillId: String,
        description: String,
        instructions: String,
        options: SkillSpecOptions
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(skillId)
            val normalizedId = AgentSkillSpec.normalizeName(skillId)
            val nameErrors = AgentSkillSpec.validateName(normalizedId, parentDirName = discovered.directoryName)
            require(nameErrors.isEmpty()) {
                "${nameErrors.joinToString("; ")}. Rename the skill first to align its folder name."
            }
            requireDocumentWithinLimit(instructions)
            val skillText = AgentSkillSpec.buildSkillDocument(
                name = normalizedId,
                description = description,
                instructions = instructions,
                options = options
            )
            val strictErrors = AgentSkillSpec.validateStrict(skillText, parentDirName = discovered.directoryName)
            require(strictErrors.isEmpty()) { strictErrors.joinToString("; ") }
            requireDocumentWithinLimit(skillText)
            storage.replaceTextVerified(
                SKILLS_ROOT + listOf(discovered.directoryName, discovered.skillFileName),
                skillText,
                MARKDOWN_MIME_TYPE
            )
            if (loadFromDirectory(discovered.directoryName) == null) {
                throw IllegalStateException("Updated skill is invalid: $normalizedId")
            }
            "Updated skill: $normalizedId"
        }
    }

    override suspend fun renameSkill(fromSkillId: String, toSkillId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(fromSkillId)
            val normalizedTo = AgentSkillSpec.normalizeName(toSkillId)
            requireStrictSkillName(normalizedTo)
            require(discovered.directoryName != normalizedTo) {
                "Source and destination skill ids must differ"
            }
            if (skillDirectoryExists(normalizedTo)) {
                throw IllegalArgumentException("Skill already exists: $normalizedTo")
            }
            val skillText = readBoundedText(SKILLS_ROOT + listOf(discovered.directoryName, discovered.skillFileName))
            val updatedSkillText = AgentSkillSpec.rewriteTopLevelName(skillText, normalizedTo)
            requireDocumentWithinLimit(updatedSkillText)
            storage.renameDirectory(SKILLS_ROOT + discovered.directoryName, normalizedTo)
            storage.replaceTextVerified(
                SKILLS_ROOT + listOf(normalizedTo, discovered.skillFileName),
                updatedSkillText,
                MARKDOWN_MIME_TYPE
            )
            if (loadFromDirectory(normalizedTo) == null) {
                throw IllegalStateException("Renamed skill is invalid: $normalizedTo")
            }
            "Renamed skill from ${discovered.document.summary.name} to $normalizedTo"
        }
    }

    override suspend fun writeReference(
        skillId: String,
        path: String,
        content: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(skillId)
            requireTextContent(content)
            requireDocumentWithinLimit(content)
            val segments = validateResourcePath(path, forWrite = true)
            storage.writeText(SKILLS_ROOT + discovered.directoryName + segments, content, resourceMimeType(segments.last()))
            "Wrote skill reference: ${discovered.document.summary.name}/${segments.joinToString("/")}"
        }
    }

    override suspend fun deleteReference(skillId: String, path: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(skillId)
            val segments = validateResourcePath(path, forWrite = false)
            require(!isSkillManifest(segments)) { "SKILL.md is managed by the skill lifecycle tools" }
            storage.delete(SKILLS_ROOT + discovered.directoryName + segments)
            "Deleted skill reference: ${discovered.document.summary.name}/${segments.joinToString("/")}"
        }
    }

    override suspend fun moveReference(skillId: String, fromPath: String, toPath: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val discovered = resolveSkill(skillId)
            val from = validateResourcePath(fromPath, forWrite = false)
            val to = validateResourcePath(toPath, forWrite = true)
            require(!isSkillManifest(from) && !isSkillManifest(to)) {
                "SKILL.md is managed by the skill lifecycle tools"
            }
            val content = readBoundedText(SKILLS_ROOT + discovered.directoryName + from)
            storage.writeText(SKILLS_ROOT + discovered.directoryName + to, content, resourceMimeType(to.last()))
            storage.delete(SKILLS_ROOT + discovered.directoryName + from)
            "Moved skill reference: ${discovered.document.summary.name}/${from.joinToString("/")} -> ${to.joinToString("/")}"
        }
    }

    private fun discoverSkills(): List<DiscoveredSkill> {
        storage.ensureDirectory(SKILLS_ROOT)
        val candidates = storage.listChildren(SKILLS_ROOT)
            .asSequence()
            .filter { it.isDirectory && !shouldSkipDirectory(it.name) }
            .sortedBy { it.name }
            .mapNotNull { loadFromDirectory(it.name) }
            .toList()

        // Deterministic collision handling: prefer exact folder-name match, then lexicographical folder name.
        val resolved = linkedMapOf<String, DiscoveredSkill>()
        for (candidate in candidates) {
            val key = candidate.document.summary.name
            val existing = resolved[key]
            if (existing == null) {
                resolved[key] = candidate
            } else {
                val existingMatchesDir = AgentSkillSpec.normalizeName(existing.directoryName) == key
                val candidateMatchesDir = AgentSkillSpec.normalizeName(candidate.directoryName) == key
                if (!existingMatchesDir && candidateMatchesDir) {
                    resolved[key] = candidate
                }
            }
        }
        return resolved.values
            .sortedBy { it.document.summary.name }
            .take(MAX_SKILLS)
    }

    private fun resolveSkill(skillId: String): DiscoveredSkill {
        val normalized = AgentSkillSpec.normalizeName(skillId)
        require(normalized.isNotEmpty()) { "Invalid skill id" }
        return discoverSkills().firstOrNull {
            it.document.summary.name == normalized ||
                AgentSkillSpec.normalizeName(it.directoryName) == normalized
        } ?: throw IllegalArgumentException("Skill is missing or invalid: $skillId")
    }

    private fun loadFromDirectory(directoryName: String): DiscoveredSkill? {
        val (skillFileName, text) = readSkillFile(directoryName) ?: return null
        if (text.toByteArray(Charsets.UTF_8).size > MAX_DOCUMENT_BYTES) return null
        val location = "${SKILLS_ROOT.joinToString("/")}/$directoryName/$skillFileName"
        return when (val result = AgentSkillSpec.parseForDiscovery(text, directoryName, location)) {
            is SkillDiscoveryResult.Loaded -> DiscoveredSkill(directoryName, skillFileName, result.document)
            is SkillDiscoveryResult.Filtered -> null
            is SkillDiscoveryResult.Invalid -> null
        }
    }

    private fun readSkillFile(directoryName: String): Pair<String, String>? {
        for (candidate in SKILL_FILE_CANDIDATES) {
            when (val result = storage.readText(SKILLS_ROOT + listOf(directoryName, candidate))) {
                is StorageReadResult.Found -> return candidate to result.text
                StorageReadResult.Missing -> continue
            }
        }
        return null
    }

    private fun listBundledResources(directoryName: String): Pair<List<String>, Boolean> {
        val files = mutableListOf<String>()
        var truncated = false

        fun walk(relativeSegments: List<String>, depth: Int) {
            if (truncated || depth > MAX_RESOURCE_DEPTH) return
            val children = storage.listChildren(SKILLS_ROOT + directoryName + relativeSegments)
                .sortedBy { it.name }
            for (child in children) {
                if (truncated) return
                if (child.name.startsWith('.')) continue
                val childSegments = relativeSegments + child.name
                if (child.isDirectory) {
                    if (child.name in SKIPPED_DIRECTORIES) continue
                    walk(childSegments, depth + 1)
                } else {
                    if (isSkillManifest(childSegments)) continue
                    if (files.size >= MAX_RESOURCE_FILES) {
                        truncated = true
                        return
                    }
                    files += childSegments.joinToString("/")
                }
            }
        }

        walk(emptyList(), depth = 0)
        return files to truncated
    }

    private fun skillDirectoryExists(skillId: String): Boolean {
        val normalized = AgentSkillSpec.normalizeName(skillId)
        return storage.listChildren(SKILLS_ROOT).any {
            it.isDirectory && AgentSkillSpec.normalizeName(it.name) == normalized
        }
    }

    private fun validateResourcePath(path: String, forWrite: Boolean): List<String> {
        val trimmed = path.trim()
        require(trimmed.isNotEmpty()) { "Reference path is required" }
        require(!trimmed.startsWith('/') && !trimmed.startsWith('\\')) { "Absolute paths are not allowed" }
        require('\\' !in trimmed) { "Reference paths must use forward slashes" }
        val segments = trimmed.split('/')
        require(segments.all { it.isNotBlank() && it != "." && it != ".." }) {
            "Reference path must stay inside the skill directory"
        }
        if (forWrite) {
            require(!isSkillManifest(segments)) { "Use the skill lifecycle tools to manage SKILL.md" }
        }
        val extension = segments.last().substringAfterLast('.', missingDelimiterValue = "").lowercase()
        require(extension !in BINARY_EXTENSIONS) {
            "Binary files (.$extension) are not supported as text skill resources"
        }
        if (forWrite && segments.size == 1 && extension in SCRIPT_EXTENSIONS) {
            require(false) { "Script files (.$extension) must be placed under scripts/, not at the skill root" }
        }
        return segments
    }

    private fun isSkillManifest(segments: List<String>): Boolean =
        segments.size == 1 && segments[0].equals(AgentSkillSpec.SKILL_FILE_NAME, ignoreCase = true)

    private fun shouldSkipDirectory(name: String): Boolean =
        name.startsWith('.') || name in SKIPPED_DIRECTORIES

    private fun readBoundedText(path: List<String>): String {
        val text = when (val result = storage.readText(path)) {
            is StorageReadResult.Found -> result.text
            StorageReadResult.Missing -> throw IllegalArgumentException("File not found: ${path.joinToString("/")}")
        }
        requireDocumentWithinLimit(text)
        requireTextContent(text)
        return text
    }

    private fun requireTextContent(text: String) {
        require('\u0000' !in text) { "Binary content is not supported as a text skill resource" }
    }

    private fun requireDocumentWithinLimit(text: String) {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_DOCUMENT_BYTES) {
            "Skill document exceeds the 128 KiB limit"
        }
    }

    private fun requireStrictSkillName(skillId: String) {
        val errors = AgentSkillSpec.validateName(skillId)
        require(errors.isEmpty()) { errors.joinToString("; ") }
    }

    private fun resourceMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()) {
            "md", "markdown" -> MARKDOWN_MIME_TYPE
            "json" -> "application/json"
            "xml" -> "application/xml"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "csv" -> "text/csv"
            else -> "text/plain"
        }
    }

    companion object {
        private val SKILLS_ROOT = listOf("skills")
        private val SKILL_FILE_CANDIDATES = listOf(AgentSkillSpec.SKILL_FILE_NAME, "skill.md")
        private const val MARKDOWN_MIME_TYPE = "text/markdown"
        private const val MAX_DOCUMENT_BYTES = 128 * 1024
        private const val MAX_SKILLS = 100
        private const val MAX_RESOURCE_DEPTH = 5
        private const val MAX_RESOURCE_FILES = 100
        private val SKIPPED_DIRECTORIES = setOf("node_modules", "__pycache__")
        private val SCRIPT_EXTENSIONS = setOf("sh", "bash", "zsh", "py", "js", "mjs", "cjs", "ts", "rb", "pl", "ps1")
        private val BINARY_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "avif",
            "pdf", "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "jar", "apk", "aab", "so", "dll", "exe", "bin", "wasm", "class", "dex",
            "mp3", "wav", "ogg", "flac", "m4a", "mp4", "mkv", "mov", "webm", "avi",
            "ttf", "otf", "woff", "woff2", "eot", "sqlite", "db"
        )
    }
}

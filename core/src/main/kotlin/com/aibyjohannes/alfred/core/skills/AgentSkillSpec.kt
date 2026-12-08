package com.aibyjohannes.alfred.core.skills

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.text.Normalizer
import java.util.Locale

data class ParsedSkillDocument(
    val summary: SkillSummary,
    val body: String
)

sealed interface SkillDiscoveryResult {
    data class Loaded(val document: ParsedSkillDocument) : SkillDiscoveryResult
    data class Filtered(val reason: String) : SkillDiscoveryResult
    data class Invalid(val reason: String) : SkillDiscoveryResult
}

object AgentSkillSpec {
    const val SKILL_FILE_NAME = "SKILL.md"
    const val MAX_NAME_LENGTH = 64
    const val MAX_DESCRIPTION_LENGTH = 1024
    const val MAX_COMPATIBILITY_LENGTH = 500

    val ALLOWED_FRONTMATTER_FIELDS = setOf(
        "name",
        "description",
        "license",
        "compatibility",
        "metadata",
        "allowed-tools"
    )

    private const val DISABLE_MODEL_INVOCATION_FIELD = "disable-model-invocation"
    private val TOP_LEVEL_KEY_VALUE = Regex("^([A-Za-z0-9_-]+):[ \\t]+(.+)$")
    private val TOP_LEVEL_NAME_KEY = Regex("^name[ \\t]*:.*$")
    private val YAML_RESERVED_SCALARS = setOf(
        "true", "false", "yes", "no", "on", "off", "null", "~"
    )
    private val YAML_NUMBER = Regex("^[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?$")

    private val yamlSettings: LoadSettings = LoadSettings.builder().build()

    data class FrontmatterSplit(
        val frontmatter: String,
        val body: String
    )

    fun normalizeName(raw: String): String =
        Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)

    fun validateName(rawName: String, parentDirName: String? = null): List<String> {
        val errors = mutableListOf<String>()
        if (rawName.isBlank()) {
            errors += "Field 'name' must be a non-empty string"
            return errors
        }
        val normalized = normalizeName(rawName)
        if (normalized.length > MAX_NAME_LENGTH) {
            errors += "Skill name '$normalized' exceeds $MAX_NAME_LENGTH character limit (${normalized.length} chars)"
        }
        if (normalized != normalized.lowercase(Locale.ROOT)) {
            errors += "Skill name '$normalized' must be lowercase"
        }
        if (normalized.startsWith('-') || normalized.endsWith('-')) {
            errors += "Skill name cannot start or end with a hyphen"
        }
        if ("--" in normalized) {
            errors += "Skill name cannot contain consecutive hyphens"
        }
        val validChars = normalized.codePoints().allMatch { cp ->
            cp == '-'.code || Character.isLetterOrDigit(cp)
        }
        if (!validChars) {
            errors += "Skill name '$normalized' contains invalid characters. Only lowercase letters, digits, and hyphens are allowed."
        }
        if (parentDirName != null) {
            val normalizedDir = Normalizer.normalize(parentDirName, Normalizer.Form.NFKC)
            if (normalizedDir != normalized) {
                errors += "Directory name '$parentDirName' must match skill name '$normalized'"
            }
        }
        return errors
    }

    fun validateDescription(rawDescription: String): List<String> {
        val trimmed = rawDescription.trim()
        if (trimmed.isEmpty()) {
            return listOf("Field 'description' must be a non-empty string")
        }
        if (trimmed.length > MAX_DESCRIPTION_LENGTH) {
            return listOf("Description exceeds $MAX_DESCRIPTION_LENGTH character limit (${trimmed.length} chars)")
        }
        return emptyList()
    }

    fun validateOptions(options: SkillSpecOptions): List<String> {
        val errors = mutableListOf<String>()
        options.license?.let { license ->
            if (license.trim().isEmpty()) {
                errors += "Field 'license' must be a non-empty string when provided"
            }
        }
        options.compatibility?.let { compatibility ->
            val trimmed = compatibility.trim()
            if (trimmed.isEmpty()) {
                errors += "Field 'compatibility' must be a non-empty string when provided"
            } else if (trimmed.length > MAX_COMPATIBILITY_LENGTH) {
                errors += "Compatibility exceeds $MAX_COMPATIBILITY_LENGTH character limit (${trimmed.length} chars)"
            }
        }
        options.metadata.forEach { (key, _) ->
            if (key.trim().isEmpty()) {
                errors += "Field 'metadata' keys must be non-empty strings"
            }
        }
        options.allowedTools?.let { allowedTools ->
            if (allowedTools.trim().isEmpty()) {
                errors += "Field 'allowed-tools' must be a non-empty string when provided"
            }
        }
        return errors
    }

    fun splitFrontmatter(raw: String): FrontmatterSplit? {
        val cleaned = stripBom(raw).replace("\r\n", "\n").replace('\r', '\n')
        val lines = cleaned.split('\n')
        if (lines.isEmpty() || lines[0].trimEnd() != "---") return null
        var closingIndex = -1
        for (i in 1 until lines.size) {
            if (lines[i].trimEnd() == "---") {
                closingIndex = i
                break
            }
        }
        if (closingIndex < 0) return null
        val frontmatter = lines.subList(1, closingIndex).joinToString("\n")
        val body = lines.subList(closingIndex + 1, lines.size).joinToString("\n")
        return FrontmatterSplit(frontmatter = frontmatter, body = body)
    }

    fun validateStrict(raw: String, parentDirName: String? = null): List<String> {
        val split = splitFrontmatter(raw)
            ?: return listOf("SKILL.md must start with YAML frontmatter delimited by ---")
        val parsed = runCatching { loadYaml(split.frontmatter) }.getOrElse { error ->
            return listOf("Invalid YAML in frontmatter: ${error.message}")
        }
        val map = parsed as? Map<*, *>
            ?: return listOf("SKILL.md frontmatter must be a YAML mapping")

        val errors = mutableListOf<String>()
        val stringKeys = mutableSetOf<String>()
        for (rawKey in map.keys) {
            if (rawKey !is String) {
                errors += "Frontmatter keys must be strings"
            } else {
                stringKeys += rawKey
            }
        }
        val unexpected = (stringKeys - ALLOWED_FRONTMATTER_FIELDS).sorted()
        if (unexpected.isNotEmpty()) {
            errors += "Unexpected fields in frontmatter: ${unexpected.joinToString(", ")}"
        }

        val rawName = map["name"]
        if (rawName == null) {
            errors += "Missing required field in frontmatter: name"
        } else if (rawName !is String) {
            errors += "Field 'name' must be a string"
        } else {
            errors += validateName(rawName, parentDirName)
        }

        val rawDescription = map["description"]
        if (rawDescription == null) {
            errors += "Missing required field in frontmatter: description"
        } else if (rawDescription !is String) {
            errors += "Field 'description' must be a string"
        } else {
            errors += validateDescription(rawDescription)
        }

        if (map.containsKey("license")) {
            val license = map["license"]
            if (license !is String || license.trim().isEmpty()) {
                errors += "Field 'license' must be a non-empty string"
            }
        }

        if (map.containsKey("compatibility")) {
            val compatibility = map["compatibility"]
            if (compatibility !is String || compatibility.trim().isEmpty()) {
                errors += "Field 'compatibility' must be a non-empty string"
            } else if (compatibility.trim().length > MAX_COMPATIBILITY_LENGTH) {
                errors += "Compatibility exceeds $MAX_COMPATIBILITY_LENGTH character limit (${compatibility.trim().length} chars)"
            }
        }

        if (map.containsKey("metadata")) {
            val metadata = map["metadata"]
            if (metadata !is Map<*, *>) {
                errors += "Field 'metadata' must be a mapping of string keys to string values"
            } else {
                metadata.forEach { (k, v) ->
                    if (k !is String || k.trim().isEmpty()) {
                        errors += "Field 'metadata' keys must be non-empty strings"
                    }
                    if (v !is String) {
                        errors += "Field 'metadata' values must be strings"
                    }
                }
            }
        }

        if (map.containsKey("allowed-tools")) {
            val allowedTools = map["allowed-tools"]
            if (allowedTools !is String || allowedTools.trim().isEmpty()) {
                errors += "Field 'allowed-tools' must be a non-empty string"
            }
        }

        return errors
    }

    fun parseForDiscovery(
        raw: String,
        directoryName: String,
        location: String? = null
    ): SkillDiscoveryResult {
        val split = splitFrontmatter(raw)
            ?: return SkillDiscoveryResult.Invalid("SKILL.md is missing YAML frontmatter")

        val warnings = mutableListOf<String>()
        val loaded = runCatching { loadYaml(split.frontmatter) }.getOrElse { firstError ->
            val repaired = repairUnquotedColons(split.frontmatter)
            if (repaired == split.frontmatter) {
                return SkillDiscoveryResult.Invalid("Unparseable YAML frontmatter: ${firstError.message}")
            }
            runCatching { loadYaml(repaired) }.fold(
                onSuccess = {
                    warnings += "Recovered malformed YAML frontmatter with unquoted colons"
                    it
                },
                onFailure = {
                    return SkillDiscoveryResult.Invalid("Unparseable YAML frontmatter: ${firstError.message}")
                }
            )
        }

        val map = loaded as? Map<*, *>
            ?: return SkillDiscoveryResult.Invalid("SKILL.md frontmatter must be a YAML mapping")

        val disableModelInvocation = map[DISABLE_MODEL_INVOCATION_FIELD]
        if (disableModelInvocation == true ||
            (disableModelInvocation is String && disableModelInvocation.trim().equals("true", ignoreCase = true))
        ) {
            return SkillDiscoveryResult.Filtered("Skill opted out via $DISABLE_MODEL_INVOCATION_FIELD")
        }

        val rawDescription = map["description"]
        val description = (rawDescription as? String)?.trim().orEmpty()
        if (description.isEmpty()) {
            return SkillDiscoveryResult.Invalid("Skill is missing a valid string description")
        }
        if (description.length > MAX_DESCRIPTION_LENGTH) {
            warnings += "Description exceeds $MAX_DESCRIPTION_LENGTH characters (${description.length})"
        }

        val rawName = map["name"]
        val name = if (rawName is String && rawName.trim().isNotEmpty()) {
            val normalized = normalizeName(rawName)
            warnings += validateName(normalized, directoryName)
            normalized
        } else {
            val fallback = normalizeName(directoryName)
            if (fallback.isEmpty()) {
                return SkillDiscoveryResult.Invalid("Skill is missing a valid name")
            }
            warnings += "Missing or non-string 'name' in frontmatter; falling back to directory name '$fallback'"
            warnings += validateName(fallback, directoryName)
            fallback
        }

        val unexpectedKeys = map.keys
            .mapNotNull { it as? String }
            .filter { it !in ALLOWED_FRONTMATTER_FIELDS && it != DISABLE_MODEL_INVOCATION_FIELD }
            .sorted()
        if (unexpectedKeys.isNotEmpty()) {
            warnings += "Unsupported frontmatter field(s): ${unexpectedKeys.joinToString(", ")}"
        }

        val license = when (val rawLicense = map["license"]) {
            null -> null
            is String -> rawLicense.trim().takeIf { it.isNotEmpty() }.also {
                if (it == null) warnings += "Field 'license' is blank"
            }
            else -> {
                warnings += "Field 'license' must be a string"
                null
            }
        }

        val compatibility = when (val rawCompatibility = map["compatibility"]) {
            null -> null
            is String -> rawCompatibility.trim().takeIf { it.isNotEmpty() }.also {
                if (it == null) {
                    warnings += "Field 'compatibility' is blank"
                } else if (it.length > MAX_COMPATIBILITY_LENGTH) {
                    warnings += "Field 'compatibility' exceeds $MAX_COMPATIBILITY_LENGTH characters"
                }
            }
            else -> {
                warnings += "Field 'compatibility' must be a string"
                null
            }
        }

        val allowedTools = when (val rawAllowedTools = map["allowed-tools"]) {
            null -> null
            is String -> rawAllowedTools.trim().takeIf { it.isNotEmpty() }.also {
                if (it == null) warnings += "Field 'allowed-tools' is blank"
            }
            else -> {
                warnings += "Field 'allowed-tools' must be a string"
                null
            }
        }

        val metadata = linkedMapOf<String, String>()
        when (val rawMetadata = map["metadata"]) {
            null -> Unit
            is Map<*, *> -> {
                rawMetadata.forEach { (k, v) ->
                    val key = k?.toString()?.trim().orEmpty()
                    if (key.isEmpty()) {
                        warnings += "Ignored empty key in 'metadata'"
                    } else {
                        when (v) {
                            is String -> metadata[key] = v
                            is Number, is Boolean -> {
                                warnings += "Coerced non-string 'metadata.$key' value to string"
                                metadata[key] = v.toString()
                            }
                            else -> warnings += "Ignored non-scalar 'metadata.$key' value"
                        }
                    }
                }
            }
            else -> warnings += "Field 'metadata' must be a string-to-string mapping"
        }

        val summary = SkillSummary(
            id = name,
            name = name,
            description = description,
            license = license,
            compatibility = compatibility,
            metadata = metadata,
            allowedTools = allowedTools,
            location = location,
            warnings = warnings
        )
        return SkillDiscoveryResult.Loaded(
            ParsedSkillDocument(
                summary = summary,
                body = split.body.trim()
            )
        )
    }

    fun buildSkillDocument(
        name: String,
        description: String,
        instructions: String,
        options: SkillSpecOptions = SkillSpecOptions()
    ): String {
        val normalizedName = normalizeName(name)
        val validationErrors = validateName(normalizedName) +
            validateDescription(description) +
            validateOptions(options)
        require(validationErrors.isEmpty()) { validationErrors.joinToString("; ") }

        val normalizedDescription = description.replace("\r\n", "\n").replace('\r', '\n').trim()
        val normalizedInstructions = instructions.replace("\r\n", "\n").replace('\r', '\n').trimStart('\n')

        return buildString {
            append("---\n")
            append("name: ").append(normalizedName).append('\n')
            appendYamlField("description", normalizedDescription)
            options.license?.trim()?.let { appendYamlField("license", it) }
            options.compatibility?.trim()?.let { appendYamlField("compatibility", it) }
            if (options.metadata.isNotEmpty()) {
                append("metadata:\n")
                options.metadata.forEach { (key, value) ->
                    append("  ")
                    append(formatYamlKey(key.trim()))
                    append(": ")
                    append(quoteYamlString(value))
                    append('\n')
                }
            }
            options.allowedTools?.trim()?.let { appendYamlField("allowed-tools", it) }
            append("---\n")
            if (normalizedInstructions.isNotEmpty()) {
                append('\n')
                append(normalizedInstructions)
            }
        }
    }

    fun rewriteTopLevelName(raw: String, newName: String): String {
        val normalizedNewName = normalizeName(newName)
        val nameErrors = validateName(normalizedNewName)
        require(nameErrors.isEmpty()) { nameErrors.joinToString("; ") }

        val split = splitFrontmatter(raw)
            ?: throw IllegalArgumentException("Skill is missing valid YAML frontmatter")
        val lines = split.frontmatter.split('\n')
        val updated = mutableListOf<String>()
        var replaced = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (!replaced && TOP_LEVEL_NAME_KEY.matches(line)) {
                updated += "name: $normalizedNewName"
                replaced = true
                i++
                // Skip indented continuation lines if the original name used a multiline scalar.
                while (i < lines.size && (lines[i].startsWith(" ") || lines[i].startsWith("\t"))) {
                    i++
                }
            } else {
                updated += line
                i++
            }
        }
        if (!replaced) {
            updated.add(0, "name: $normalizedNewName")
        }
        return buildString {
            append("---\n")
            append(updated.joinToString("\n"))
            append("\n---")
            if (split.body.isNotEmpty()) {
                append('\n')
                append(split.body)
            } else {
                append('\n')
            }
        }
    }

    fun formatSkillsCatalog(
        skills: List<SkillSummary>,
        readSkillTool: String,
        readReferenceTool: String,
        managementTools: List<String>
    ): String = buildString {
        appendLine("The following skills provide specialized instructions for specific tasks.")
        appendLine("When a task matches a skill's description, call $readSkillTool with the skill's name to load its full instructions before answering.")
        appendLine("Read bundled files referenced by those instructions on demand with $readReferenceTool.")
        if (managementTools.isNotEmpty()) {
            appendLine("Use ${managementTools.joinToString(", ")} only when the user asks to manage skill files.")
        }
        appendLine()
        appendLine("<available_skills>")
        skills.forEach { skill ->
            appendLine("  <skill>")
            appendLine("    <name>${escapeXml(skill.name)}</name>")
            appendLine("    <description>${escapeXml(skill.description)}</description>")
            appendLine("  </skill>")
        }
        append("</available_skills>")
    }.trim()

    fun formatActivatedSkill(
        document: ParsedSkillDocument,
        skillDirectory: String,
        resources: List<String>,
        resourcesTruncated: Boolean = false
    ): String = buildString {
        appendLine("<skill_content name=\"${escapeXml(document.summary.name)}\">")
        if (document.body.isNotEmpty()) {
            appendLine(document.body)
            appendLine()
        }
        document.summary.compatibility?.let { appendLine("Compatibility: $it") }
        document.summary.license?.let { appendLine("License: $it") }
        document.summary.allowedTools?.let { appendLine("Allowed tools: $it") }
        appendLine("Skill directory: $skillDirectory")
        appendLine("Relative paths in this skill are relative to the skill directory.")
        if (resources.isNotEmpty()) {
            appendLine()
            appendLine("<skill_resources>")
            resources.forEach { path ->
                appendLine("  <file>${escapeXml(path)}</file>")
            }
            if (resourcesTruncated) {
                appendLine("  <!-- Listing truncated -->")
            }
            appendLine("</skill_resources>")
        }
        append("</skill_content>")
    }

    fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun loadYaml(frontmatter: String): Any? = Load(yamlSettings).loadFromString(frontmatter)

    private fun stripBom(text: String): String =
        if (text.startsWith('\uFEFF')) text.substring(1) else text

    private fun repairUnquotedColons(frontmatter: String): String {
        return frontmatter.split('\n').joinToString("\n") { line ->
            val match = TOP_LEVEL_KEY_VALUE.matchEntire(line) ?: return@joinToString line
            val key = match.groupValues[1]
            val value = match.groupValues[2]
            val trimmed = value.trimStart()
            val alreadyStructured = trimmed.startsWith("\"") ||
                trimmed.startsWith("'") ||
                trimmed.startsWith("|") ||
                trimmed.startsWith(">") ||
                trimmed.startsWith("[") ||
                trimmed.startsWith("{")
            if (!alreadyStructured && (": " in value || value.endsWith(":"))) {
                "$key: ${quoteYamlString(value.trim())}"
            } else {
                line
            }
        }
    }

    private fun StringBuilder.appendYamlField(key: String, value: String) {
        if ('\n' in value) {
            append(key).append(": |-\n")
            value.split('\n').forEach { line ->
                append("  ").append(line).append('\n')
            }
        } else if (needsYamlQuoting(value)) {
            append(key).append(": ").append(quoteYamlString(value)).append('\n')
        } else {
            append(key).append(": ").append(value).append('\n')
        }
    }

    private fun formatYamlKey(key: String): String =
        if (Regex("^[A-Za-z0-9_.-]+$").matches(key) && key.lowercase(Locale.ROOT) !in YAML_RESERVED_SCALARS) {
            key
        } else {
            quoteYamlString(key)
        }

    private fun needsYamlQuoting(value: String): Boolean {
        if (value.isEmpty()) return true
        if (value != value.trim()) return true
        if (value.lowercase(Locale.ROOT) in YAML_RESERVED_SCALARS) return true
        if (YAML_NUMBER.matches(value)) return true
        val first = value.first()
        if (first in setOf('-', '?', ':', ',', '[', ']', '{', '}', '#', '&', '*', '!', '|', '>', '\'', '"', '%', '@', '`')) {
            return true
        }
        return ": " in value || value.endsWith(":") || " #" in value || '\t' in value
    }

    private fun quoteYamlString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}

package com.aibyjohannes.alfred.core.skills

data class SkillSummary(
    val id: String,
    val name: String,
    val description: String,
    val license: String? = null,
    val compatibility: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val allowedTools: String? = null,
    val location: String? = null,
    val warnings: List<String> = emptyList()
)

data class SkillSpecOptions(
    val license: String? = null,
    val compatibility: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val allowedTools: String? = null
)

interface SkillClient {
    suspend fun listSkills(): Result<List<SkillSummary>>
    suspend fun readSkill(skillId: String): Result<String>
    suspend fun readReference(skillId: String, path: String): Result<String>
    suspend fun createSkill(
        skillId: String,
        description: String,
        instructions: String,
        options: SkillSpecOptions = SkillSpecOptions()
    ): Result<String>
    suspend fun updateSkill(
        skillId: String,
        description: String,
        instructions: String,
        options: SkillSpecOptions = SkillSpecOptions()
    ): Result<String> =
        Result.failure(UnsupportedOperationException("Skill updates are not supported"))
    suspend fun renameSkill(fromSkillId: String, toSkillId: String): Result<String>
    suspend fun writeReference(skillId: String, path: String, content: String): Result<String>
    suspend fun deleteReference(skillId: String, path: String): Result<String> =
        Result.failure(UnsupportedOperationException("Reference deletion is not supported"))
    suspend fun moveReference(skillId: String, fromPath: String, toPath: String): Result<String> =
        Result.failure(UnsupportedOperationException("Reference moves are not supported"))
}

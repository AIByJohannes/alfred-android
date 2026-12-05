package com.aibyjohannes.alfred.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal data class IndexedWorkspace(
    val id: String,
    val name: String,
    val folderName: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deleted: Boolean
)

internal data class IndexedConversation(
    val id: String,
    val workspaceId: String,
    val filePath: List<String>,
    val title: String?,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deleted: Boolean,
    val messages: List<IndexedMessage>,
    val messagesLoaded: Boolean = true
)

internal data class IndexedMessage(
    val eventId: String,
    val id: Long,
    val conversationId: String,
    val ordinal: Long,
    val role: String,
    val content: String,
    val kind: String,
    val turnId: String?,
    val toolCallId: String?,
    val toolName: String?,
    val toolArgumentsJson: String?,
    val isError: Boolean,
    val reasoningText: String?,
    val reasoningSummary: String?,
    val encryptedReasoning: String?,
    val includeInPrompt: Boolean,
    val searchable: Boolean,
    val createdAtEpochMs: Long
)

internal data class ConversationIndexSnapshot(
    val workspaces: List<IndexedWorkspace>,
    val conversations: List<IndexedConversation>
)

internal interface ConversationIndex {
    /** Shared cache binding, including multiple wrappers around the same Room database. */
    val cacheIdentity: Any
    suspend fun upsertConversation(conversation: IndexedConversation)
    suspend fun replaceFrom(snapshot: ConversationIndexSnapshot)
    suspend fun readSnapshot(): ConversationIndexSnapshot
    suspend fun cacheState(): String?
    suspend fun setCacheState(state: String)
    suspend fun clearSelections()
    suspend fun upsertWorkspace(workspace: IndexedWorkspace)
    suspend fun searchableMessages(): List<IndexedMessage>
    suspend fun activeWorkspaceId(): String?
    suspend fun setActiveWorkspaceId(id: String?)
    suspend fun activeConversationId(workspaceId: String): String?
    suspend fun setActiveConversationId(workspaceId: String, id: String?)
    suspend fun emptyConversationIds(workspaceId: String): List<String>
    fun observeWorkspaces(): Flow<List<WorkspaceSummary>>
    fun observeConversations(workspaceId: String): Flow<List<ConversationSummary>>
}

@Entity(tableName = "workspaces")
internal data class WorkspaceCacheEntity(
    @androidx.room.PrimaryKey val id: String,
    val name: String,
    val folderName: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deleted: Boolean
)

@Entity(tableName = "conversations")
internal data class ConversationCacheEntity(
    @androidx.room.PrimaryKey val id: String,
    val workspaceId: String,
    val path: String,
    val title: String?,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val deleted: Boolean
)

@Entity(tableName = "messages")
internal data class MessageCacheEntity(
    @androidx.room.PrimaryKey val eventId: String,
    val messageId: Long,
    val conversationId: String,
    val ordinal: Long,
    val role: String,
    val content: String,
    val kind: String,
    val turnId: String?,
    val toolCallId: String?,
    val toolName: String?,
    val toolArgumentsJson: String?,
    val isError: Boolean,
    val reasoningText: String?,
    val reasoningSummary: String?,
    val encryptedReasoning: String?,
    val includeInPrompt: Boolean,
    val searchable: Boolean,
    val createdAtEpochMs: Long
)

@Entity(tableName = "selections")
internal data class SelectionCacheEntity(
    @androidx.room.PrimaryKey val key: String,
    val value: String
)

@Dao
internal interface ConversationIndexDao {
    @Query("SELECT * FROM workspaces ORDER BY createdAtEpochMs") suspend fun workspaces(): List<WorkspaceCacheEntity>
    @Query("SELECT * FROM conversations") suspend fun conversations(): List<ConversationCacheEntity>
    @Query("DELETE FROM selections WHERE `key` != 'history-cache-state'") suspend fun clearSelections()
    @Query("SELECT messages.* FROM messages INNER JOIN conversations ON messages.conversationId = conversations.id WHERE conversations.deleted = 0 AND messages.searchable = 1")
    suspend fun searchableMessages(): List<MessageCacheEntity>
    @Query("DELETE FROM messages") suspend fun clearMessages()
    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun clearConversationMessages(conversationId: String)
    @Query("DELETE FROM conversations") suspend fun clearConversations()
    @Query("DELETE FROM workspaces") suspend fun clearWorkspaces()
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertWorkspaces(items: List<WorkspaceCacheEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertConversations(items: List<ConversationCacheEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertMessages(items: List<MessageCacheEntity>)
    @Query("SELECT value FROM selections WHERE `key` = :key") suspend fun selection(key: String): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSelection(item: SelectionCacheEntity)
    @Query("DELETE FROM selections WHERE `key` = :key") suspend fun deleteSelection(key: String)
    @Query("SELECT * FROM workspaces WHERE deleted = 0 ORDER BY createdAtEpochMs")
    fun observeWorkspaces(): Flow<List<WorkspaceCacheEntity>>
    @Query("SELECT * FROM conversations WHERE workspaceId = :workspaceId AND deleted = 0 ORDER BY updatedAtEpochMs DESC")
    fun observeConversations(workspaceId: String): Flow<List<ConversationCacheEntity>>
    @Query(
        """
        SELECT c.id FROM conversations c
        WHERE c.workspaceId = :workspaceId
          AND c.deleted = 0
          AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.conversationId = c.id)
        ORDER BY c.updatedAtEpochMs DESC
        """
    )
    suspend fun emptyConversationIds(workspaceId: String): List<String>
}

@Database(
    entities = [WorkspaceCacheEntity::class, ConversationCacheEntity::class, MessageCacheEntity::class, SelectionCacheEntity::class],
    version = 1,
    exportSchema = false
)
internal abstract class ConversationIndexDatabase : RoomDatabase() {
    abstract fun dao(): ConversationIndexDao

    companion object {
        @Volatile private var instance: ConversationIndexDatabase? = null

        fun get(context: Context): ConversationIndexDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                ConversationIndexDatabase::class.java,
                "conversation-index.db"
            ).fallbackToDestructiveMigration(dropAllTables = true).build().also { instance = it }
        }
    }
}

internal class RoomConversationIndex(
    private val database: ConversationIndexDatabase
) : ConversationIndex {
    private val dao = database.dao()
    override val cacheIdentity: Any get() = database

    override suspend fun readSnapshot(): ConversationIndexSnapshot = database.withTransaction {
        ConversationIndexSnapshot(
            dao.workspaces().map { it.toIndexed() },
            dao.conversations().map { it.toIndexed() }
        )
    }

    override suspend fun cacheState(): String? = dao.selection(CACHE_STATE)
    override suspend fun setCacheState(state: String) = dao.putSelection(SelectionCacheEntity(CACHE_STATE, state))
    override suspend fun clearSelections() = dao.clearSelections()

    override suspend fun upsertConversation(conversation: IndexedConversation) {
        database.withTransaction {
            dao.insertConversations(listOf(conversation.toEntity()))
            dao.clearConversationMessages(conversation.id)
            dao.insertMessages(conversation.messages.map { it.toEntity() })
        }
    }

    override suspend fun upsertWorkspace(workspace: IndexedWorkspace) {
        dao.insertWorkspaces(listOf(workspace.toEntity()))
    }

    override suspend fun searchableMessages(): List<IndexedMessage> = dao.searchableMessages().map { it.toIndexed() }

    override suspend fun replaceFrom(snapshot: ConversationIndexSnapshot) {
        database.withTransaction {
            dao.clearMessages()
            dao.clearConversations()
            dao.clearWorkspaces()
            dao.insertWorkspaces(snapshot.workspaces.map {
                WorkspaceCacheEntity(it.id, it.name, it.folderName, it.createdAtEpochMs, it.updatedAtEpochMs, it.deleted)
            })
            dao.insertConversations(snapshot.conversations.map { it.toEntity() })
            dao.insertMessages(snapshot.conversations.flatMap { conversation ->
                conversation.messages.map { it.toEntity() }
            })
        }
    }


    override suspend fun activeWorkspaceId(): String? = dao.selection(ACTIVE_WORKSPACE)

    override suspend fun setActiveWorkspaceId(id: String?) = setSelection(ACTIVE_WORKSPACE, id)

    override suspend fun activeConversationId(workspaceId: String): String? =
        dao.selection(activeConversationKey(workspaceId))

    override suspend fun setActiveConversationId(workspaceId: String, id: String?) =
        setSelection(activeConversationKey(workspaceId), id)

    override suspend fun emptyConversationIds(workspaceId: String): List<String> =
        dao.emptyConversationIds(workspaceId)

    override fun observeWorkspaces(): Flow<List<WorkspaceSummary>> = dao.observeWorkspaces().map { rows ->
        rows.map { WorkspaceSummary(it.id, it.name) }
    }

    override fun observeConversations(workspaceId: String): Flow<List<ConversationSummary>> =
        dao.observeConversations(workspaceId).map { rows ->
            rows.map { ConversationSummary(it.id, it.title, it.updatedAtEpochMs) }
        }

    private suspend fun setSelection(key: String, value: String?) {
        if (value == null) dao.deleteSelection(key) else dao.putSelection(SelectionCacheEntity(key, value))
    }

    private fun activeConversationKey(workspaceId: String) = "active-conversation:$workspaceId"

    private companion object {
        const val ACTIVE_WORKSPACE = "active-workspace"
        const val CACHE_STATE = "history-cache-state"
    }
}

internal class MemoryConversationIndex : ConversationIndex {
    override val cacheIdentity: Any get() = this
    private val workspaceFlow = MutableStateFlow<List<WorkspaceSummary>>(emptyList())
    private val conversationFlows = mutableMapOf<String, MutableStateFlow<List<ConversationSummary>>>()
    private var activeWorkspace: String? = null
    private val activeConversations = mutableMapOf<String, String>()
    private var snapshot = ConversationIndexSnapshot(emptyList(), emptyList())
    private var state: String? = null

    override suspend fun readSnapshot(): ConversationIndexSnapshot = snapshot.copy(
        conversations = snapshot.conversations.map { it.copy(messages = emptyList(), messagesLoaded = false) }
    )
    override suspend fun cacheState(): String? = state
    override suspend fun setCacheState(state: String) { this.state = state }
    override suspend fun clearSelections() { activeWorkspace = null; activeConversations.clear() }
    override suspend fun upsertConversation(conversation: IndexedConversation) {
        publish(snapshot.copy(conversations = snapshot.conversations.filterNot { it.id == conversation.id } + conversation))
    }
    override suspend fun upsertWorkspace(workspace: IndexedWorkspace) {
        publish(snapshot.copy(workspaces = snapshot.workspaces.filterNot { it.id == workspace.id } + workspace))
    }
    override suspend fun searchableMessages(): List<IndexedMessage> = snapshot.conversations.filterNot { it.deleted }
        .flatMap { it.messages }.filter { it.searchable }

    override suspend fun replaceFrom(snapshot: ConversationIndexSnapshot) {
        publish(snapshot)
    }

    private fun publish(snapshot: ConversationIndexSnapshot) {
        this.snapshot = snapshot
        workspaceFlow.value = snapshot.workspaces.filterNot { it.deleted }.map { WorkspaceSummary(it.id, it.name) }
        conversationFlows.forEach { (workspaceId, rows) ->
            if (snapshot.workspaces.none { it.id == workspaceId }) rows.value = emptyList()
        }
        snapshot.workspaces.forEach { workspace ->
            conversationFlows.getOrPut(workspace.id) { MutableStateFlow(emptyList()) }.value =
                snapshot.conversations.filter { it.workspaceId == workspace.id && !it.deleted }
                    .sortedByDescending { it.updatedAtEpochMs }
                    .map { ConversationSummary(it.id, it.title, it.updatedAtEpochMs) }
        }
    }

    override suspend fun activeWorkspaceId(): String? = activeWorkspace
    override suspend fun setActiveWorkspaceId(id: String?) { activeWorkspace = id }
    override suspend fun activeConversationId(workspaceId: String): String? = activeConversations[workspaceId]
    override suspend fun setActiveConversationId(workspaceId: String, id: String?) {
        if (id == null) activeConversations.remove(workspaceId) else activeConversations[workspaceId] = id
    }
    override suspend fun emptyConversationIds(workspaceId: String): List<String> =
        snapshot.conversations
            .filter { it.workspaceId == workspaceId && !it.deleted && it.messages.isEmpty() }
            .sortedByDescending { it.updatedAtEpochMs }
            .map { it.id }
    override fun observeWorkspaces(): Flow<List<WorkspaceSummary>> = workspaceFlow
    override fun observeConversations(workspaceId: String): Flow<List<ConversationSummary>> =
        conversationFlows.getOrPut(workspaceId) { MutableStateFlow(emptyList()) }
}

private fun IndexedWorkspace.toEntity() = WorkspaceCacheEntity(id, name, folderName, createdAtEpochMs, updatedAtEpochMs, deleted)
private fun WorkspaceCacheEntity.toIndexed() = IndexedWorkspace(id, name, folderName, createdAtEpochMs, updatedAtEpochMs, deleted)
private fun IndexedConversation.toEntity() = ConversationCacheEntity(id, workspaceId, filePath.joinToString("/"), title, createdAtEpochMs, updatedAtEpochMs, deleted)
private fun ConversationCacheEntity.toIndexed() = IndexedConversation(id, workspaceId, path.split('/'), title, createdAtEpochMs, updatedAtEpochMs, deleted, emptyList(), messagesLoaded = false)
private fun IndexedMessage.toEntity() = MessageCacheEntity(eventId, id, conversationId, ordinal, role, content, kind, turnId, toolCallId, toolName, toolArgumentsJson, isError, reasoningText, reasoningSummary, encryptedReasoning, includeInPrompt, searchable, createdAtEpochMs)
private fun MessageCacheEntity.toIndexed() = IndexedMessage(eventId, messageId, conversationId, ordinal, role, content, kind, turnId, toolCallId, toolName, toolArgumentsJson, isError, reasoningText, reasoningSummary, encryptedReasoning, includeInPrompt, searchable, createdAtEpochMs)

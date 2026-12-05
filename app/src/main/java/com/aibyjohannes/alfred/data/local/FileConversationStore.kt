package com.aibyjohannes.alfred.data.local

import android.content.Context
import com.aibyjohannes.alfred.data.api.ChatMessage
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.util.Locale
import java.util.UUID

class FileConversationStore internal constructor(
    private val storage: ChatHistoryStorage,
    private val objectMapper: ObjectMapper,
    private val index: ConversationIndex,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ConversationStore {
    override val storageIdentity: String get() = storage.identity

    /**
     * The JSONL files remain authoritative, but re-folding every conversation on each UI request
     * makes opening a chat scale with the entire vault. All writes run under [withStoreLock] and
     * refresh this snapshot, so a warm read needs no disk work.
     */
    private var snapshotCache: ConversationIndexSnapshot? = null
    private var snapshotState: String? = null
    private var snapshotRevision: Long? = null
    private val cachePrefix get() = "v2\n${storage.identity}\n"

    constructor(rootDir: File) : this(FileChatHistoryStorage(rootDir), ObjectMapper(), MemoryConversationIndex())
    constructor(storage: ChatHistoryStorage) : this(storage, ObjectMapper(), MemoryConversationIndex())
    constructor(storage: ChatHistoryStorage, context: Context) : this(
        storage,
        ObjectMapper(),
        RoomConversationIndex(ConversationIndexDatabase.get(context))
    )

    override suspend fun listWorkspaces(): List<WorkspaceSummary> = withStoreLock {
        loadSnapshot().activeWorkspaces().map { WorkspaceSummary(it.id, it.name) }
    }

    override fun observeWorkspaces(): Flow<List<WorkspaceSummary>> = index.observeWorkspaces()

    override suspend fun getOrCreateActiveWorkspace(): WorkspaceSummary = withStoreLock {
        val snapshot = ensureWorkspace(loadSnapshot())
        val active = resolveActiveWorkspace(snapshot)
        index.setActiveWorkspaceId(active.id)
        WorkspaceSummary(active.id, active.name)
    }

    override suspend fun createWorkspace(name: String): WorkspaceSummary = withStoreLock {
        require(name.isNotBlank()) { "Workspace name must not be blank" }
        val workspace = createWorkspaceInternal(name, loadSnapshot())
        WorkspaceSummary(workspace.id, workspace.name)
    }

    override suspend fun switchActiveWorkspace(workspaceId: String): WorkspaceSummary = withStoreLock {
        val workspace = loadSnapshot().activeWorkspaces().firstOrNull { it.id == workspaceId }
            ?: throw IllegalArgumentException("Workspace not found: $workspaceId")
        index.setActiveWorkspaceId(workspace.id)
        WorkspaceSummary(workspace.id, workspace.name)
    }

    override suspend fun renameWorkspace(workspaceId: String, newName: String): Unit = withStoreLock {
        require(newName.isNotBlank()) { "Workspace name must not be blank" }
        val snapshot = loadSnapshot()
        val workspace = snapshot.activeWorkspaces().firstOrNull { it.id == workspaceId }
            ?: throw IllegalArgumentException("Workspace not found: $workspaceId")
        beginFileChange()
        val workspacePath = listOf(WORKSPACES_DIR, workspace.folderName, WORKSPACE_FILE)
        repairInterruptedTailIfNeeded(workspacePath)
        appendEvent(
            workspacePath,
            workspaceEvent(WORKSPACE_RENAMED, workspaceId, newName)
        )
        publishSnapshot(refreshWorkspace(workspace.folderName, snapshot))
    }

    override suspend fun deleteWorkspace(workspaceId: String): Unit = withStoreLock {
        val snapshot = loadSnapshot()
        if (snapshot.activeWorkspaces().size <= 1) return@withStoreLock
        val workspace = snapshot.activeWorkspaces().firstOrNull { it.id == workspaceId }
            ?: throw IllegalArgumentException("Workspace not found: $workspaceId")
        beginFileChange()
        val workspacePath = listOf(WORKSPACES_DIR, workspace.folderName, WORKSPACE_FILE)
        repairInterruptedTailIfNeeded(workspacePath)
        appendEvent(
            workspacePath,
            workspaceEvent(WORKSPACE_DELETED, workspaceId, workspace.name)
        )
        if (index.activeWorkspaceId() == workspaceId) index.setActiveWorkspaceId(null)
        publishSnapshot(refreshWorkspace(workspace.folderName, snapshot))
    }

    override suspend fun getOrCreateActiveConversation(): ConversationSummary = withStoreLock {
        var snapshot = ensureWorkspace(loadSnapshot())
        val workspace = resolveActiveWorkspace(snapshot)
        val activeId = index.activeConversationId(workspace.id)
        val candidates = snapshot.activeConversations(workspace.id).sortedWith(
            compareByDescending<IndexedConversation> { it.id == activeId }
                .thenByDescending { it.updatedAtEpochMs }
        )
        // Reconciliation can lag behind a history folder change, even with warm messages.
        for (candidate in candidates) {
            val path = candidate.filePath
            val refreshed = when (val result = storage.readText(path)) {
                is StorageReadResult.Found -> parseConversation(path, result.text)
                StorageReadResult.Missing -> candidate.copy(deleted = true, messages = emptyList(), messagesLoaded = false)
            }
            check(refreshed.id == candidate.id && refreshed.workspaceId == workspace.id) {
                "Conversation file identity changed: ${path.last()}"
            }
            if (refreshed != candidate) {
                beginFileChange(path)
                snapshot = cacheConversation(refreshed, snapshot, retainMessages = true)
                publishSnapshot(snapshot)
            }
            if (!refreshed.deleted) {
                index.setActiveConversationId(workspace.id, refreshed.id)
                return@withStoreLock refreshed.toSummary()
            }
        }
        createConversationInternal(workspace)
    }

    override suspend fun getOrCreateEmptyConversation(): ConversationSummary = withStoreLock {
        var snapshot = ensureWorkspace(loadSnapshot())
        val workspace = resolveActiveWorkspace(snapshot)
        val activeId = index.activeConversationId(workspace.id)
        val emptyIds = index.emptyConversationIds(workspace.id).toSet()
        val candidates = snapshot.activeConversations(workspace.id)
            .filter { it.id in emptyIds }
            .sortedWith(
                compareByDescending<IndexedConversation> { it.id == activeId }
                    .thenByDescending { it.updatedAtEpochMs }
            )
        // Verify on disk so externally deleted or populated files are never treated as empty.
        for (candidate in candidates) {
            val path = candidate.filePath
            val refreshed = when (val result = storage.readText(path)) {
                is StorageReadResult.Found -> parseConversation(path, result.text)
                StorageReadResult.Missing -> candidate.copy(deleted = true, messages = emptyList(), messagesLoaded = false)
            }
            check(refreshed.id == candidate.id && refreshed.workspaceId == workspace.id) {
                "Conversation file identity changed: ${path.last()}"
            }
            if (refreshed != candidate) {
                beginFileChange(path)
                snapshot = cacheConversation(refreshed, snapshot, retainMessages = true)
                publishSnapshot(snapshot)
            }
            if (!refreshed.deleted && refreshed.messages.isEmpty()) {
                index.setActiveConversationId(workspace.id, refreshed.id)
                return@withStoreLock refreshed.toSummary()
            }
        }
        createConversationInternal(workspace)
    }

    override suspend fun listConversations(): List<ConversationSummary> = withStoreLock {
        val snapshot = ensureWorkspace(loadSnapshot())
        val workspace = resolveActiveWorkspace(snapshot)
        snapshot.activeConversations(workspace.id)
            .sortedByDescending { it.updatedAtEpochMs }
            .map { it.toSummary() }
    }

    override fun observeConversations(workspaceId: String): Flow<List<ConversationSummary>> =
        index.observeConversations(workspaceId)

    override suspend fun createConversation(): ConversationSummary = withStoreLock {
        val snapshot = ensureWorkspace(loadSnapshot())
        createConversationInternal(resolveActiveWorkspace(snapshot))
    }

    override suspend fun switchActiveConversation(conversationId: String): ConversationSummary = withStoreLock {
        val snapshot = ensureWorkspace(loadSnapshot())
        val workspace = resolveActiveWorkspace(snapshot)
        val conversation = snapshot.activeConversations(workspace.id).firstOrNull { it.id == conversationId }
            ?: throw IllegalArgumentException("Conversation not found in active workspace: $conversationId")
        index.setActiveConversationId(workspace.id, conversation.id)
        conversation.toSummary()
    }

    override suspend fun loadMessages(conversationId: String): List<StoredChatMessage> = withStoreLock {
        val snapshot = loadSnapshot()
        val conversation = snapshot.conversations.firstOrNull { it.id == conversationId && !it.deleted }
            ?: return@withStoreLock emptyList()
        val loaded = if (conversation.messagesLoaded) conversation else {
            beginFileChange(conversation.filePath)
            val refreshed = refreshConversation(snapshot, conversation.filePath, conversationId)
            publishSnapshot(refreshed)
            refreshed.conversations.first { it.id == conversationId }
        }
        check(!loaded.deleted) { "Conversation has been deleted: $conversationId" }
        loaded.messages.sortedBy { it.ordinal }.map { it.toStoredMessage() }
    }

    override suspend fun appendMessage(conversationId: String, role: String, content: String) {
        appendMessages(conversationId, listOf(ConversationMessageDraft(role = role, content = content)))
    }

    override suspend fun appendMessages(conversationId: String, messages: List<ConversationMessageDraft>): Unit =
        withStoreLock {
            if (messages.isEmpty()) return@withStoreLock
            val previousSnapshot = loadSnapshot()
            val conversation = previousSnapshot.conversations.firstOrNull { it.id == conversationId && !it.deleted }
                ?: throw IllegalArgumentException("Conversation not found: $conversationId")
            beginFileChange(conversation.filePath)
            val rawBeforeAppend = repairInterruptedTailIfNeeded(conversation.filePath)
                ?: throw IllegalStateException("Conversation file is unavailable: ${conversation.filePath.last()}")
            val existingOnDisk = parseConversation(conversation.filePath, rawBeforeAppend)
            val committedEventIds = existingOnDisk.messages.mapTo(mutableSetOf()) { it.eventId }
            val pendingMessages = messages.filter { draft ->
                draft.eventId == null || draft.eventId !in committedEventIds
            }
            pendingMessages.forEach { draft -> appendEvent(conversation.filePath, messageEvent(conversationId, draft)) }
            if (existingOnDisk.title.isNullOrBlank()) {
                messages.firstOrNull { it.role == ChatMessage.ROLE_USER }?.let { firstUser ->
                    appendEvent(conversation.filePath, conversationTitleEvent(conversationId, buildConversationTitle(firstUser.content)))
                }
            }
            publishSnapshot(refreshConversation(previousSnapshot, conversation.filePath, conversationId))
        }

    override suspend fun deleteConversation(conversationId: String): Unit = withStoreLock {
        val previousSnapshot = loadSnapshot()
        val conversation = previousSnapshot.conversations.firstOrNull { it.id == conversationId && !it.deleted }
            ?: return@withStoreLock
        val wasSelected = index.activeConversationId(conversation.workspaceId) == conversationId
        beginFileChange(conversation.filePath)
        repairInterruptedTailIfNeeded(conversation.filePath)
        appendEvent(conversation.filePath, baseEvent(CONVERSATION_DELETED).apply {
            put("conversationId", conversationId)
        })
        val refreshed = refreshConversation(previousSnapshot, conversation.filePath, conversationId)
        if (wasSelected) {
            index.setActiveConversationId(conversation.workspaceId, null)
        }
        publishSnapshot(refreshed)
    }

    override suspend fun restoreConversation(conversationId: String): Unit = withStoreLock {
        val previousSnapshot = loadSnapshot()
        val conversation = previousSnapshot.conversations.firstOrNull { it.id == conversationId && it.deleted }
            ?: return@withStoreLock
        beginFileChange(conversation.filePath)
        repairInterruptedTailIfNeeded(conversation.filePath)
        appendEvent(conversation.filePath, baseEvent(CONVERSATION_RESTORED).apply {
            put("conversationId", conversationId)
            put("timestampEpochMs", System.currentTimeMillis())
        })
        publishSnapshot(refreshConversation(previousSnapshot, conversation.filePath, conversationId))
    }

    suspend fun searchSessionMessages(query: String, limit: Int): List<SessionSearchHit> {
        val workspaceId = getOrCreateActiveWorkspace().id
        return searchSessionMessages(workspaceId, query, limit)
    }

    suspend fun searchSessionMessages(workspaceId: String, query: String, limit: Int): List<SessionSearchHit> = withStoreLock {
        val terms = normalizeTerms(query)
        if (terms.isEmpty()) return@withStoreLock emptyList()
        val conversations = loadSnapshot().conversations
            .filter { !it.deleted && it.workspaceId == workspaceId }
            .associateBy { it.id }
        index.searchableMessages().mapNotNull { message ->
            val conversation = conversations[message.conversationId] ?: return@mapNotNull null
            val score = score(message.content, terms)
            if (score <= 0) null else SessionSearchHit(
                conversationId = conversation.id,
                messageId = message.id,
                title = conversation.title?.takeIf { it.isNotBlank() } ?: "Conversation ${conversation.id}",
                snippet = buildSnippet(message.content, terms),
                timestampEpochMs = message.createdAtEpochMs,
                score = score
            )
        }.sortedWith(compareByDescending<SessionSearchHit> { it.score }.thenByDescending { it.timestampEpochMs })
            .take(limit)
    }

    suspend fun rebuildIndexFromFiles(): Unit = withStoreLock {
        beginFileChange()
        publishSnapshot(refreshIndex())
    }

    private suspend fun createConversationInternal(workspace: IndexedWorkspace): ConversationSummary {
        val previousSnapshot = loadSnapshot()
        repeat(8) {
            val id = UUID.randomUUID().toString()
            val path = listOf(WORKSPACES_DIR, workspace.folderName, "conversation-$id.jsonl")
            if (storage.readText(path) !is StorageReadResult.Missing) return@repeat
            beginFileChange(path)
            storage.createFileExclusive(path, JSONL_MIME_TYPE)
            appendEvent(path, conversationCreatedEvent(id, workspace.id, System.currentTimeMillis()))
            val snapshot = refreshConversation(previousSnapshot, path, id)
            index.setActiveConversationId(workspace.id, id)
            publishSnapshot(snapshot)
            return snapshot.conversations.first { it.id == id }.toSummary()
        }
        throw IllegalStateException("Could not allocate a unique conversation ID")
    }

    private suspend fun resolveActiveWorkspace(snapshot: ConversationIndexSnapshot): IndexedWorkspace {
        val workspaces = snapshot.activeWorkspaces()
        val selected = index.activeWorkspaceId()?.let { id -> workspaces.firstOrNull { it.id == id } }
        return selected ?: workspaces.firstOrNull()
            ?: throw IllegalStateException("No workspaces found")
    }

    private suspend fun ensureWorkspace(snapshot: ConversationIndexSnapshot): ConversationIndexSnapshot {
        if (snapshot.activeWorkspaces().isNotEmpty()) return snapshot
        createWorkspaceInternal("Personal", snapshot)
        return checkNotNull(snapshotCache)
    }

    private suspend fun createWorkspaceInternal(name: String, snapshot: ConversationIndexSnapshot): IndexedWorkspace {
        val id = UUID.randomUUID().toString()
        val folderName = "$id-${slugify(name)}"
        beginFileChange()
        storage.ensureDirectory(listOf(WORKSPACES_DIR, folderName))
        val path = listOf(WORKSPACES_DIR, folderName, WORKSPACE_FILE)
        storage.createFileExclusive(path, JSONL_MIME_TYPE)
        appendEvent(path, workspaceEvent(WORKSPACE_CREATED, id, name))
        val refreshed = refreshWorkspace(folderName, snapshot)
        val workspace = refreshed.workspaces.first { it.id == id && !it.deleted }
        index.setActiveWorkspaceId(id)
        publishSnapshot(refreshed)
        return workspace
    }

    private suspend fun loadSnapshot(): ConversationIndexSnapshot {
        val identity = storage.identity
        val state = index.cacheState()
        val latestState = ROOT_CACHE_STATES[identity]
        if (state != null && state.startsWith(cachePrefix) && state != cachePrefix + "dirty" &&
            (latestState == null || latestState == state)
        ) {
            snapshotCache?.takeIf {
                snapshotState == state && snapshotRevision == (ROOT_REVISIONS[identity] ?: 0L)
            }?.let { return it }
            val cached = index.readSnapshot()
            if (cached.workspaces.isNotEmpty()) {
                rememberSnapshot(cached, state)
                return cached
            }
        }
        clearSnapshot()
        beginFileChange()
        if (state != null && !state.startsWith(cachePrefix)) {
            val cacheIdentity = index.cacheIdentity
            INDEX_BINDINGS[cacheIdentity] = (INDEX_BINDINGS[cacheIdentity] ?: 0L) + 1L
            index.clearSelections()
        }
        migrateLegacyFolders()
        val legacySelections = migrateLegacyStorage()
        val snapshot = refreshIndex()
        if (legacySelections != null) {
            legacySelections.activeWorkspaceId
                ?.takeIf { id -> snapshot.activeWorkspaces().any { it.id == id } }
                ?.let { index.setActiveWorkspaceId(it) }
            legacySelections.activeConversationIds.forEach { (workspaceId, conversationId) ->
                if (snapshot.activeConversations(workspaceId).any { it.id == conversationId }) {
                    index.setActiveConversationId(workspaceId, conversationId)
                }
            }
            // The converted files and rebuilt Room cache have both verified successfully.
            storage.delete(METADATA_PATH)
            storage.delete(METADATA_BACKUP_PATH)
        }
        publishSnapshot(snapshot)
        return snapshot
    }

    private fun migrateLegacyFolders() {
        val rootChildren = storage.listChildren(emptyList())
        val legacyFolders = rootChildren.filter { it.isDirectory && it.name.startsWith("workspace-") }
        if (legacyFolders.isEmpty()) return

        invalidateSnapshotBeforeMutation()
        storage.ensureDirectory(listOf(WORKSPACES_DIR))
        legacyFolders.forEach { folder ->
            val oldFolder = folder.name
            val newFolder = oldFolder.removePrefix("workspace-")
            if (newFolder.isNotBlank()) {
                val newFolderPath = listOf(WORKSPACES_DIR, newFolder)
                storage.ensureDirectory(newFolderPath)

                val children = storage.listChildren(listOf(oldFolder))
                children.filter { !it.isDirectory }.forEach { child ->
                    val oldFilePath = listOf(oldFolder, child.name)
                    val newFilePath = newFolderPath + child.name
                    val result = storage.readText(oldFilePath)
                    if (result is StorageReadResult.Found) {
                        storage.writeText(newFilePath, result.text, JSONL_MIME_TYPE)
                    }
                }
                storage.delete(listOf(oldFolder))
            }
        }
    }

    private fun clearSnapshot() {
        snapshotCache = null
        snapshotState = null
        snapshotRevision = null
    }

    private fun invalidateSnapshotBeforeMutation() {
        val identity = storage.identity
        ROOT_REVISIONS[identity] = (ROOT_REVISIONS[identity] ?: 0L) + 1L
        ROOT_CACHE_STATES[identity] = cachePrefix + "dirty"
        clearSnapshot()
    }

    private suspend fun beginFileChange(path: List<String> = emptyList()) {
        invalidateSnapshotBeforeMutation()
        // Persist before touching files; failed indexing or selection must remain recoverable.
        index.setCacheState(cachePrefix + "dirty")
        val key = storage.identity to path
        FILE_REVISIONS[key] = (FILE_REVISIONS[key] ?: 0L) + 1L
    }

    private fun rememberSnapshot(snapshot: ConversationIndexSnapshot, state: String) {
        snapshotCache = snapshot
        snapshotState = state
        snapshotRevision = ROOT_REVISIONS[storage.identity] ?: 0L
        ROOT_CACHE_STATES[storage.identity] = state
    }

    private suspend fun publishSnapshot(snapshot: ConversationIndexSnapshot) {
        // The clean marker is the final durable write, after every selection/index/cleanup step.
        val state = cachePrefix + UUID.randomUUID()
        index.setCacheState(state)
        rememberSnapshot(snapshot, state)
    }

    private suspend fun refreshIndex(): ConversationIndexSnapshot {
        clearSnapshot()
        val snapshot = scanEventFiles()
        index.replaceFrom(snapshot)
        return snapshot
    }

    private fun readConversation(path: List<String>): IndexedConversation {
        val raw = (storage.readText(path) as? StorageReadResult.Found)?.text
            ?: throw IllegalStateException("Conversation file is unavailable: ${path.last()}")
        return parseConversation(path, raw)
    }

    private fun parseConversation(path: List<String>, raw: String): IndexedConversation =
        foldConversation(raw, path)
            ?: throw IllegalStateException("Conversation file is invalid: ${path.last()}")

    private suspend fun refreshConversation(
        previousSnapshot: ConversationIndexSnapshot,
        path: List<String>,
        conversationId: String
    ): ConversationIndexSnapshot {
        val conversation = readConversation(path)
        check(conversation.id == conversationId) { "Conversation identity changed: ${path.last()}" }
        return cacheConversation(conversation, previousSnapshot, retainMessages = true)
    }

    private suspend fun cacheConversation(
        conversation: IndexedConversation, snapshot: ConversationIndexSnapshot, retainMessages: Boolean
    ): ConversationIndexSnapshot {
        val previous = snapshot.conversations.firstOrNull {
            it.filePath == conversation.filePath || it.id == conversation.id
        }
        check(previous == null || (previous.id == conversation.id &&
            previous.workspaceId == conversation.workspaceId && previous.filePath == conversation.filePath)) {
            "Conversation file identity changed: ${conversation.filePath.last()}"
        }
        index.upsertConversation(conversation)
        val cached = if (retainMessages) conversation else conversation.copy(messages = emptyList(), messagesLoaded = false)
        return snapshot.copy(conversations = snapshot.conversations.filterNot { it.id == conversation.id } + cached)
    }

    private suspend fun refreshWorkspace(folder: String, snapshot: ConversationIndexSnapshot): ConversationIndexSnapshot {
        val raw = (storage.readText(listOf(WORKSPACES_DIR, folder, WORKSPACE_FILE)) as? StorageReadResult.Found)?.text
            ?: throw IllegalStateException("Workspace file is unavailable: $folder")
        val workspace = foldWorkspace(raw, folder) ?: throw IllegalStateException("Workspace file is invalid: $folder")
        val previous = snapshot.workspaces.firstOrNull { it.folderName == folder }
        check(previous == null || previous.id == workspace.id) { "Workspace identity changed: $folder" }
        index.upsertWorkspace(workspace)
        return snapshot.copy(workspaces = snapshot.workspaces.filterNot { it.id == workspace.id } + workspace)
    }

    override suspend fun reconcileHistory() {
        val (initial, folders, binding) = withStoreLock {
            val snapshot = loadSnapshot()
            Triple(snapshot, storage.listChildren(listOf(WORKSPACES_DIR)).filter { it.isDirectory }.map { it.name },
                INDEX_BINDINGS[index.cacheIdentity] ?: 0L)
        }
        val discoveredPaths = mutableSetOf<List<String>>()
        for (folder in folders) {
            val paths = withStoreLock {
                if (!isCleanCache(binding)) return@withStoreLock null
                val snapshot = loadSnapshot()
                beginFileChange()
                publishSnapshot(refreshWorkspace(folder, snapshot))
                storage.listChildren(listOf(WORKSPACES_DIR, folder))
                    .filter { !it.isDirectory && CONVERSATION_FILE_REGEX.matches(it.name) }
                    .map { listOf(WORKSPACES_DIR, folder, it.name) }
            } ?: return
            discoveredPaths.addAll(paths)
            for (path in paths) {
                yield()
                val revision = withStoreLock {
                    if (!isCleanCache(binding)) return@withStoreLock null
                    fileRevision(path)
                } ?: return
                // Provider reads and JSON folding never hold the foreground writer lock.
                val conversation = withContext(ioDispatcher) { readConversation(path) }
                val continued = withStoreLock {
                    if (!isCleanCache(binding)) return@withStoreLock false
                    if (fileRevision(path) != revision) return@withStoreLock true
                    val snapshot = loadSnapshot()
                    beginFileChange(path)
                    val refreshed = cacheConversation(conversation, snapshot,
                        retainMessages = snapshot.conversations.any { it.filePath == path && it.messagesLoaded })
                    publishSnapshot(refreshed)
                    true
                }
                if (!continued) return
            }
        }
        // Prune only entries present at acceptance; a newly created foreground chat wins.
        for (missing in initial.conversations.filter { !it.deleted && it.filePath !in discoveredPaths }) {
            yield()
            withStoreLock {
                if (!isCleanCache(binding)) return@withStoreLock
                val snapshot = loadSnapshot()
                if (storage.readText(missing.filePath) is StorageReadResult.Missing) {
                    beginFileChange(missing.filePath)
                    val deleted = missing.copy(deleted = true, messages = emptyList(), messagesLoaded = false)
                    publishSnapshot(cacheConversation(deleted, snapshot, retainMessages = false))
                }
            }
        }
        for (missing in initial.workspaces.filter { !it.deleted && it.folderName.isNotBlank() && it.folderName !in folders }) {
            yield()
            withStoreLock {
                if (!isCleanCache(binding)) return@withStoreLock
                val snapshot = loadSnapshot()
                if (storage.readText(listOf(WORKSPACES_DIR, missing.folderName, WORKSPACE_FILE)) is StorageReadResult.Missing) {
                    beginFileChange()
                    val deleted = missing.copy(deleted = true)
                    index.upsertWorkspace(deleted)
                    publishSnapshot(snapshot.copy(workspaces = snapshot.workspaces.filterNot { it.id == missing.id } + deleted))
                }
            }
        }
    }

    private fun fileRevision(path: List<String>): Pair<Long, Long> =
        (FILE_REVISIONS[storage.identity to emptyList()] ?: 0L) to (FILE_REVISIONS[storage.identity to path] ?: 0L)

    private suspend fun isCleanCache(binding: Long): Boolean =
        (INDEX_BINDINGS[index.cacheIdentity] ?: 0L) == binding && index.cacheState()?.let {
            it.startsWith(cachePrefix) && it != cachePrefix + "dirty" && ROOT_CACHE_STATES[storage.identity] == it
        } == true

    /**
     * JSONL is authoritative. This scan folds every entity log and then replaces the Room read model.
     * A Room failure cannot roll back or invalidate a successfully verified file append.
     */
    private fun scanEventFiles(): ConversationIndexSnapshot {
        val workspaces = mutableListOf<IndexedWorkspace>()
        val conversations = mutableListOf<IndexedConversation>()
        val folders = storage.listChildren(listOf(WORKSPACES_DIR)).filter { it.isDirectory }
        folders.forEach { folder ->
            val manifestPath = listOf(WORKSPACES_DIR, folder.name, WORKSPACE_FILE)
            val manifest = (storage.readText(manifestPath) as? StorageReadResult.Found)?.text ?: return@forEach
            foldWorkspace(manifest, folder.name)?.let(workspaces::add)
            storage.listChildren(listOf(WORKSPACES_DIR, folder.name))
                .filter { !it.isDirectory && CONVERSATION_FILE_REGEX.matches(it.name) }
                .forEach { entry ->
                    val path = listOf(WORKSPACES_DIR, folder.name, entry.name)
                    val raw = (storage.readText(path) as? StorageReadResult.Found)?.text ?: return@forEach
                    foldConversation(raw, path)?.let(conversations::add)
                }
        }
        conversations.map { it.workspaceId }.distinct().filter { workspaceId -> workspaces.none { it.id == workspaceId } }
            .forEach { missingId ->
                workspaces += IndexedWorkspace(
                    missingId, "Recovered Workspace", "", 0L,
                    conversations.filter { it.workspaceId == missingId }.maxOfOrNull { it.updatedAtEpochMs } ?: 0L,
                    false
                )
            }
        return ConversationIndexSnapshot(workspaces.distinctBy { it.id }, conversations.distinctBy { it.id })
    }

    private fun foldWorkspace(raw: String, folderName: String): IndexedWorkspace? {
        var id: String? = null
        var name: String? = null
        var createdAt = 0L
        var updatedAt = 0L
        var deleted = false
        parseJsonLines(raw).forEach { event ->
            val eventType = event.path("eventType").asText()
            if (eventType !in setOf(WORKSPACE_CREATED, WORKSPACE_RENAMED, WORKSPACE_DELETED)) return@forEach
            id = event.path("workspaceId").asText(id ?: "")
            name = event.path("name").asText(name ?: "Workspace")
            val timestamp = event.path("createdAtEpochMs").asLong(event.path("timestampEpochMs").asLong(0L))
            if (createdAt == 0L && timestamp > 0L) createdAt = timestamp
            updatedAt = maxOf(updatedAt, timestamp)
            if (eventType == WORKSPACE_DELETED) deleted = true
        }
        val workspaceId = id?.takeIf { it.isNotBlank() } ?: return null
        return IndexedWorkspace(workspaceId, name ?: "Workspace", folderName, createdAt, updatedAt, deleted)
    }

    private fun foldConversation(raw: String, path: List<String>): IndexedConversation? {
        var id: String? = null
        var workspaceId: String? = null
        var title: String? = null
        var createdAt = 0L
        var updatedAt = 0L
        var deleted = false
        val messages = mutableListOf<IndexedMessage>()
        val seenEventIds = mutableSetOf<String>()
        parseJsonLines(raw).forEachIndexed { ordinal, event ->
            when (event.path("eventType").asText()) {
                CONVERSATION_CREATED -> {
                    id = event.path("conversationId").asText()
                    workspaceId = event.path("workspaceId").asText()
                    title = event.path("title").takeUnless { it.isMissingNode || it.isNull }?.asText()
                    createdAt = event.path("createdAtEpochMs").asLong()
                    updatedAt = maxOf(updatedAt, createdAt)
                }
                MESSAGE_APPENDED, "" -> {
                    if (!event.has("role")) return@forEachIndexed
                    val conversation = id ?: event.path("conversationId").asText().toLegacyId()
                    if (conversation.isBlank()) return@forEachIndexed
                    val timestamp = event.path("createdAtEpochMs").asLong(System.currentTimeMillis())
                    val indexed = event.toIndexedMessage(conversation, ordinal.toLong(), timestamp)
                    if (seenEventIds.add(indexed.eventId)) {
                        messages += indexed
                        updatedAt = maxOf(updatedAt, timestamp)
                    }
                }
                TITLE_CHANGED -> {
                    title = event.path("title").asText()
                    updatedAt = maxOf(updatedAt, event.path("timestampEpochMs").asLong())
                }
                // membership = latest delete/restore event by append order
                CONVERSATION_DELETED -> {
                    deleted = true
                    updatedAt = maxOf(updatedAt, event.path("timestampEpochMs").asLong())
                }
                CONVERSATION_RESTORED -> {
                    deleted = false
                    updatedAt = maxOf(updatedAt, event.path("timestampEpochMs").asLong())
                }
            }
        }
        val conversationId = id?.takeIf { it.isNotBlank() } ?: return null
        val parentId = workspaceId?.takeIf { it.isNotBlank() } ?: return null
        if (title.isNullOrBlank()) title = messages.firstOrNull { it.role == ChatMessage.ROLE_USER }
            ?.content?.let(::buildConversationTitle)
        return IndexedConversation(conversationId, parentId, path, title, createdAt, updatedAt, deleted, messages)
    }

    private fun migrateLegacyStorage(): LegacySelections? {
        val primary = storage.readText(METADATA_PATH)
        val backup = storage.readText(METADATA_BACKUP_PATH)
        val candidates = listOfNotNull(
            (primary as? StorageReadResult.Found)?.text,
            (backup as? StorageReadResult.Found)?.text
        )
        val metadata = candidates.firstOrNull { candidate ->
            candidate.isNotBlank() && runCatching { objectMapper.readTree(candidate) }.isSuccess
        }
        if (candidates.isNotEmpty() && metadata == null) {
            throw IllegalStateException("Chat history metadata and backup are unreadable")
        }
        val selections = metadata?.let(::migrateFromMetadata)
        migrateHeaderlessFiles()
        return selections
    }

    private fun migrateFromMetadata(raw: String): LegacySelections {
        check(raw.isNotBlank()) { "Chat history metadata is empty" }
        invalidateSnapshotBeforeMutation()
        val root = objectMapper.readTree(raw)
        val workspaceFolders = mutableMapOf<Long, String>()
        root.path("workspaces").forEach { workspace ->
            val legacyId = workspace.path("id").asLong()
            val id = legacyId.toLegacyId()
            val name = workspace.path("name").asText("Recovered Workspace")
            val folder = workspace.path("folderName").asText("workspace-$legacyId-${slugify(name)}").let { oldFolder ->
                if (oldFolder.startsWith("workspace-")) oldFolder.removePrefix("workspace-") else oldFolder
            }
            workspaceFolders[legacyId] = folder
            storage.ensureDirectory(listOf(WORKSPACES_DIR, folder))
            ensureWorkspaceManifest(folder, id, name, workspace.path("createdAtEpochMs").asLong(System.currentTimeMillis()))
        }
        root.path("conversations").forEach { conversation ->
            val legacyId = conversation.path("id").asLong()
            val legacyWorkspaceId = conversation.path("workspaceId").asLong(1L)
            val workspaceId = legacyWorkspaceId.toLegacyId()
            val folder = conversation.path("workspaceFolderName").asText(
                workspaceFolders[legacyWorkspaceId] ?: "workspace-$legacyWorkspaceId-personal"
            ).let { oldFolder ->
                if (oldFolder.startsWith("workspace-")) oldFolder.removePrefix("workspace-") else oldFolder
            }
            storage.ensureDirectory(listOf(WORKSPACES_DIR, folder))
            ensureWorkspaceManifest(folder, workspaceId, "Recovered Workspace", conversation.path("createdAtEpochMs").asLong())
            val fileName = conversation.path("fileName").asText("conversation-$legacyId.jsonl")
            ensureConversationHeader(
                listOf(WORKSPACES_DIR, folder, fileName), legacyId.toLegacyId(), workspaceId,
                conversation.path("title").takeUnless { it.isMissingNode || it.isNull }?.asText(),
                conversation.path("createdAtEpochMs").asLong(System.currentTimeMillis())
            )
        }
        check(scanEventFiles().workspaces.isNotEmpty()) { "Legacy migration produced no recoverable workspaces" }
        val activeWorkspaceId = root.path("activeWorkspaceId").takeUnless { it.isMissingNode || it.isNull }
            ?.asLong()?.toLegacyId()
        val activeConversations = root.path("activeConversationIdsByWorkspace").fields().asSequence()
            .associate { (workspaceId, conversationId) ->
                workspaceId.toLongOrNull()?.toLegacyId().orEmpty() to conversationId.asLong().toLegacyId()
            }.filterKeys { it.isNotBlank() }
        val legacyActive = root.path("activeConversationId").takeUnless { it.isMissingNode || it.isNull }
            ?.asLong()?.toLegacyId()
        val mergedSelections = if (legacyActive != null && activeWorkspaceId != null) {
            activeConversations + (activeWorkspaceId to legacyActive)
        } else {
            activeConversations
        }
        return LegacySelections(activeWorkspaceId, mergedSelections)
    }

    private fun migrateHeaderlessFiles() {
        if (!storage.listChildren(emptyList()).any { it.isDirectory && it.name == WORKSPACES_DIR }) {
            return
        }
        storage.listChildren(listOf(WORKSPACES_DIR)).filter { it.isDirectory }.forEach { folder ->
            val numericWorkspaceId = WORKSPACE_NEW_LEGACY_REGEX.find(folder.name)?.groupValues?.get(1)?.toLongOrNull()
                ?: WORKSPACE_LEGACY_REGEX.find(folder.name)?.groupValues?.get(1)?.toLongOrNull()
            val workspaceId = numericWorkspaceId?.toLegacyId() ?: return@forEach
            val inferredName = folder.name.substringAfter("${numericWorkspaceId}-", "Recovered Workspace")
                .split('-').joinToString(" ") { it.replaceFirstChar { char -> char.titlecase(Locale.US) } }
            ensureWorkspaceManifest(folder.name, workspaceId, inferredName, System.currentTimeMillis())
            storage.listChildren(listOf(WORKSPACES_DIR, folder.name)).filter { !it.isDirectory }.forEach { entry ->
                val legacyConversationId = CONVERSATION_LEGACY_REGEX.matchEntire(entry.name)
                    ?.groupValues?.get(1)?.toLongOrNull() ?: return@forEach
                ensureConversationHeader(
                    listOf(WORKSPACES_DIR, folder.name, entry.name), legacyConversationId.toLegacyId(), workspaceId,
                    null, System.currentTimeMillis()
                )
            }
        }
    }

    private fun ensureWorkspaceManifest(folder: String, id: String, name: String, createdAt: Long) {
        val path = listOf(WORKSPACES_DIR, folder, WORKSPACE_FILE)
        when (val result = storage.readText(path)) {
            StorageReadResult.Missing -> {
                invalidateSnapshotBeforeMutation()
                storage.createFileExclusive(path, JSONL_MIME_TYPE)
                appendEvent(path, workspaceEvent(WORKSPACE_CREATED, id, name, createdAt))
            }
            is StorageReadResult.Found -> check(foldWorkspace(result.text, folder) != null) {
                "Workspace manifest is invalid: $WORKSPACES_DIR/$folder/$WORKSPACE_FILE"
            }
        }
    }

    private fun ensureConversationHeader(
        path: List<String>, id: String, workspaceId: String, title: String?, createdAt: Long
    ) {
        val result = storage.readText(path)
        val existing = (result as? StorageReadResult.Found)?.text.orEmpty()
        val first = existing.lineSequence().firstOrNull { it.isNotBlank() }
            ?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }
        if (first?.path("eventType")?.asText() == CONVERSATION_CREATED) return
        invalidateSnapshotBeforeMutation()
        val header = objectMapper.writeValueAsString(conversationCreatedEvent(id, workspaceId, createdAt, title))
        val migrated = buildString {
            append(header).append('\n')
            if (existing.isNotBlank()) append(existing).also { if (!existing.endsWith("\n")) append('\n') }
        }
        if (result is StorageReadResult.Missing) {
            storage.createFileExclusive(path, JSONL_MIME_TYPE)
        }
        storage.replaceTextVerified(path, migrated, JSONL_MIME_TYPE)
        val verified = (storage.readText(path) as? StorageReadResult.Found)?.text
        check(verified != null && foldConversation(verified, path) != null) {
            "Conversation migration verification failed: ${path.joinToString("/")}"
        }
    }

    private fun parseJsonLines(raw: String): List<JsonNode> {
        val lines = raw.lineSequence().filter { it.isNotBlank() }.toList()
        return buildList {
            lines.forEachIndexed { index, line ->
                val parsed = runCatching { objectMapper.readTree(line) }
                if (parsed.isSuccess) add(parsed.getOrThrow())
                else if (index != lines.lastIndex) throw parsed.exceptionOrNull()!!
            }
        }
    }

    private fun workspaceEvent(type: String, id: String, name: String, timestamp: Long = System.currentTimeMillis()) =
        baseEvent(type).apply {
            put("workspaceId", id)
            put("name", name)
            if (type == WORKSPACE_CREATED) put("createdAtEpochMs", timestamp) else put("timestampEpochMs", timestamp)
        }

    private fun conversationCreatedEvent(
        id: String, workspaceId: String, createdAt: Long, title: String? = null
    ) = baseEvent(CONVERSATION_CREATED).apply {
        put("conversationId", id)
        put("workspaceId", workspaceId)
        if (title == null) putNull("title") else put("title", title)
        put("createdAtEpochMs", createdAt)
    }

    private fun conversationTitleEvent(id: String, title: String) = baseEvent(TITLE_CHANGED).apply {
        put("conversationId", id)
        put("title", title)
        put("timestampEpochMs", System.currentTimeMillis())
    }

    private fun messageEvent(conversationId: String, draft: ConversationMessageDraft) = baseEvent(MESSAGE_APPENDED).apply {
        put("eventId", draft.eventId ?: UUID.randomUUID().toString())
        put("id", randomPositiveLong())
        put("conversationId", conversationId)
        put("role", draft.role)
        put("content", draft.content)
        put("kind", draft.kind)
        putNullable("turnId", draft.turnId)
        putNullable("toolCallId", draft.toolCallId)
        putNullable("toolName", draft.toolName)
        putNullable("toolArgumentsJson", draft.toolArgumentsJson)
        put("isError", draft.isError)
        putNullable("reasoningText", draft.reasoningText)
        putNullable("reasoningSummary", draft.reasoningSummary)
        putNullable("encryptedReasoning", draft.encryptedReasoning)
        put("includeInPrompt", draft.includeInPrompt)
        put("searchable", draft.searchable)
        put("createdAtEpochMs", System.currentTimeMillis())
    }

    private fun baseEvent(type: String): ObjectNode = objectMapper.createObjectNode().apply {
        put("schemaVersion", SCHEMA_VERSION)
        put("eventType", type)
    }

    private fun repairInterruptedTailIfNeeded(path: List<String>): String? {
        val existing = (storage.readText(path) as? StorageReadResult.Found)?.text ?: return null
        if (existing.isEmpty()) return existing
        val lines = existing.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) {
            if (!existing.endsWith("\n")) {
                storage.replaceTextVerified(path, "", JSONL_MIME_TYPE)
                return ""
            }
            return existing
        }
        if (runCatching { objectMapper.readTree(lines.last()) }.isSuccess) {
            return existing
        }
        val validPrefix = lines.dropLast(1)
        validPrefix.forEach { objectMapper.readTree(it) }
        val sanitized = if (validPrefix.isEmpty()) "" else validPrefix.joinToString("\n", postfix = "\n")
        storage.replaceTextVerified(path, sanitized, JSONL_MIME_TYPE)
        return sanitized
    }

    private fun appendEvent(path: List<String>, event: ObjectNode) {
        storage.appendLine(path, objectMapper.writeValueAsString(event), JSONL_MIME_TYPE)
    }

    private suspend fun <T> withStoreLock(block: suspend () -> T): T = withContext(ioDispatcher) {
        PROCESS_WRITER_MUTEX.withLock {
            storage.ensureReady()
            block()
        }
    }

    private fun IndexedConversation.toSummary() = ConversationSummary(id, title, updatedAtEpochMs)

    private fun IndexedMessage.toStoredMessage() = StoredChatMessage(
        id, role, content, kind, turnId, toolCallId, toolName, toolArgumentsJson, isError,
        reasoningText, reasoningSummary, encryptedReasoning, includeInPrompt, searchable
    )

    private fun JsonNode.toIndexedMessage(
        conversationId: String, ordinal: Long, timestamp: Long
    ) = IndexedMessage(
        eventId = path("eventId").asText("legacy-message-${path("id").asLong()}-$ordinal"),
        id = path("id").asLong(randomPositiveLong()),
        conversationId = conversationId,
        ordinal = ordinal,
        role = path("role").asText(),
        content = path("content").asText(),
        kind = path("kind").asText("message"),
        turnId = nullableText("turnId"),
        toolCallId = nullableText("toolCallId"),
        toolName = nullableText("toolName"),
        toolArgumentsJson = nullableText("toolArgumentsJson"),
        isError = path("isError").asBoolean(false),
        reasoningText = nullableText("reasoningText"),
        reasoningSummary = nullableText("reasoningSummary"),
        encryptedReasoning = nullableText("encryptedReasoning"),
        includeInPrompt = path("includeInPrompt").asBoolean(true),
        searchable = path("searchable").asBoolean(true),
        createdAtEpochMs = timestamp
    )

    private fun JsonNode.nullableText(field: String): String? = get(field)?.takeUnless { it.isNull }?.asText()

    private fun ObjectNode.putNullable(field: String, value: String?) {
        if (value == null) putNull(field) else put(field, value)
    }

    private fun Long.toLegacyId() = "legacy-$this"
    private fun String.toLegacyId() = toLongOrNull()?.toLegacyId() ?: this

    private fun ConversationIndexSnapshot.activeWorkspaces() = workspaces.filterNot { it.deleted }
    private fun ConversationIndexSnapshot.activeConversations(workspaceId: String) =
        conversations.filter { it.workspaceId == workspaceId && !it.deleted }

    private fun slugify(value: String): String = value.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "workspace" }

    private fun buildConversationTitle(content: String): String {
        val normalized = content.trim().replace(Regex("\\s+"), " ")
        return when {
            normalized.isBlank() -> "New conversation"
            normalized.length <= 48 -> normalized
            else -> normalized.take(47).trimEnd() + "…"
        }
    }

    private fun normalizeTerms(query: String): List<String> = query.lowercase(Locale.US)
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.length >= 2 }
        .distinct()

    private fun score(content: String, terms: List<String>): Int {
        val haystack = content.lowercase(Locale.US)
        return terms.sumOf { term -> Regex(Regex.escape(term)).findAll(haystack).count() }
    }

    private fun buildSnippet(content: String, terms: List<String>): String {
        val index = terms.map { content.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
        val start = (index - 48).coerceAtLeast(0)
        val end = (start + 180).coerceAtMost(content.length)
        return (if (start > 0) "…" else "") + content.substring(start, end).trim() +
            (if (end < content.length) "…" else "")
    }

    private fun randomPositiveLong(): Long = UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE

    private data class LegacySelections(
        val activeWorkspaceId: String?,
        val activeConversationIds: Map<String, String>
    )

    companion object {
        private val PROCESS_WRITER_MUTEX = Mutex()
        // All revisions/bindings are accessed only under PROCESS_WRITER_MUTEX.
        private val ROOT_REVISIONS = mutableMapOf<String, Long>()
        private val ROOT_CACHE_STATES = mutableMapOf<String, String>()
        private val FILE_REVISIONS = mutableMapOf<Pair<String, List<String>>, Long>()
        private val INDEX_BINDINGS = java.util.WeakHashMap<Any, Long>()
        private const val SCHEMA_VERSION = 1
        private const val JSONL_MIME_TYPE = "application/x-ndjson"
        private const val WORKSPACES_DIR = "workspaces"
        private const val WORKSPACE_FILE = "workspace.jsonl"
        private const val WORKSPACE_CREATED = "workspaceCreated"
        private const val WORKSPACE_RENAMED = "workspaceRenamed"
        private const val WORKSPACE_DELETED = "workspaceDeleted"
        private const val CONVERSATION_CREATED = "conversationCreated"
        private const val MESSAGE_APPENDED = "messageAppended"
        private const val TITLE_CHANGED = "titleChanged"
        private const val CONVERSATION_DELETED = "conversationDeleted"
        private const val CONVERSATION_RESTORED = "conversationRestored"
        private val METADATA_PATH = listOf("metadata.json")
        private val METADATA_BACKUP_PATH = listOf("metadata.backup.json")
        private val CONVERSATION_FILE_REGEX = Regex("^conversation-.+\\.jsonl$")
        private val CONVERSATION_LEGACY_REGEX = Regex("^conversation-(\\d+)\\.jsonl$")
        private val WORKSPACE_LEGACY_REGEX = Regex("^workspace-(\\d+)(?:-|$)")
        private val WORKSPACE_NEW_LEGACY_REGEX = Regex("^(\\d+)(?:-|$)")
    }
}

data class SessionSearchHit(
    val conversationId: String,
    val messageId: Long,
    val title: String,
    val snippet: String,
    val timestampEpochMs: Long,
    val score: Int
)

package com.aibyjohannes.alfred.data.local

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
class DocumentChatHistoryStorageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var rootDir: File
    private lateinit var authority: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        rootDir = temporaryFolder.newFolder("saf-root")
        authority = "com.aibyjohannes.alfred.test.documents.${System.nanoTime()}"
        TestLocalDocumentsProvider.rootsByAuthority[authority] = rootDir
        val providerInfo = ProviderInfo().apply {
            this.authority = this@DocumentChatHistoryStorageTest.authority
            exported = true
            grantUriPermissions = true
        }
        val provider = Robolectric.buildContentProvider(TestLocalDocumentsProvider::class.java)
            .create(providerInfo)
            .get()
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    @Test
    fun `appendLine starts on a new line when document lacks trailing newline`() {
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, ROOT_DOC_ID)
        val storage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val path = listOf("interrupted.jsonl")
        storage.writeText(path, "{\"partial\":true", "application/x-ndjson")

        storage.appendLine(path, "{\"complete\":true}", "application/x-ndjson")

        val result = storage.readText(path) as StorageReadResult.Found
        assertEquals("{\"partial\":true\n{\"complete\":true}\n", result.text)
    }

    @Test
    fun `document provider store preserves history and new message after interrupted JSONL tail`() = runTest {
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, ROOT_DOC_ID)
        val firstStorage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val firstStore = FileConversationStore(firstStorage)
        val chat = firstStore.getOrCreateActiveConversation()
        firstStore.appendMessage(chat.id, "user", "earlier document message")

        // Simulate an interrupted partial JSONL tail without trailing newline on disk.
        val conversationFile = rootDir.walkTopDown()
            .first { it.isFile && it.name == "conversation-${chat.id}.jsonl" }
        conversationFile.appendText("{\"schemaVersion\":1,\"eventType\":\"messageAppended\",\"content\":\"cut-off")

        val reopenedStorage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val reopenedStore = FileConversationStore(reopenedStorage)
        reopenedStore.appendMessage(chat.id, "assistant", "new document message")

        val freshStorage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val freshStore = FileConversationStore(freshStorage)
        assertEquals(
            listOf("earlier document message", "new document message"),
            freshStore.loadMessages(chat.id).map { it.content }
        )
    }

    @Test
    fun `document provider store preserves complete final record missing trailing newline`() = runTest {
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, ROOT_DOC_ID)
        val firstStorage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val firstStore = FileConversationStore(firstStorage)
        val chat = firstStore.getOrCreateActiveConversation()
        firstStore.appendMessage(chat.id, "user", "earlier complete record")

        val conversationFile = rootDir.walkTopDown()
            .first { it.isFile && it.name == "conversation-${chat.id}.jsonl" }
        conversationFile.writeText(conversationFile.readText().trimEnd('\n'))

        val reopenedStore = FileConversationStore(DocumentChatHistoryStorage.fromParentUri(context, treeUri))
        reopenedStore.appendMessage(chat.id, "assistant", "next document record")

        val freshStore = FileConversationStore(DocumentChatHistoryStorage.fromParentUri(context, treeUri))
        assertEquals(
            listOf("earlier complete record", "next document record"),
            freshStore.loadMessages(chat.id).map { it.content }
        )
    }

    @Test
    fun `cold scan across many document provider conversations avoids per-file directory queries`() = runTest {
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, ROOT_DOC_ID)
        val writerStore = FileConversationStore(DocumentChatHistoryStorage.fromParentUri(context, treeUri))
        repeat(40) { index ->
            val chat = writerStore.createConversation()
            writerStore.appendMessage(chat.id, "user", "Conversation #$index")
        }

        // Fresh storage + fresh in-memory index simulates a cold install rebuild.
        TestLocalDocumentsProvider.queryCountsByAuthority[authority] = 0
        val coldStorage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val coldStore = FileConversationStore(coldStorage)

        val conversations = coldStore.listConversations()
        val queryCount = TestLocalDocumentsProvider.queryCountsByAuthority[authority] ?: 0

        assertEquals(40, conversations.size)
        org.junit.Assert.assertTrue(
            "Expected O(directories) SAF queries during 40-chat cold scan, but saw $queryCount",
            queryCount <= 15
        )
    }

    @Test
    fun `external file deletion invalidates cached document URI and returns Missing`() {
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, ROOT_DOC_ID)
        val storage = DocumentChatHistoryStorage.fromParentUri(context, treeUri)
        val path = listOf("workspaces", "test-ws", "chat.jsonl")
        storage.writeText(path, "hello\n", "application/x-ndjson")

        // Populate directory child cache.
        val entries = storage.listChildren(listOf("workspaces", "test-ws"))
        assertEquals(listOf("chat.jsonl"), entries.map { it.name })

        // Delete the backing file externally (simulating Syncthing / file manager removal).
        val backingFile = rootDir.walkTopDown().first { it.isFile && it.name == "chat.jsonl" }
        org.junit.Assert.assertTrue(backingFile.delete())

        assertEquals(StorageReadResult.Missing, storage.readText(path))
    }

    companion object {
        private const val ROOT_DOC_ID = "root"
    }

    class TestLocalDocumentsProvider : ContentProvider() {
        companion object {
            val rootsByAuthority = mutableMapOf<String, File>()
            val queryCountsByAuthority = mutableMapOf<String, Int>()
            private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.COLUMN_SIZE
            )
        }

        private var authorityName: String = ""

        override fun attachInfo(context: Context?, info: ProviderInfo?) {
            authorityName = info?.authority.orEmpty()
            super.attachInfo(context, info)
        }

        override fun onCreate(): Boolean = true

        private fun rootDir(): File = requireNotNull(rootsByAuthority[authorityName]) {
            "No root registered for $authorityName"
        }

        private fun resolveFile(documentId: String): File {
            if (documentId == ROOT_DOC_ID || documentId.isEmpty()) return rootDir()
            val relative = documentId.removePrefix("$ROOT_DOC_ID/")
            return File(rootDir(), relative)
        }

        private fun toDocumentId(file: File): String {
            val rootPath = rootDir().canonicalPath
            val filePath = file.canonicalPath
            return if (filePath == rootPath) ROOT_DOC_ID else "$ROOT_DOC_ID/${filePath.removePrefix("$rootPath/")}"
        }

        private fun documentIdFromUri(uri: Uri): String =
            runCatching { DocumentsContract.getDocumentId(uri) }
                .getOrElse { DocumentsContract.getTreeDocumentId(uri) }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            queryCountsByAuthority[authorityName] = (queryCountsByAuthority[authorityName] ?: 0) + 1
            val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
            val segments = uri.pathSegments
            val isChildren = segments.lastOrNull() == "children"
            return if (isChildren) {
                val parentId = segments[segments.size - 2]
                val dir = resolveFile(parentId)
                if (!dir.exists() || !dir.isDirectory) throw FileNotFoundException("Not a dir: $parentId")
                MatrixCursor(cols).apply {
                    dir.listFiles().orEmpty().sortedBy { it.name }.forEach { addFileRow(this, cols, it) }
                }
            } else {
                val docId = documentIdFromUri(uri)
                val file = resolveFile(docId)
                if (!file.exists()) throw FileNotFoundException("Missing $docId")
                MatrixCursor(cols).apply { addFileRow(this, cols, file) }
            }
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            val bundle = extras ?: return null
            val targetUri = bundle.getParcelable<Uri>("uri") ?: return null
            val treeUri = DocumentsContract.buildTreeDocumentUri(authorityName, ROOT_DOC_ID)
            return when (method) {
                "android:createDocument" -> {
                    val parentId = documentIdFromUri(targetUri)
                    val mimeType = bundle.getString(DocumentsContract.Document.COLUMN_MIME_TYPE).orEmpty()
                    val displayName = bundle.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME).orEmpty()
                    val parent = resolveFile(parentId)
                    parent.mkdirs()
                    val target = File(parent, displayName)
                    if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                        check(target.mkdirs() || target.isDirectory) { "Could not create dir $displayName" }
                    } else {
                        check(target.createNewFile()) { "Could not create file $displayName" }
                    }
                    val createdUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, toDocumentId(target))
                    Bundle().apply { putParcelable("uri", createdUri) }
                }
                "android:renameDocument" -> {
                    val docId = documentIdFromUri(targetUri)
                    val displayName = bundle.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME).orEmpty()
                    val source = resolveFile(docId)
                    val target = File(source.parentFile!!, displayName)
                    check(source.renameTo(target)) { "Could not rename $docId to $displayName" }
                    val renamedUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, toDocumentId(target))
                    Bundle().apply { putParcelable("uri", renamedUri) }
                }
                "android:deleteDocument", "android:removeDocument" -> {
                    val docId = documentIdFromUri(targetUri)
                    val target = resolveFile(docId)
                    val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()
                    check(deleted) { "Could not delete $docId" }
                    Bundle()
                }
                else -> super.call(method, arg, extras)
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val docId = documentIdFromUri(uri)
            val file = resolveFile(docId)
            val accessMode = ParcelFileDescriptor.parseMode(mode)
            if (!file.exists() && mode.contains("w")) {
                file.parentFile?.mkdirs()
                file.createNewFile()
            }
            return ParcelFileDescriptor.open(file, accessMode)
        }

        override fun getType(uri: Uri): String? {
            val file = resolveFile(documentIdFromUri(uri))
            return if (file.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/x-ndjson"
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        private fun addFileRow(cursor: MatrixCursor, cols: Array<out String>, file: File) {
            val row = cursor.newRow()
            val mime = if (file.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/x-ndjson"
            val flags = DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
                if (file.isDirectory) DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE else 0
            cols.forEach { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.add(toDocumentId(file))
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> row.add(file.name)
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> row.add(mime)
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.add(file.lastModified())
                    DocumentsContract.Document.COLUMN_FLAGS -> row.add(flags)
                    DocumentsContract.Document.COLUMN_SIZE -> row.add(if (file.isFile) file.length() else 0L)
                    else -> row.add(null)
                }
            }
        }
    }
}

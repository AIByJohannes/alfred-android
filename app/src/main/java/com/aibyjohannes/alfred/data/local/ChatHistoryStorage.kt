package com.aibyjohannes.alfred.data.local

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

interface ChatHistoryStorage {
    /** Stable identity of the resolved history root, not its user-facing parent folder. */
    val identity: String
    val supportsAtomicReplace: Boolean
    fun ensureReady()
    fun ensureDirectory(path: List<String>)
    fun readText(path: List<String>): StorageReadResult
    fun listChildren(path: List<String>): List<StorageEntry>
    fun createFileExclusive(path: List<String>, mimeType: String = "text/plain")
    fun renameDirectory(path: List<String>, newName: String)
    fun writeText(path: List<String>, text: String, mimeType: String = "text/plain")
    fun appendLine(path: List<String>, line: String, mimeType: String = "text/plain")
    fun replaceTextVerified(path: List<String>, text: String, mimeType: String = "text/plain")
    fun delete(path: List<String>)
}

sealed interface StorageReadResult {
    data class Found(val text: String) : StorageReadResult
    data object Missing : StorageReadResult
}

data class StorageEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long
)

class FileChatHistoryStorage(
    private val rootDir: File
) : ChatHistoryStorage {
    override val identity: String by lazy { rootDir.canonicalPath }
    override val supportsAtomicReplace: Boolean = true
    override fun ensureReady() {
        check(rootDir.isDirectory || rootDir.mkdirs()) {
            "Chat history root is not a usable directory: ${rootDir.path}"
        }
    }

    override fun ensureDirectory(path: List<String>) {
        val directory = directoryAt(path)
        check(directory.isDirectory || directory.mkdirs()) {
            "Could not create directory: ${path.joinToString("/")}"
        }
    }

    override fun readText(path: List<String>): StorageReadResult {
        val file = fileAt(path)
        return if (file.exists()) {
            StorageReadResult.Found(file.readText())
        } else {
            StorageReadResult.Missing
        }
    }

    override fun listChildren(path: List<String>): List<StorageEntry> {
        val directory = if (path.isEmpty()) rootDir else directoryAt(path)
        if (!directory.exists()) return emptyList()
        check(directory.isDirectory) { "Not a directory: ${path.joinToString("/")}" }
        val children = directory.listFiles()
            ?: throw IllegalStateException("Could not list directory: ${path.joinToString("/")}")
        return children.map { child ->
            StorageEntry(child.name, child.isDirectory, if (child.isFile) child.length() else 0L)
        }
    }

    override fun createFileExclusive(path: List<String>, mimeType: String) {
        val file = fileAt(path)
        file.parentFile?.mkdirs()
        check(file.createNewFile()) { "File already exists: ${path.joinToString("/")}" }
    }

    override fun renameDirectory(path: List<String>, newName: String) {
        require(path.isNotEmpty()) { "Path must not be empty" }
        requireValidNewName(newName)
        val source = directoryAt(path)
        check(source.isDirectory) { "Directory does not exist: ${path.joinToString("/")}" }
        val parent = source.parentFile ?: throw IllegalStateException("Directory has no parent: ${path.joinToString("/")}")
        val target = File(parent, newName)
        check(!target.exists()) { "Directory already exists: ${path.dropLast(1).plus(newName).joinToString("/")}" }
        runCatching {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }.getOrElse {
            Files.move(source.toPath(), target.toPath())
        }
        check(target.isDirectory && !source.exists()) { "Rename verification failed: ${path.joinToString("/")}" }
    }

    override fun writeText(path: List<String>, text: String, mimeType: String) {
        val file = fileAt(path)
        file.parentFile?.mkdirs()
        FileOutputStream(file, false).use { stream ->
            val writer = OutputStreamWriter(stream, Charsets.UTF_8)
            writer.write(text)
            writer.flush()
            stream.fd.sync()
        }
    }

    override fun appendLine(path: List<String>, line: String, mimeType: String) {
        val file = fileAt(path)
        file.parentFile?.mkdirs()
        val needsLeadingNewline = file.exists() && file.length() > 0L && !endsWithNewline(file)
        FileOutputStream(file, true).use { stream ->
            val writer = OutputStreamWriter(stream, Charsets.UTF_8)
            if (needsLeadingNewline) writer.write("\n")
            writer.write(line)
            writer.write("\n")
            writer.flush()
            stream.fd.sync()
        }
        check(endsWithCompleteLine(file.readText(), line)) { "Append verification failed: ${path.joinToString("/")}" }
    }

    private fun endsWithNewline(file: File): Boolean =
        java.io.RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length == 0L) return true
            raf.seek(length - 1)
            raf.read() == '\n'.code
        }

    override fun replaceTextVerified(path: List<String>, text: String, mimeType: String) {
        val target = fileAt(path)
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.tmp")
        FileOutputStream(temporary, false).use { stream ->
            val writer = OutputStreamWriter(stream, Charsets.UTF_8)
            writer.write(text)
            writer.flush()
            stream.fd.sync()
        }
        check(temporary.readText() == text) { "Temporary write verification failed: ${path.joinToString("/")}" }
        runCatching {
            Files.move(
                temporary.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        }.getOrElse {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        check(target.readText() == text) { "Replacement verification failed: ${path.joinToString("/")}" }
    }

    override fun delete(path: List<String>) {
        val file = fileAt(path)
        if (!file.exists()) return
        val deleted = if (file.isDirectory) {
            file.deleteRecursively()
        } else {
            file.delete()
        }
        check(deleted) { "Could not delete ${path.joinToString("/")}" }
    }

    private fun fileAt(path: List<String>): File {
        require(path.isNotEmpty()) { "Path must not be empty" }
        return path.fold(rootDir) { current, segment -> File(current, segment) }
    }

    private fun directoryAt(path: List<String>): File {
        return path.fold(rootDir) { current, segment -> File(current, segment) }
    }
}

class DocumentChatHistoryStorage private constructor(
    private val context: Context,
    private val rootUri: Uri
) : ChatHistoryStorage {
    private data class CachedDocument(
        val uri: Uri,
        val isDirectory: Boolean
    )

    private data class QueriedChild(
        val entry: StorageEntry,
        val document: CachedDocument
    )

    private val documentCache = ConcurrentHashMap<List<String>, CachedDocument>()

    override val identity: String by lazy {
        DocumentsContract.buildDocumentUri(
            requireNotNull(rootUri.authority),
            DocumentsContract.getDocumentId(rootUri)
        ).toString()
    }
    override val supportsAtomicReplace: Boolean = false
    override fun ensureReady() {
        val ready = runCatching {
            context.contentResolver.query(
                rootUri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null
            )?.use { cursor ->
                cursor.moveToFirst() &&
                    cursor.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR
            } == true
        }.getOrDefault(false)
        require(ready) {
            "Chat history folder is unavailable"
        }
    }

    override fun ensureDirectory(path: List<String>) {
        getOrCreateDirectory(path)
    }

    override fun readText(path: List<String>): StorageReadResult {
        require(path.isNotEmpty()) { "Path must not be empty" }
        val key = pathKey(path)
        val cached = documentCache[key]
        if (cached != null) {
            try {
                return StorageReadResult.Found(readDocumentText(cached.uri, path.last()))
            } catch (_: FileNotFoundException) {
                invalidatePath(path)
            }
        }
        val live = findDocument(path, useCache = false) ?: return StorageReadResult.Missing
        return try {
            StorageReadResult.Found(readDocumentText(live.uri, path.last()))
        } catch (_: FileNotFoundException) {
            invalidatePath(path)
            StorageReadResult.Missing
        }
    }

    override fun listChildren(path: List<String>): List<StorageEntry> {
        val directory = if (path.isEmpty()) {
            CachedDocument(rootUri, isDirectory = true)
        } else {
            findDocument(path, useCache = true) ?: return emptyList()
        }
        check(directory.isDirectory) { "Not a directory: ${path.joinToString("/")}" }
        val queried = try {
            queryChildren(context, directory.uri)
        } catch (_: FileNotFoundException) {
            if (path.isEmpty()) return emptyList()
            invalidatePath(path)
            val refreshed = findDocument(path, useCache = false) ?: return emptyList()
            check(refreshed.isDirectory) { "Not a directory: ${path.joinToString("/")}" }
            queryChildren(context, refreshed.uri)
        }
        replaceDirectChildrenCache(path, queried)
        return queried.map { it.entry }
    }

    override fun createFileExclusive(path: List<String>, mimeType: String) {
        require(path.isNotEmpty()) { "Path must not be empty" }
        val parentPath = path.dropLast(1)
        val current = getOrCreateDirectory(parentPath)
        invalidatePath(path)
        check(findChild(context, current, path.last()) == null) {
            "File already exists: ${path.joinToString("/")}"
        }
        val createdUri = createDocument(current, mimeType, path.last())
        documentCache[pathKey(path)] = CachedDocument(createdUri, isDirectory = false)
    }

    override fun renameDirectory(path: List<String>, newName: String) {
        require(path.isNotEmpty()) { "Path must not be empty" }
        requireValidNewName(newName)
        val parentPath = path.dropLast(1)
        val parent = if (parentPath.isEmpty()) {
            rootUri
        } else {
            findDocument(parentPath, useCache = true)?.takeIf { it.isDirectory }?.uri
                ?: throw IllegalStateException("Parent directory does not exist: ${parentPath.joinToString("/")}")
        }
        val source = findChild(context, parent, path.last())?.takeIf { it.isDirectory }?.uri
            ?: throw IllegalStateException("Directory does not exist: ${path.joinToString("/")}")
        check(findChild(context, parent, newName) == null) {
            "Directory already exists: ${parentPath.plus(newName).joinToString("/")}"
        }
        invalidatePath(path)
        invalidatePath(parentPath + newName)
        renameDocument(source, path.last(), newName)
        val renamed = findChild(context, parent, newName)?.takeIf { it.isDirectory }
            ?: throw IllegalStateException("Rename verification failed: ${path.joinToString("/")}")
        documentCache[pathKey(parentPath + newName)] = renamed
    }

    override fun writeText(path: List<String>, text: String, mimeType: String) {
        val fileUri = getOrCreateFile(path, mimeType)
        try {
            writeAndSync(fileUri, path.last(), text, "wt")
        } catch (_: FileNotFoundException) {
            invalidatePath(path)
            val refreshed = getOrCreateFile(path, mimeType)
            writeAndSync(refreshed, path.last(), text, "wt")
        }
        check((readText(path) as? StorageReadResult.Found)?.text == text) {
            "Write verification failed: ${path.joinToString("/")}"
        }
    }

    override fun appendLine(path: List<String>, line: String, mimeType: String) {
        var fileUri = getOrCreateFile(path, mimeType)
        val existing = try {
            readDocumentText(fileUri, path.last())
        } catch (_: FileNotFoundException) {
            invalidatePath(path)
            fileUri = getOrCreateFile(path, mimeType)
            readDocumentText(fileUri, path.last())
        }
        val payload = if (existing.isNotEmpty() && !existing.endsWith("\n")) "\n$line\n" else "$line\n"
        writeAndSync(fileUri, path.last(), payload, "wa")
        val written = (readText(path) as? StorageReadResult.Found)?.text
        check(endsWithCompleteLine(written, line)) {
            "Append verification failed: ${path.joinToString("/")}"
        }
    }

    override fun replaceTextVerified(path: List<String>, text: String, mimeType: String) {
        require(path.isNotEmpty()) { "Path must not be empty" }
        val parentPath = path.dropLast(1)
        val directoryUri = getOrCreateDirectory(parentPath)
        val targetName = path.last()
        invalidatePath(path)
        val target = findChild(context, directoryUri, targetName)?.uri
        val temporaryName = ".$targetName.${UUID.randomUUID()}.tmp"
        val temporary = createDocument(directoryUri, mimeType, temporaryName)
        writeAndSync(temporary, temporaryName, text, "wt")
        check(readDocumentText(temporary, temporaryName) == text) { "Temporary write verification failed: $targetName" }

        if (target == null) {
            renameDocument(temporary, temporaryName, targetName)
            val replaced = findChild(context, directoryUri, targetName)
                ?: throw IllegalStateException("Replacement disappeared: $targetName")
            check(readDocumentText(replaced.uri, targetName) == text) { "Replacement verification failed: $targetName" }
            documentCache[pathKey(path)] = replaced
        } else {
            val backupName = ".$targetName.${UUID.randomUUID()}.legacy"
            val backup = renameDocument(target, targetName, backupName)
            try {
                renameDocument(temporary, temporaryName, targetName)
                val replaced = findChild(context, directoryUri, targetName)
                    ?: throw IllegalStateException("Replacement disappeared: $targetName")
                check(readDocumentText(replaced.uri, targetName) == text) { "Replacement verification failed: $targetName" }
                check(deleteDocument(backup)) { "Could not remove migration backup $backupName" }
                documentCache[pathKey(path)] = replaced
            } catch (error: Exception) {
                runCatching { findChild(context, directoryUri, targetName)?.uri?.let(::deleteDocument) }
                runCatching { renameDocument(backup, backupName, targetName) }
                invalidatePath(path)
                throw error
            }
        }
    }

    override fun delete(path: List<String>) {
        require(path.isNotEmpty()) { "Path must not be empty" }
        val uri = findDocument(path, useCache = true)?.uri ?: return
        invalidatePath(path)
        if (!runCatching { deleteDocument(uri) }.getOrDefault(false)) {
            // Re-check live in case the cached document was already deleted externally.
            val live = findDocument(path, useCache = false)?.uri ?: return
            check(deleteDocument(live)) { "Could not delete ${path.joinToString("/")}" }
        }
    }

    private fun findDocument(path: List<String>, useCache: Boolean): CachedDocument? {
        require(path.isNotEmpty()) { "Path must not be empty" }
        if (useCache) {
            documentCache[pathKey(path)]?.let { return it }
        }
        var current = rootUri
        val prefix = mutableListOf<String>()
        for (segment in path.dropLast(1)) {
            val next = resolveChild(prefix, current, segment, useCache = useCache)
                ?.takeIf { it.isDirectory }
                ?: return null
            prefix.add(segment)
            current = next.uri
        }
        return resolveChild(prefix, current, path.last(), useCache = useCache)
    }

    private fun resolveChild(
        parentPath: List<String>,
        parentUri: Uri,
        displayName: String,
        useCache: Boolean
    ): CachedDocument? {
        val childPath = parentPath + displayName
        val key = pathKey(childPath)
        if (useCache) {
            documentCache[key]?.let { return it }
        }
        val queried = try {
            queryChildren(context, parentUri)
        } catch (_: FileNotFoundException) {
            if (parentPath.isNotEmpty()) invalidatePath(parentPath)
            return null
        }
        replaceDirectChildrenCache(parentPath, queried)
        return documentCache[key]
    }

    private fun getOrCreateFile(path: List<String>, mimeType: String): Uri {
        require(path.isNotEmpty()) { "Path must not be empty" }
        val parentPath = path.dropLast(1)
        val current = getOrCreateDirectory(parentPath)
        val existing = resolveChild(parentPath, current, path.last(), useCache = true)
            ?.takeIf { !it.isDirectory }
        if (existing != null) return existing.uri
        val created = createDocument(current, mimeType, path.last())
        documentCache[pathKey(path)] = CachedDocument(created, isDirectory = false)
        return created
    }

    private fun getOrCreateDirectory(path: List<String>): Uri {
        var current = rootUri
        val prefix = mutableListOf<String>()
        for (segment in path) {
            val childPath = prefix + segment
            val existing = resolveChild(prefix, current, segment, useCache = true)
                ?.takeIf { it.isDirectory }
            current = if (existing != null) {
                existing.uri
            } else {
                val created = createDocument(current, DocumentsContract.Document.MIME_TYPE_DIR, segment)
                documentCache[pathKey(childPath)] = CachedDocument(created, isDirectory = true)
                created
            }
            prefix.add(segment)
        }
        return current
    }

    private fun pathKey(path: List<String>): List<String> = path.map { it.lowercase(Locale.US) }

    private fun invalidatePath(path: List<String>) {
        val targetKey = pathKey(path)
        val iterator = documentCache.keys.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate.size >= targetKey.size && candidate.subList(0, targetKey.size) == targetKey) {
                iterator.remove()
            }
        }
    }

    private fun replaceDirectChildrenCache(parentPath: List<String>, children: List<QueriedChild>) {
        val parentKey = pathKey(parentPath)
        val freshKeys = HashSet<List<String>>(children.size)
        for (child in children) {
            val childKey = parentKey + child.entry.name.lowercase(Locale.US)
            freshKeys.add(childKey)
            documentCache[childKey] = child.document
        }
        val iterator = documentCache.keys.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate.size > parentKey.size &&
                candidate.subList(0, parentKey.size) == parentKey
            ) {
                val directChildKey = candidate.subList(0, parentKey.size + 1)
                if (directChildKey !in freshKeys) {
                    iterator.remove()
                }
            }
        }
    }

    private fun createDocument(parentUri: Uri, mimeType: String, displayName: String): Uri =
        DocumentsContract.createDocument(context.contentResolver, parentUri, mimeType, displayName)
            ?: throw IllegalStateException("Could not create ${if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) "folder" else "file"} $displayName")

    private fun deleteDocument(uri: Uri): Boolean =
        DocumentsContract.deleteDocument(context.contentResolver, uri)

    private fun writeAndSync(uri: Uri, displayName: String, text: String, mode: String) {
        val descriptor = context.contentResolver.openFileDescriptor(uri, mode)
            ?: throw IllegalStateException("Could not open $displayName for writing")
        descriptor.use { parcel ->
            FileOutputStream(parcel.fileDescriptor).use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.flush()
                runCatching { stream.fd.sync() }
            }
        }
    }

    private fun readDocumentText(uri: Uri, displayName: String): String {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open $displayName for reading")
        return stream.bufferedReader().use { it.readText() }
    }

    private fun renameDocument(uri: Uri, currentName: String, newName: String): Uri =
        DocumentsContract.renameDocument(context.contentResolver, uri, newName)
            ?: throw IllegalStateException("Could not rename $currentName to $newName")

    companion object {
        const val APP_FOLDER_NAME = "Alfred"

        fun fromParentUri(context: Context, parentUri: Uri): DocumentChatHistoryStorage {
            val parent = DocumentFile.fromTreeUri(context, parentUri)
                ?: throw IllegalArgumentException("Invalid chat history folder")

            val isAlreadyRoot = parent.name?.equals(APP_FOLDER_NAME, ignoreCase = true) == true ||
                hasExistingAppLayout(context, parent.uri)

            val rootUri = if (isAlreadyRoot) {
                parent.uri
            } else {
                val existing = findChild(context, parent.uri, APP_FOLDER_NAME)?.takeIf { it.isDirectory }?.uri
                existing
                    ?: DocumentsContract.createDocument(
                        context.contentResolver,
                        parent.uri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        APP_FOLDER_NAME
                    )
                    ?: throw IllegalStateException("Could not create $APP_FOLDER_NAME folder")
            }
            return DocumentChatHistoryStorage(context.applicationContext, rootUri)
        }

        private fun hasExistingAppLayout(context: Context, parentUri: Uri): Boolean = runCatching {
            queryChildren(context, parentUri).any { (entry, _) ->
                entry.name.equals("metadata.json", ignoreCase = true) ||
                    (entry.isDirectory && (entry.name == "workspaces" || entry.name.startsWith("workspace-")))
            }
        }.getOrDefault(false)

        private fun findChild(context: Context, parentUri: Uri, displayName: String): CachedDocument? {
            val parentDocId = DocumentsContract.getDocumentId(parentUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, parentDocId)
            val cursor = context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            ) ?: throw IllegalStateException("Could not query children of $parentDocId")
            cursor.use {
                val idIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (it.moveToNext()) {
                    val name = it.getString(nameIndex)
                    if (displayName.equals(name, ignoreCase = true)) {
                        val docId = it.getString(idIndex)
                        val isDir = DocumentsContract.Document.MIME_TYPE_DIR == it.getString(mimeIndex)
                        return CachedDocument(
                            uri = DocumentsContract.buildDocumentUriUsingTree(parentUri, docId),
                            isDirectory = isDir
                        )
                    }
                }
            }
            return null
        }

        private fun queryChildren(context: Context, parentUri: Uri): List<QueriedChild> {
            val parentDocId = DocumentsContract.getDocumentId(parentUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, parentDocId)
            val cursor = context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ),
                null, null, null
            ) ?: throw IllegalStateException("Could not query children of $parentDocId")
            return cursor.use {
                val idIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                buildList {
                    while (it.moveToNext()) {
                        val docId = it.getString(idIndex)
                        val name = it.getString(nameIndex)
                        val isDir = it.getString(mimeIndex) == DocumentsContract.Document.MIME_TYPE_DIR
                        val size = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) it.getLong(sizeIndex) else 0L
                        val uri = DocumentsContract.buildDocumentUriUsingTree(parentUri, docId)
                        add(
                            QueriedChild(
                                entry = StorageEntry(name = name, isDirectory = isDir, size = size),
                                document = CachedDocument(uri = uri, isDirectory = isDir)
                            )
                        )
                    }
                }
            }
        }
    }
}

private fun endsWithCompleteLine(text: String?, line: String): Boolean {
    if (text == null) return false
    val expected = "$line\n"
    return text == expected || text.endsWith("\n$expected")
}

private fun requireValidNewName(newName: String) {
    require(newName.isNotBlank()) { "New name must not be blank" }
    require('/' !in newName && '\\' !in newName) { "New name must be a single path segment" }
    require(newName != "." && newName != "..") { "New name must be a single path segment" }
}

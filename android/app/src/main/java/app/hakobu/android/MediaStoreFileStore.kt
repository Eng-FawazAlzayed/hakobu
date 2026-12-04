package app.hakobu.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import app.hakobu.core.FileStore
import app.hakobu.core.Names
import app.hakobu.core.StoredFile
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel

/**
 * Writes downloads into the public Download/Hakobu folder through MediaStore (no storage permission needed,
 * files show up in the Files app; unfinished files stay "pending"), or into a folder the user picked with the
 * system folder picker (a document tree; the app keeps a persistable permission for it).
 */
class MediaStoreFileStore(context: Context, private val root: String = "Hakobu") : FileStore {
    private val resolver = context.contentResolver
    private val collection: Uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun mimeType(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    private fun relativePath(folder: String) =
        listOf(Environment.DIRECTORY_DOWNLOADS, root, folder).filter { it.isNotEmpty() }.joinToString("/") + "/"

    private fun isDocument(ref: String) = Uri.parse(ref).authority != MediaStore.AUTHORITY

    override fun create(folder: String, name: String, location: String?): StoredFile {
        if (!location.isNullOrEmpty()) return Tree(Uri.parse(location)).create(folder, name)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(folder))
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType(name))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Couldn't create $name in Downloads")
        // MediaStore renames clashes to "name (1).ext"; report the name it actually used.
        return StoredFile(uri.toString(), displayName(uri) ?: name)
    }

    private fun displayName(uri: Uri): String? =
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun open(ref: String): FileChannel {
        val pfd = resolver.openFileDescriptor(Uri.parse(ref), "rw") ?: throw IOException("Couldn't open the download file")
        // Closing the channel closes the stream, which closes the descriptor.
        return ParcelFileDescriptor.AutoCloseOutputStream(pfd).channel
    }

    override fun exists(ref: String): Boolean = try {
        resolver.query(Uri.parse(ref), null, null, null, null)?.use { it.count > 0 } ?: false
    } catch (e: Exception) {
        false
    }

    override fun finish(ref: String): String {
        val uri = Uri.parse(ref)
        if (isDocument(ref)) {
            val name = documentName(uri) ?: return ref
            if (!name.endsWith(".part")) return ref
            return (DocumentsContract.renameDocument(resolver, uri, name.removeSuffix(".part")) ?: uri).toString()
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return ref
    }

    override fun delete(ref: String) {
        runCatching {
            if (isDocument(ref)) DocumentsContract.deleteDocument(resolver, Uri.parse(ref)) else resolver.delete(Uri.parse(ref), null, null)
        }
    }

    override fun move(ref: String, folder: String, name: String, location: String?): StoredFile {
        if (isDocument(ref)) return Tree(Uri.parse(location ?: throw IOException("The save folder is missing"))).move(Uri.parse(ref), folder, name)
        val uri = Uri.parse(ref)
        val path = relativePath(folder)
        val current = resolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) to c.getString(1) else null
        }
        if (current != null && current.first.trimEnd('/') == path.trimEnd('/') && current.second == name) return StoredFile(ref, name)
        val unique = Names.uniqueName(name) { candidate -> mediaStoreHas(path, candidate) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
        }
        if (resolver.update(uri, values, null, null) < 1) throw IOException("Couldn't rename $name")
        return StoredFile(ref, displayName(uri) ?: unique)
    }

    private fun mediaStoreHas(path: String, name: String): Boolean =
        resolver.query(
            collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?) AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(path, path.trimEnd('/'), name), null,
        )?.use { it.count > 0 } ?: false

    override fun removeEmptyFolders(folder: String, location: String?) {
        if (folder.isEmpty()) return
        if (!location.isNullOrEmpty()) return Tree(Uri.parse(location)).removeEmpty(folder)
        // Scoped storage may refuse this; an empty folder left behind is harmless.
        @Suppress("DEPRECATION")
        val dir = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), root), folder)
        fun prune(f: File): Boolean = f.isDirectory && f.listFiles().orEmpty().map { prune(it) }.all { it } && f.delete()
        runCatching { prune(dir) }
    }

    private fun documentName(uri: Uri): String? =
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    /** A folder the user picked with the system picker. Paths below it are created as needed. */
    private inner class Tree(private val tree: Uri) {
        private val rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

        private fun children(dir: Uri): List<Triple<String, String, String>> {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(dir))
            val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
            return resolver.query(kids, cols, null, null, null)?.use { c ->
                buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2) ?: "")) }
            }.orEmpty()
        }

        private fun child(dir: Uri, name: String): Uri? =
            children(dir).firstOrNull { it.second == name }?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.first) }

        fun dir(folder: String, create: Boolean = true): Uri? {
            var d = rootDoc
            for (seg in folder.split('/').filter { it.isNotEmpty() }) {
                d = child(d, seg) ?: if (create) {
                    DocumentsContract.createDocument(resolver, d, DocumentsContract.Document.MIME_TYPE_DIR, seg)
                        ?: throw IOException("Couldn't create the folder $seg")
                } else return null
            }
            return d
        }

        private fun unique(dir: Uri, name: String, alsoPart: Boolean): String {
            val taken = children(dir).map { it.second }.toSet()
            return Names.uniqueName(name) { it in taken || (alsoPart && "$it.part" in taken) }
        }

        fun create(folder: String, name: String): StoredFile {
            val d = dir(folder)!!
            val n = unique(d, name, alsoPart = true)
            // Written as "name.part" (no type, so the provider keeps the name) and renamed by finish().
            val uri = DocumentsContract.createDocument(resolver, d, "application/octet-stream", "$n.part")
                ?: throw IOException("Couldn't create $name in the chosen folder")
            return StoredFile(uri.toString(), n)
        }

        fun move(src: Uri, folder: String, name: String): StoredFile {
            val target = dir(folder)!!
            val docId = DocumentsContract.getDocumentId(src)
            val parentId = docId.substringBeforeLast('/', "").takeIf { docId.contains('/') }
            val parent = parentId?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) }
            if (parentId != null && DocumentsContract.getDocumentId(target) == parentId) {
                if (documentName(src) == name) return StoredFile(src.toString(), name)
                val n = unique(target, name, alsoPart = false)
                val renamed = DocumentsContract.renameDocument(resolver, src, n) ?: src
                return StoredFile(renamed.toString(), documentName(renamed) ?: n)
            }
            val n = unique(target, name, alsoPart = false)
            // Rename where it is, then move it over; if the provider can't move, copy and delete.
            val moved = runCatching {
                val temp = "${n}.hakobu-move"
                val renamed = DocumentsContract.renameDocument(resolver, src, temp) ?: src
                val m = DocumentsContract.moveDocument(resolver, renamed, parent!!, target) ?: error("move refused")
                DocumentsContract.renameDocument(resolver, m, n) ?: m
            }.getOrNull()
            if (moved != null) return StoredFile(moved.toString(), documentName(moved) ?: n)
            val copy = DocumentsContract.createDocument(resolver, target, "application/octet-stream", n) ?: throw IOException("Couldn't create $n")
            val current = runCatching { child(parent!!, "${n}.hakobu-move") }.getOrNull() ?: src
            resolver.openInputStream(current)!!.use { input -> resolver.openOutputStream(copy)!!.use { out -> input.copyTo(out, 1 shl 20) } }
            DocumentsContract.deleteDocument(resolver, current)
            return StoredFile(copy.toString(), documentName(copy) ?: n)
        }

        fun removeEmpty(folder: String) {
            val d = dir(folder, create = false) ?: return
            fun prune(uri: Uri): Boolean {
                val kids = children(uri)
                val allGone = kids.map { (id, _, mime) ->
                    mime == DocumentsContract.Document.MIME_TYPE_DIR && prune(DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }.all { it }
                return allGone && runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
            }
            runCatching { prune(d) }
        }
    }

    companion object {
        /** "Download/Hakobu" or a readable form of a picked folder ("Movies/Plex", "SD card/Films"). */
        fun label(location: String?): String {
            if (location.isNullOrEmpty()) return "Download/Hakobu"
            val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(location)) }.getOrNull() ?: return "Chosen folder"
            val volume = id.substringBefore(':')
            val path = id.substringAfter(':', "")
            val head = if (volume == "primary") "Internal storage" else "SD card"
            return if (path.isEmpty()) head else if (volume == "primary") path else "$head/$path"
        }
    }
}

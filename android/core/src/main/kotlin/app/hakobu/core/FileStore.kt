package app.hakobu.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/** A file the engine is writing. [ref] is opaque to the engine (a path on the JVM, a content URI on Android). */
data class StoredFile(val ref: String, val name: String)

/**
 * Where downloads are written. The engine only needs positional writes, so the Android app can write
 * straight into MediaStore's Downloads collection instead of a private folder.
 */
interface FileStore {
    /**
     * Reserve a new partial file named [name] (or a free variant) in [folder], relative to the download root,
     * or relative to [location] (a folder the user picked; null = the default Download/Hakobu).
     */
    fun create(folder: String, name: String, location: String? = null): StoredFile

    /** Channel for positional writes into the partial file; the caller closes it. */
    fun open(ref: String): FileChannel

    fun exists(ref: String): Boolean

    /** Turn the partial file into the finished one. Returns a ref that opens the finished file. */
    fun finish(ref: String): String

    fun delete(ref: String)

    /** Move a finished file to [folder]/[name] (a free variant if taken). Returns its new ref and name. */
    fun move(ref: String, folder: String, name: String, location: String? = null): StoredFile

    /** Remove [folder] and the folders inside it if they are empty. */
    fun removeEmptyFolders(folder: String, location: String? = null) {}
}

/** Plain directory store: writes "name.part" and renames it when done. Used by tests and desktop JVMs. */
class LocalFileStore(private val root: File) : FileStore {
    private fun dir(folder: String): File {
        val d = if (folder.isEmpty()) root else File(root, folder)
        val canonicalRoot = root.canonicalFile
        require(d.canonicalFile == canonicalRoot || d.canonicalFile.startsWith(canonicalRoot)) { "Refusing path outside download folder: $folder" }
        return d
    }

    @Synchronized
    override fun create(folder: String, name: String, location: String?): StoredFile {
        val d = dir(folder).apply { mkdirs() }
        val unique = Names.uniqueName(name) { File(d, it).exists() || File(d, "$it.part").exists() }
        val part = File(d, "$unique.part")
        part.createNewFile()
        return StoredFile(part.path, unique)
    }

    override fun open(ref: String): FileChannel = RandomAccessFile(ref, "rw").channel

    override fun exists(ref: String) = File(ref).exists()

    override fun finish(ref: String): String {
        val part = File(ref)
        val done = File(ref.removeSuffix(".part"))
        if (part.path != done.path && !part.renameTo(done)) error("Couldn't rename ${part.name}")
        return done.path
    }

    override fun delete(ref: String) {
        File(ref).delete()
    }

    @Synchronized
    override fun move(ref: String, folder: String, name: String, location: String?): StoredFile {
        val src = File(ref)
        val d = dir(folder).apply { mkdirs() }
        if (src.parentFile?.canonicalFile == d.canonicalFile && src.name == name) return StoredFile(src.path, name)
        val unique = Names.uniqueName(name) { File(d, it).exists() }
        val dst = File(d, unique)
        if (!src.renameTo(dst)) error("Couldn't move ${src.name}")
        return StoredFile(dst.path, unique)
    }

    override fun removeEmptyFolders(folder: String, location: String?) {
        if (folder.isEmpty()) return
        val d = dir(folder)
        fun prune(f: File): Boolean {
            if (!f.isDirectory) return false
            val kids = f.listFiles().orEmpty()
            val allGone = kids.map { prune(it) }.all { it }
            return allGone && f.delete()
        }
        prune(d)
    }
}

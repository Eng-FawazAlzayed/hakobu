package app.hakobu.core

/** Where a P2P torrent is: [done]/[total] wanted bytes, download speed, connected peers and seeds. */
data class TorrentProgress(
    val name: String?,
    val done: Long,
    val total: Long?,
    val speed: Long,
    val peers: Int,
    val seeds: Int,
    /** "metadata", "checking", "downloading", "saving" */
    val state: String,
)

/**
 * Plain BitTorrent on the device (no debrid). The Android app provides it with libtorrent (libtorrent4j), following
 * LibreTorrent's session setup. Files end up in the store under "<torrent name>/...".
 */
interface TorrentEngine {
    /** Download [item] (a magnet in its source, or [torrent] bytes) and move the files into the store. Cancel to pause. */
    suspend fun download(item: DownloadItem, torrent: ByteArray?, onProgress: (TorrentProgress) -> Unit): List<MediaFile>

    /** Throw away the partial data of an unfinished torrent. */
    fun discard(id: String)

    /** The name and file list of a torrent, so the user can pick files before it starts. Magnets need their metadata first. */
    suspend fun metadata(magnet: String?, torrent: ByteArray?): TorrentMeta =
        throw UnsupportedOperationException("This torrent client can't list files")
}

/** One file inside a torrent: its index, path inside the torrent, and size. */
data class TorrentFileEntry(val index: Int, val path: String, val size: Long) {
    /** The same key debrid uses to match files ("name|size"). */
    val key: String get() = app.hakobu.core.debrid.fileKey(path, size)
    val name: String get() = path.split('/', '\\').last()
}

/** A torrent's file list, plus its .torrent bytes so the download can start without fetching the metadata again. */
class TorrentMeta(val name: String, val files: List<TorrentFileEntry>, val torrent: ByteArray?)

object TorrentPick {
    /** Which files to download: everything when [wanted] is null, else the files whose key is in it. */
    fun mask(paths: List<String>, sizes: List<Long>, wanted: Collection<String>?): List<Boolean> =
        paths.indices.map { i -> wanted == null || app.hakobu.core.debrid.fileKey(paths[i], sizes.getOrNull(i)) in wanted }
}

/** One finished torrent file: its path inside the download dir, and where it goes in the store. */
data class TorrentTarget(val path: String, val folder: String, val name: String)

/**
 * A finished torrent's name and file paths, copied into plain Kotlin strings. libtorrent's file list belongs to the
 * session, so it must be copied before the torrent is removed; reading it afterwards crashed with std::bad_alloc.
 */
data class TorrentLayout(val name: String, val paths: List<String>) {
    /** Store folders: "<base>/<torrent name>/<sub folders>"; a single-file torrent's folder drops the extension. */
    fun targets(base: String): List<TorrentTarget> {
        val single = paths.size == 1
        val top = Names.sanitize(if (single) name.substringBeforeLast('.', name).takeIf { it.isNotBlank() } ?: name else name)
        return paths.map { rel ->
            val parts = rel.split('/', '\\').filter { it.isNotEmpty() }
            val inner = if (!single && parts.size > 1 && parts[0] == name) parts.drop(1) else parts
            val folder = (listOf(base, top) + inner.dropLast(1).map { Names.sanitize(it) }).filter { it.isNotEmpty() }.joinToString("/")
            TorrentTarget(rel, folder, Names.sanitize(inner.last()))
        }
    }

    companion object {
        fun of(name: String, count: Int, path: (Int) -> String) = TorrentLayout(String(name.toCharArray()), List(count) { String(path(it).toCharArray()) })
    }
}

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
}

/** One finished torrent file: its path inside the download dir, and where it goes in the store. */
data class TorrentTarget(val path: String, val folder: String, val name: String)

/**
 * A finished torrent's name and file paths, copied into plain Kotlin strings. libtorrent's file list belongs to the
 * session, so it must be copied before the torrent is removed; reading it afterwards crashed with std::bad_alloc.
 */
data class TorrentLayout(val name: String, val paths: List<String>, val sizes: List<Long> = emptyList()) {
    /** Which files to save: true for each file whose fileKey() is in [wanted] (null = all). */
    fun keep(wanted: Set<String>?): List<Boolean> =
        paths.indices.map { i -> wanted == null || app.hakobu.core.debrid.fileKey(paths[i], sizes.getOrNull(i)) in wanted }

    /** Store folders for the files to keep. */
    fun targets(base: String, wanted: Set<String>?): List<TorrentTarget> {
        val keep = keep(wanted)
        return targets(base).filterIndexed { i, _ -> keep[i] }
    }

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
        fun of(name: String, count: Int, size: (Int) -> Long = { -1 }, path: (Int) -> String) =
            TorrentLayout(String(name.toCharArray()), List(count) { String(path(it).toCharArray()) }, List(count) { size(it) })
    }
}

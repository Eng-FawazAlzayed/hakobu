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

package app.hakobu.android

import android.content.Context
import app.hakobu.core.DownloadItem
import app.hakobu.core.FileStore
import app.hakobu.core.MediaFile
import app.hakobu.core.TorrentLayout
import app.hakobu.core.Names
import app.hakobu.core.TorrentEngine
import app.hakobu.core.TorrentProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.io.FileInputStream

/**
 * Plain BitTorrent on the device with libtorrent (libtorrent4j). The session setup (DHT bootstrap nodes, announce
 * settings, posix disk I/O on Android) follows LibreTorrent's TorrentSessionImpl
 * (https://github.com/proninyaroslav/libretorrent, GPL-3.0, by Yaroslav Pronin and contributors).
 *
 * Torrents download into the app's own storage first (libtorrent needs real file paths), then each file is moved
 * into Download/Hakobu/<torrent name>/ so it shows up in the Files app. Hakobu stops the torrent when it's done.
 */
class LibtorrentEngine(private val context: Context, private val store: FileStore) : TorrentEngine {
    private val root: File get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "torrents")

    private val session: SessionManager by lazy {
        val sp = SettingsPack()
        sp.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), DHT_NODES)
        sp.setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
        sp.setInteger(settings_pack.int_types.alert_queue_size.swigValue(), 5000)
        sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
        sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
        sp.setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
        sp.setString(settings_pack.string_types.user_agent.swigValue(), "Hakobu/${BuildConfig.VERSION_NAME} libtorrent")
        sp.setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true)
        sp.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
        sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
        sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
        sp.setInteger(settings_pack.int_types.active_downloads.swigValue(), 4)
        sp.setInteger(settings_pack.int_types.active_limit.swigValue(), 8)
        val params = SessionParams(sp)
        // Memory-mapped disk I/O misbehaves on some Android storage drivers; LibreTorrent offers posix I/O for that.
        params.setPosixDiskIO()
        SessionManager(false).apply { start(params) }
    }

    private fun dirFor(id: String) = File(root, id)

    /**
     * Gets a magnet's .torrent data from peers (DHT), so the user can pick files before it starts.
     * Null when nobody answered within [timeoutSec].
     */
    suspend fun fetchMetadata(magnet: String, timeoutSec: Int = 60): ByteArray? = withContext(Dispatchers.IO) {
        val tmp = File(root, "metadata").apply { mkdirs() }
        try {
            session.fetchMagnet(magnet, timeoutSec, tmp)
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Skip the files the user didn't pick (null = download everything). */
    private fun priorities(info: TorrentInfo, wanted: Set<String>?): Array<Priority>? {
        wanted ?: return null
        val fs = info.files()
        val layout = TorrentLayout.of(info.name(), fs.numFiles(), { i -> fs.fileSize(i) }) { i -> fs.filePath(i) }
        return layout.keep(wanted).map { if (it) Priority.DEFAULT else Priority.IGNORE }.toTypedArray()
    }

    override suspend fun download(item: DownloadItem, torrent: ByteArray?, onProgress: (TorrentProgress) -> Unit): List<MediaFile> {
        val dir = dirFor(item.id).apply { mkdirs() }
        val sm = withContext(Dispatchers.IO) { session }
        val handle: TorrentHandle = withContext(Dispatchers.IO) {
            if (torrent != null) {
                val ti = TorrentInfo(torrent)
                sm.download(ti, dir, null, priorities(ti, item.wantedFiles), null, torrent_flags_t())
                sm.find(ti.infoHash()) ?: error("libtorrent didn't take the torrent")
            } else {
                val params = AddTorrentParams.parseMagnetUri(item.source)
                sm.download(item.source, dir, torrent_flags_t())
                var h: TorrentHandle? = null
                repeat(50) { if (h == null) { h = sm.find(params.infoHashes.best); if (h == null) Thread.sleep(100) } }
                h ?: error("libtorrent didn't take the magnet")
            }
        }
        try {
            handle.resume()
            var prioritized = torrent != null || item.wantedFiles == null
            while (true) {
                val st = withContext(Dispatchers.IO) { handle.status() }
                val state = when (st.state()) {
                    TorrentStatus.State.DOWNLOADING_METADATA -> "metadata"
                    TorrentStatus.State.CHECKING_FILES, TorrentStatus.State.CHECKING_RESUME_DATA -> "checking"
                    else -> "downloading"
                }
                val info = handle.torrentFile()
                if (!prioritized && info != null) {
                    // A magnet's file list arrives with its metadata; skip the unpicked files from then on.
                    withContext(Dispatchers.IO) { priorities(info, item.wantedFiles)?.let { handle.prioritizeFiles(it) } }
                    prioritized = true
                }
                onProgress(
                    TorrentProgress(
                        name = info?.name() ?: st.name().takeIf { it.isNotBlank() },
                        done = st.totalWantedDone(),
                        total = if (info != null) st.totalWanted() else null,
                        speed = st.downloadPayloadRate().toLong(),
                        peers = st.numPeers(),
                        seeds = st.numSeeds(),
                        state = state,
                    )
                )
                if (info != null && (st.isFinished || st.state() == TorrentStatus.State.SEEDING || st.state() == TorrentStatus.State.FINISHED)) break
                delay(1000)
            }
            val info = handle.torrentFile()!!
            val total = info.totalSize()
            // Copy the name and file list first: they belong to the session and are freed once the torrent is removed.
            val layout = withContext(Dispatchers.IO) { info.files().let { fs -> TorrentLayout.of(info.name(), fs.numFiles(), { i -> fs.fileSize(i) }) { i -> fs.filePath(i) } } }
            onProgress(TorrentProgress(layout.name, total, total, 0, 0, 0, "saving"))
            // Done: stop sharing and move the files to <save folder>/<torrent name>/.
            withContext(Dispatchers.IO) { sm.remove(handle) }
            return withContext(Dispatchers.IO) { moveToStore(item, layout, dir) }
        } catch (e: CancellationException) {
            // Pause: drop the torrent from the session but keep its data; resuming re-checks what's there.
            withContext(NonCancellable + Dispatchers.IO) { runCatching { if (handle.isValid) sm.remove(handle) } }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { if (handle.isValid) sm.remove(handle) } }
            throw e
        }
    }

    private fun moveToStore(item: DownloadItem, layout: TorrentLayout, dir: File): List<MediaFile> {
        val out = mutableListOf<MediaFile>()
        // Unpicked files can still leave partial pieces on disk; only the picked ones are saved.
        for (t in layout.targets(item.folder, item.wantedFiles)) {
            val src = File(dir, t.path)
            if (!src.exists()) continue // padding files
            val stored = store.create(t.folder, t.name, item.location)
            store.open(stored.ref).use { ch -> FileInputStream(src).channel.use { inp -> var pos = 0L; val n = inp.size(); while (pos < n) pos += ch.transferFrom(inp, pos, n - pos) } }
            val ref = store.finish(stored.ref)
            out.add(MediaFile(ref, stored.name, src.length(), t.folder))
            src.delete()
        }
        dir.deleteRecursively()
        return out
    }

    override fun discard(id: String) {
        runCatching { dirFor(id).deleteRecursively() }
    }

    fun stop() {
        runCatching { session.stop() }
    }

    companion object {
        // Same bootstrap nodes as LibreTorrent.
        private const val DHT_NODES = "dht.libtorrent.org:25401,router.bittorrent.com:6881,dht.transmissionbt.com:6881,outer.silotis.us:6881"
    }
}

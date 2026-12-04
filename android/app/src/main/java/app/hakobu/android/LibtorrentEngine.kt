package app.hakobu.android

import android.content.Context
import app.hakobu.core.DownloadItem
import app.hakobu.core.FileStore
import app.hakobu.core.MediaFile
import app.hakobu.core.TorrentLayout
import app.hakobu.core.Names
import app.hakobu.core.TorrentEngine
import app.hakobu.core.TorrentFileEntry
import app.hakobu.core.TorrentMeta
import app.hakobu.core.TorrentPick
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

    override suspend fun download(item: DownloadItem, torrent: ByteArray?, onProgress: (TorrentProgress) -> Unit): List<MediaFile> {
        val dir = dirFor(item.id).apply { mkdirs() }
        val sm = withContext(Dispatchers.IO) { session }
        val handle: TorrentHandle = withContext(Dispatchers.IO) {
            if (torrent != null) {
                val ti = TorrentInfo(torrent)
                val fs = ti.files()
                val prios = priorities(fs.numFiles(), { i -> fs.filePath(i) }, { i -> fs.fileSize(i) }, item.wantedFiles)
                sm.download(ti, dir, null, prios, null, torrent_flags_t())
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
            // A magnet only knows its files once the metadata arrives: skip the unpicked ones then.
            var picked = torrent != null || item.wantedFiles == null
            while (true) {
                val st = withContext(Dispatchers.IO) { handle.status() }
                val state = when (st.state()) {
                    TorrentStatus.State.DOWNLOADING_METADATA -> "metadata"
                    TorrentStatus.State.CHECKING_FILES, TorrentStatus.State.CHECKING_RESUME_DATA -> "checking"
                    else -> "downloading"
                }
                val info = handle.torrentFile()
                if (!picked && info != null) {
                    val fs = info.files()
                    priorities(fs.numFiles(), { i -> fs.filePath(i) }, { i -> fs.fileSize(i) }, item.wantedFiles)?.let { withContext(Dispatchers.IO) { handle.prioritizeFiles(it) } }
                    picked = true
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
            val (layout, keep) = withContext(Dispatchers.IO) {
                info.files().let { fs ->
                    val l = TorrentLayout.of(info.name(), fs.numFiles()) { i -> fs.filePath(i) }
                    l to TorrentPick.mask(l.paths, List(fs.numFiles()) { i -> fs.fileSize(i) }, item.wantedFiles)
                }
            }
            val wantedTotal = st0(handle)?.totalWanted() ?: total
            onProgress(TorrentProgress(layout.name, wantedTotal, wantedTotal, 0, 0, 0, "saving"))
            // Done: stop sharing and move the picked files to <save folder>/<torrent name>/.
            withContext(Dispatchers.IO) { sm.remove(handle) }
            return withContext(Dispatchers.IO) { moveToStore(item, layout, keep, dir) }
        } catch (e: CancellationException) {
            // Pause: drop the torrent from the session but keep its data; resuming re-checks what's there.
            withContext(NonCancellable + Dispatchers.IO) { runCatching { if (handle.isValid) sm.remove(handle) } }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { if (handle.isValid) sm.remove(handle) } }
            throw e
        }
    }

    private fun st0(handle: TorrentHandle): TorrentStatus? = runCatching { handle.status() }.getOrNull()

    /** File priorities for the picked files (IGNORE for the rest); null = download everything. */
    private fun priorities(count: Int, path: (Int) -> String, size: (Int) -> Long, wanted: List<String>?): Array<Priority>? {
        wanted ?: return null
        val mask = TorrentPick.mask(List(count, path), List(count, size), wanted)
        return Array(count) { i -> if (mask[i]) Priority.DEFAULT else Priority.IGNORE }
    }

    override suspend fun metadata(magnet: String?, torrent: ByteArray?): TorrentMeta = withContext(Dispatchers.IO) {
        val bytes = torrent ?: run {
            val tmp = File(root, "meta").apply { mkdirs() }
            session.fetchMagnet(magnet ?: error("Nothing to read"), 60, tmp)
                ?: error("Couldn't get the file list: no peers answered within a minute. Try again, or download everything.")
        }
        val ti = TorrentInfo(bytes)
        val fs = ti.files()
        val files = (0 until fs.numFiles()).filter { i -> !fs.padFileAt(i) }.map { i -> TorrentFileEntry(i, String(fs.filePath(i).toCharArray()), fs.fileSize(i)) }
        TorrentMeta(String(ti.name().toCharArray()), files, bytes)
    }

    private fun moveToStore(item: DownloadItem, layout: TorrentLayout, keep: List<Boolean>, dir: File): List<MediaFile> {
        val out = mutableListOf<MediaFile>()
        for ((i, t) in layout.targets(item.folder).withIndex()) {
            if (!keep[i]) continue // not picked: libtorrent may have written its edge pieces, but it isn't wanted
            val src = File(dir, t.path)
            if (!src.exists()) continue // padding files or files that were skipped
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

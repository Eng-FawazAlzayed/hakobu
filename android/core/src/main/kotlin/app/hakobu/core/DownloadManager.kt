package app.hakobu.core

import app.hakobu.core.debrid.DebridProvider
import app.hakobu.core.debrid.RealDebrid
import app.hakobu.core.debrid.TorBox
import app.hakobu.core.debrid.TorrentJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID

/** What the LinkGrabber hands the manager. */
data class AddRequest(
    val link: ParsedLink,
    val via: Route = Route.AUTO,
    val folder: String = "",
    val packageName: String? = null,
    val suggestedName: String? = null,
    val torrentBytes: ByteArray? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Only for torrents sent to debrid: fileKey()s to keep. */
    val wantedFiles: Set<String>? = null,
    /** Media links: "mp4"/"mp3" and quality; null = the defaults from Settings. */
    val mediaFormat: String? = null,
    val mediaQuality: String? = null,
    val thumbnail: String? = null,
    val uploader: String? = null,
    /** Download only this section (seconds); both null = everything. */
    val clipStart: Double? = null,
    val clipEnd: Double? = null,
    /** A folder the user picked (document tree URI); null = Download/Hakobu. */
    val location: String? = null,
)

/** What "Make scrapable" works on: the folder the download sits in, its name, and its finished files. */
data class ScrapeSource(val base: String, val packageName: String, val files: List<SavedFile>)

@Serializable
private data class SavedState(val items: List<DownloadItem>)

/**
 * Queue + scheduler that ties the HTTP engine and the debrid services together. Port of the core of
 * src/engine/manager.js. All state lives on one single-threaded dispatcher; transfers run on IO.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadManager(
    private val client: OkHttpClient,
    private val store: FileStore,
    private val stateFile: File?,
    val hosters: HosterRegistry,
    initialSettings: Settings = Settings(),
    private val providerFactory: (Route, Settings) -> DebridProvider = { r, s ->
        if (r == Route.TORBOX) TorBox(s.torboxKey, client) else RealDebrid(s.realdebridToken, client)
    },
    private val onFinished: (DownloadItem) -> Unit = {},
    private val mediaEngine: MediaEngine? = null,
    private val torrentEngine: TorrentEngine? = null,
    private val tickMs: Long = 500,
) {
    private val state = Dispatchers.IO.limitedParallelism(1)
    // A bug or a full disk in one job must not take the whole app down: log it and keep going.
    private val scope = CoroutineScope(SupervisorJob() + state + CoroutineExceptionHandler { _, e ->
        System.err.println("Hakobu: background task failed: $e")
    })
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val limiter = RateLimiter(initialSettings.speedLimitKB * 1024L)
    private val engine = HttpEngine(client, limiter)
    private val items = LinkedHashMap<String, DownloadItem>()
    private val jobs = HashMap<String, Job>()
    private val wanted = HashMap<String, Set<String>>()
    private var dirty = false
    private var lastSave = 0L

    var settings: Settings = initialSettings
        private set

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())

    /** Snapshot of every item, newest first, refreshed every tick. */
    val itemsFlow: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    val checker by lazy { LinkChecker(engine, RealDebrid("", client), hosters) }

    suspend fun start() = withContext(state) {
        stateFile?.let { f -> loadState(f)?.items?.forEach { items[it.id] = it } }
        for (it in items.values) {
            if (it.status == Status.ACTIVE || it.status == Status.RESOLVING) it.status = Status.QUEUED
            it.speed = 0
        }
        items.values.filter { it.isPackage }.forEach { rollUp(it, notify = false) }
        publish()
        schedule()
        scope.launch { ticker() }
        scope.launch(Dispatchers.IO) { runCatching { hosters.refresh() } }
    }

    fun close() {
        scope.cancel()
        runCatching { save() }
    }

    suspend fun updateSettings(transform: (Settings) -> Settings) = withContext(state) {
        settings = transform(settings)
        limiter.setRate(settings.speedLimitKB * 1024L)
        schedule()
    }

    // ---------- routing ----------

    /** How a link is downloaded when the user didn't pick explicitly. Null = not possible yet on Android. */
    fun defaultRoute(link: ParsedLink): Route? {
        val s = settings
        return when (link.kind) {
            LinkKind.MEDIA -> if (mediaEngine != null) Route.YTDLP else null
            LinkKind.TORRENT -> when {
                s.torrentRoute == Route.P2P && torrentEngine != null -> Route.P2P
                s.torrentRoute == Route.TORBOX || s.torrentRoute == Route.REALDEBRID -> s.torrentRoute
                else -> s.configuredDebrid() ?: if (torrentEngine != null) Route.P2P else null
            }
            LinkKind.HTTP -> {
                if (s.httpRoute != Route.AUTO) return s.httpRoute
                val configured = hosters.providersFor(link.source).filter {
                    (it.provider == Route.TORBOX && s.hasTorBox) || (it.provider == Route.REALDEBRID && s.hasRealDebrid)
                }
                if (configured.isNotEmpty()) {
                    return (configured.find { it.provider == s.preferredDebrid && it.up } ?: configured.find { it.up } ?: configured[0]).provider
                }
                if ((link.hoster || LinkParser.isHoster(link.source)) && hosters.data.updated == 0L) s.configuredDebrid() ?: Route.DIRECT else Route.DIRECT
            }
        }
    }

    /** Why a link can't be downloaded with the current setup, or null when it can. */
    fun blocker(link: ParsedLink, via: Route): String? = when {
        link.kind == LinkKind.MEDIA && mediaEngine == null -> "YouTube and media sites aren't supported in this build."
        link.kind == LinkKind.MEDIA -> null
        via == Route.TORBOX && !settings.hasTorBox -> "Add your TorBox API key in Settings."
        via == Route.REALDEBRID && !settings.hasRealDebrid -> "Add your Real-Debrid token in Settings."
        link.kind == LinkKind.TORRENT && via == Route.P2P && torrentEngine != null -> null
        link.kind == LinkKind.TORRENT && !via.isDebrid -> "Torrents need TorBox, Real-Debrid or the built-in torrent client."
        else -> null
    }

    // ---------- adding / controls ----------

    suspend fun add(requests: List<AddRequest>): List<DownloadItem> = withContext(state) {
        val added = mutableListOf<DownloadItem>()
        for (r in requests) {
            val via = if (r.via == Route.AUTO || r.link.kind == LinkKind.MEDIA) defaultRoute(r.link) else r.via
            val fmt = if (r.link.kind == LinkKind.MEDIA) r.mediaFormat ?: settings.ytFormat else null
            val quality = if (fmt == null) null else r.mediaQuality ?: if (fmt == "mp3") settings.ytAudioQuality else settings.ytVideoQuality
            val clip = if (fmt != null) MediaFormats.clipLabel(r.clipStart, r.clipEnd) else null
            val item = DownloadItem(
                id = UUID.randomUUID().toString(),
                kind = r.link.kind,
                via = via ?: Route.DIRECT,
                source = r.link.source,
                name = if (clip != null) "${r.link.name} ($clip)" else r.link.name,
                folder = r.folder,
                location = r.location,
                packageName = r.packageName,
                suggestedName = r.suggestedName,
                headers = r.headers,
                torrentB64 = r.torrentBytes?.let { Base64.getEncoder().encodeToString(it) },
                wantedFiles = r.wantedFiles?.toList(),
                mediaFormat = fmt,
                mediaQuality = quality,
                thumbnail = r.thumbnail,
                uploader = r.uploader,
                playlist = r.link.playlist,
                clipStart = if (clip != null) r.clipStart else null,
                clipEnd = if (clip != null) r.clipEnd else null,
            )
            val problem = if (via == null) blocker(r.link, Route.AUTO) ?: "Can't download this link." else blocker(r.link, via)
            if (problem != null) {
                item.status = Status.FAILED
                item.error = problem
            }
            r.wantedFiles?.let { wanted[item.id] = it }
            items[item.id] = item
            added.add(item)
        }
        dirty = true
        schedule()
        publish()
        added
    }

    suspend fun pause(id: String) = withContext(state) {
        val it = items[id] ?: return@withContext
        if (it.isPackage) {
            children(it).filter { c -> c.status == Status.QUEUED || c.status == Status.ACTIVE }.forEach { c -> pauseOne(c) }
            rollUp(it)
            dirty = true
            schedule()
            publish()
            return@withContext
        }
        if (it.status in setOf(Status.COMPLETED, Status.HANDED_OFF, Status.FAILED)) return@withContext
        pauseOne(it)
        dirty = true
        schedule()
        publish()
    }

    private suspend fun pauseOne(it: DownloadItem) {
        it.status = Status.PAUSED // set first so the cancelled job knows it was a pause
        jobs.remove(it.id)?.cancelAndJoin()
        it.speed = 0
        it.peers = 0
        if (it.via == Route.DIRECT) it.downloaded = it.segments.sumOf { s -> s.done }
    }

    suspend fun resume(id: String) = withContext(state) {
        val it = items[id] ?: return@withContext
        if (it.isPackage) {
            children(it).filter { c -> c.status == Status.PAUSED || c.status == Status.FAILED }.forEach { c ->
                c.status = Status.QUEUED
                c.error = null
            }
            rollUp(it)
            dirty = true
            schedule()
            publish()
            return@withContext
        }
        if (it.status != Status.PAUSED && it.status != Status.FAILED) return@withContext
        it.status = Status.QUEUED
        it.error = null
        dirty = true
        schedule()
        publish()
    }

    suspend fun pauseAll() = withContext(state) {
        items.values.filter { it.parentId == null && (it.status == Status.QUEUED || it.status == Status.ACTIVE || it.status == Status.RESOLVING) }.map { it.id }
    }.forEach { pause(it) }

    suspend fun resumeAll() = withContext(state) { items.values.filter { it.parentId == null && it.status == Status.PAUSED }.map { it.id } }.forEach { resume(it) }

    suspend fun remove(id: String, deleteFile: Boolean) = withContext(state) {
        val it = items[id] ?: return@withContext
        val folders = if (deleteFile && it.status == Status.COMPLETED) topFolders(it.folder, filesOf(it).map { f -> f.folder }) else emptySet()
        children(it).forEach { c -> removeOne(c, deleteFile) }
        removeOne(it, deleteFile)
        // Torrent and library folders that are empty now go too.
        withContext(Dispatchers.IO) { folders.forEach { f -> runCatching { store.removeEmptyFolders(f, it.location) } } }
        it.parentId?.let { p -> items[p]?.let { parent -> parent.childIds = parent.childIds - id } }
        dirty = true
        schedule()
        publish()
    }

    private suspend fun removeOne(it: DownloadItem, deleteFile: Boolean) {
        val id = it.id
        val finished = it.status == Status.COMPLETED
        it.status = Status.PAUSED
        jobs.remove(id)?.cancelAndJoin()
        val ref = it.storeRef
        if (ref != null && (deleteFile || !finished)) {
            // An unfinished partial file is useless on its own, so it goes too.
            withContext(Dispatchers.IO) { runCatching { store.delete(ref) } }
        }
        if (it.via == Route.YTDLP && !finished) withContext(Dispatchers.IO) { runCatching { mediaEngine?.discard(id) } }
        if (it.via == Route.P2P && !finished) withContext(Dispatchers.IO) { runCatching { torrentEngine?.discard(id) } }
        if (finished && deleteFile) withContext(Dispatchers.IO) {
            (it.fileRefs + it.savedFiles.map { f -> f.ref }).distinct().filter { r -> r != ref }.forEach { r -> runCatching { store.delete(r) } }
        }
        items.remove(id)
        wanted.remove(id)
    }

    /** Undo [remove] for an item that was only taken off the list. */
    suspend fun restore(item: DownloadItem) = withContext(state) {
        if (item.id in items) return@withContext
        items[item.id] = item
        dirty = true
        publish()
    }

    suspend fun clearFinished() = withContext(state) {
        val done = items.values.filter { it.parentId == null && (it.status == Status.COMPLETED || it.status == Status.HANDED_OFF) }
        done.forEach { d -> d.childIds.forEach { c -> items.remove(c) }; items.remove(d.id) }
        dirty = true
        publish()
    }

    // ---------- scheduling ----------

    private fun schedule() {
        val all = items.values.sortedBy { it.createdAt }
        var active = all.count { it.status == Status.ACTIVE && !it.via.isDebrid }
        for (it in all) {
            if (it.status != Status.QUEUED) continue
            if (it.isPackage) continue // its files do the work
            if (it.via.isDebrid) startDebrid(it)
            else if (it.via == Route.P2P) startP2p(it) // libtorrent runs its own queue
            else if (active < settings.maxActive) {
                active++
                if (it.via == Route.YTDLP) startMedia(it) else startHttp(it)
            }
        }
    }

    private fun startHttp(it: DownloadItem) {
        it.status = Status.ACTIVE
        it.error = null
        jobs[it.id] = scope.launch {
            try {
                engine.download(it, store, settings.connectionsPerDownload)
                it.status = Status.COMPLETED
                it.finishedAt = System.currentTimeMillis()
                it.speed = 0
                if (it.parentId == null) runCatching { onFinished(it.copy()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(it, e)
            } finally {
                if (jobs[it.id] == coroutineContext[Job]) jobs.remove(it.id)
                dirty = true
                schedule()
                publish()
            }
        }
    }

    private fun startMedia(it: DownloadItem) {
        val engine = mediaEngine ?: return fail(it, IllegalStateException("Media downloads aren't available in this build."))
        it.status = Status.ACTIVE
        it.error = null
        jobs[it.id] = scope.launch {
            try {
                val files = engine.download(it) { p ->
                    // Progress arrives on yt-dlp's reader thread: apply it on the state thread.
                    scope.launch {
                        if (it.status != Status.ACTIVE) return@launch
                        it.remoteProgress = p.fraction
                        it.speed = p.speed
                        it.remoteState = p.stage
                        p.totalBytes?.let { t -> it.size = t; it.downloaded = (t * p.fraction).toLong() }
                    }
                }
                if (files.isEmpty()) throw IllegalStateException("yt-dlp finished without a file")
                it.storeRef = files[0].ref
                it.savedFiles = files.map { f -> SavedFile(f.ref, f.folder, f.name, f.size) }
                it.fileCount = files.size
                if (files.size == 1) {
                    it.filename = files[0].name
                    it.name = files[0].name
                }
                it.size = files.sumOf { f -> f.size ?: 0 }.takeIf { s -> s > 0 }
                it.downloaded = it.size ?: 0
                it.remoteProgress = 1.0
                it.remoteState = null
                it.status = Status.COMPLETED
                it.finishedAt = System.currentTimeMillis()
                it.speed = 0
                runCatching { onFinished(it.copy()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(it, e)
                it.error = MediaFormats.friendlyError(e.message)
            } finally {
                if (jobs[it.id] == coroutineContext[Job]) jobs.remove(it.id)
                dirty = true
                schedule()
                publish()
            }
        }
    }

    private fun startP2p(it: DownloadItem) {
        val engine = torrentEngine ?: return fail(it, IllegalStateException("The torrent client isn't available in this build."))
        it.status = Status.ACTIVE
        it.error = null
        jobs[it.id] = scope.launch {
            try {
                val bytes = it.torrentB64?.let { b -> Base64.getDecoder().decode(b) }
                    ?: if (it.source.startsWith("http", ignoreCase = true)) fetchBytes(it.source) else null
                val files = engine.download(it, bytes) { p ->
                    scope.launch {
                        if (it.status != Status.ACTIVE) return@launch
                        if (p.name != null && (it.name == it.source || it.name == LinkParser.infoHashFromMagnet(it.source) || it.name.startsWith("magnet:"))) it.name = p.name
                        it.downloaded = p.done
                        it.size = p.total
                        it.speed = p.speed
                        it.peers = p.peers
                        it.seeds = p.seeds
                        it.remoteState = p.state
                    }
                }
                if (files.isEmpty()) throw IllegalStateException("The torrent finished without files")
                it.storeRef = files[0].ref
                it.fileRefs = files.map { f -> f.ref }
                it.savedFiles = files.map { f -> SavedFile(f.ref, f.folder, f.name, f.size) }
                it.fileCount = files.size
                it.size = files.sumOf { f -> f.size ?: 0 }.takeIf { s -> s > 0 } ?: it.size
                it.downloaded = it.size ?: it.downloaded
                it.remoteState = null
                it.status = Status.COMPLETED
                it.finishedAt = System.currentTimeMillis()
                it.speed = 0
                it.peers = 0
                runCatching { onFinished(it.copy()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(it, e)
            } finally {
                if (jobs[it.id] == coroutineContext[Job]) jobs.remove(it.id)
                dirty = true
                schedule()
                publish()
            }
        }
    }

    /** Title, thumbnail and length of a media link for the media screen. */
    suspend fun mediaInfo(url: String, playlist: Boolean): MediaInfo {
        val engine = mediaEngine ?: throw IllegalStateException("Media downloads aren't available in this build.")
        return try {
            engine.info(url, playlist)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(MediaFormats.friendlyError(e.message), e)
        }
    }

    private fun startDebrid(it: DownloadItem) {
        it.status = Status.RESOLVING
        it.error = null
        jobs[it.id] = scope.launch {
            try {
                val provider = providerFactory(it.via, settings)
                val onRemoteId = { id: String -> it.remoteId = id; dirty = true }
                val onProgress = { p: app.hakobu.core.debrid.RemoteProgress ->
                    it.remoteProgress = p.progress
                    it.remoteState = p.state
                    it.speed = p.speed
                    if (p.name != null && (it.name == it.source || it.name == LinkParser.infoHashFromMagnet(it.source))) it.name = p.name
                }
                val files = if (it.kind == LinkKind.TORRENT) {
                    val bytes = it.torrentB64?.let { b -> Base64.getDecoder().decode(b) }
                        ?: if (it.source.startsWith("http", ignoreCase = true)) fetchBytes(it.source) else null
                    provider.resolveTorrent(TorrentJob(magnet = it.source.takeIf { bytes == null }, torrent = bytes, remoteId = it.remoteId, wanted = wanted[it.id] ?: it.wantedFiles?.toSet()), onRemoteId, onProgress)
                } else {
                    provider.resolveLink(it.source, it.remoteId, onRemoteId, onProgress)
                }
                val torrent = it.kind == LinkKind.TORRENT
                val pkg = Names.sanitize(it.packageName ?: it.name)
                // Torrents always get a folder named after the torrent (a single-file torrent's name is the file's,
                // so its extension is dropped); hoster packages only when there are several files.
                val top = when {
                    torrent -> packageFolder(it.packageName ?: it.name, files)
                    files.size > 1 -> pkg
                    else -> ""
                }
                val children = files.map { f ->
                    val sub = if (torrent) f.path?.split('/')?.filter { p -> p.isNotEmpty() }?.dropLast(1).orEmpty().map { p -> Names.sanitize(p) } else emptyList()
                    DownloadItem(
                        id = UUID.randomUUID().toString(),
                        kind = LinkKind.HTTP,
                        via = Route.DIRECT,
                        source = f.url,
                        name = f.filename ?: LinkParser.nameFromUrl(f.url),
                        folder = (listOf(it.folder, top) + sub).filter { p -> p.isNotEmpty() }.joinToString("/"),
                        location = it.location,
                        packageName = pkg,
                        suggestedName = f.filename,
                        size = f.size,
                        parentId = it.id,
                    )
                }
                children.forEach { c -> items[c.id] = c }
                it.childIds = children.map { c -> c.id }
                it.remoteProgress = 1.0
                it.remoteState = "ready"
                it.speed = 0
                rollUp(it)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(it, e)
            } finally {
                if (jobs[it.id] == coroutineContext[Job]) jobs.remove(it.id)
                dirty = true
                schedule()
                publish()
            }
        }
    }

    private fun children(it: DownloadItem): List<DownloadItem> = it.childIds.mapNotNull { c -> items[c] }

    // ---------- make scrapable ----------

    /** The first folder level below [base] that each of [folders] sits in (never [base] itself). */
    private fun topFolders(base: String, folders: List<String>): Set<String> =
        folders.filter { it != base && (base.isEmpty() || it.startsWith("$base/")) }
            .map { f -> val rest = if (base.isEmpty()) f else f.removePrefix("$base/"); listOf(base, rest.substringBefore('/')).filter { p -> p.isNotEmpty() }.joinToString("/") }
            .toSet()

    /** Take finished and failed media (yt-dlp) downloads off the list. Their files stay. Returns how many. */
    suspend fun clearMediaHistory(): Int = withContext(state) {
        val gone = items.values.filter { it.parentId == null && it.via == Route.YTDLP && (it.status == Status.COMPLETED || it.status == Status.FAILED) }
        gone.forEach { g ->
            if (g.status == Status.FAILED) runCatching { withContext(Dispatchers.IO) { mediaEngine?.discard(g.id) } }
            items.remove(g.id)
        }
        dirty = true
        publish()
        gone.size
    }

    private fun filesOf(it: DownloadItem): List<SavedFile> = when {
        it.isPackage -> children(it).filter { c -> c.status == Status.COMPLETED }.mapNotNull { c -> c.storeRef?.let { r -> SavedFile(r, c.folder, c.filename ?: c.name, c.size) } }
        it.savedFiles.isNotEmpty() -> it.savedFiles
        else -> it.storeRef?.let { r -> listOf(SavedFile(r, it.folder, it.filename ?: it.name, it.size)) }.orEmpty()
    }

    /** The finished files of [id] for the renamer, or null while it isn't finished. */
    suspend fun scrapeSource(id: String): ScrapeSource? = withContext(state) {
        val it = items[id] ?: return@withContext null
        if (it.status != Status.COMPLETED) return@withContext null
        val files = filesOf(it)
        if (files.isEmpty()) null else ScrapeSource(it.folder, it.packageName ?: it.name, files)
    }

    /** Carry out a [MediaNamer] plan: move each file, report (done, total), then drop the emptied folders. */
    suspend fun rename(id: String, plan: ScrapePlan, onProgress: (Int, Int) -> Unit) {
        val item = withContext(state) { items[id] } ?: throw IllegalStateException("This download is gone.")
        val base = item.folder
        val total = plan.steps.size
        val moved = HashMap<String, SavedFile>()
        try {
            plan.steps.forEachIndexed { i, step ->
                val done = withContext(Dispatchers.IO) { store.move(step.file.ref, step.folder, step.name, item.location) }
                moved[step.file.ref] = SavedFile(done.ref, step.folder, done.name, step.file.size)
                onProgress(i + 1, total)
            }
        } finally {
            withContext(state) {
                if (item.isPackage) {
                    children(item).forEach { c ->
                        moved[c.storeRef]?.let { f -> c.storeRef = f.ref; c.folder = f.folder; c.filename = f.name; c.name = f.name }
                    }
                } else {
                    item.savedFiles = filesOf(item).map { f -> moved[f.ref] ?: f }
                    moved[item.storeRef]?.let { f -> item.storeRef = f.ref; if (item.fileCount <= 1) item.filename = f.name }
                    item.fileRefs = item.fileRefs.map { r -> moved[r]?.ref ?: r }
                }
                if (moved.size == total) item.scrapedAs = plan.root.substringAfterLast('/')
                dirty = true
                publish()
            }
        }
        // The old torrent folders are usually empty now.
        val old = topFolders(base, plan.steps.map { it.file.folder })
        withContext(Dispatchers.IO) { old.forEach { f -> runCatching { store.removeEmptyFolders(f, item.location) } } }
    }

    private fun packageFolder(name: String, files: List<app.hakobu.core.debrid.RemoteFile>): String {
        val single = files.singleOrNull()
        val n = if (single != null && (single.filename == name || single.path == name)) {
            val dot = name.lastIndexOf('.')
            if (dot > 0 && name.length - dot <= 6) name.substring(0, dot) else name
        } else name
        return Names.sanitize(n)
    }

    /**
     * A torrent's card follows its files: busy while any file moves, done when all are, failed when one failed
     * and nothing else is moving, paused otherwise. Also sums up the bytes for the device bar.
     */
    private fun rollUp(p: DownloadItem, notify: Boolean = true) {
        val kids = children(p)
        if (kids.isEmpty()) return
        p.deviceDownloaded = kids.sumOf { c -> if (c.status == Status.COMPLETED) (c.size ?: c.downloaded) else c.downloaded }
        p.deviceSize = if (kids.all { c -> (c.size ?: 0) > 0 }) kids.sumOf { c -> c.size!! } else null
        p.deviceSpeed = kids.filter { c -> c.status == Status.ACTIVE }.sumOf { c -> c.speed }
        p.fileCount = kids.size
        val before = p.status
        p.status = when {
            kids.any { c -> c.status == Status.ACTIVE || c.status == Status.QUEUED } -> Status.ACTIVE
            kids.all { c -> c.status == Status.COMPLETED } -> Status.COMPLETED
            kids.any { c -> c.status == Status.FAILED } -> Status.FAILED
            else -> Status.PAUSED
        }
        p.error = if (p.status == Status.FAILED) {
            val bad = kids.filter { c -> c.status == Status.FAILED }
            if (kids.size == 1) bad[0].error else "${bad.size} of ${kids.size} files failed: ${bad[0].error}"
        } else null
        if (p.status == Status.COMPLETED && before != Status.COMPLETED) {
            p.finishedAt = System.currentTimeMillis()
            p.deviceDownloaded = p.deviceSize ?: p.deviceDownloaded
            if (notify) runCatching { onFinished(p.copy()) }
        }
    }

    private suspend fun fetchBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).await().use { res ->
            if (!res.isSuccessful) throw HttpStatusException(res.code, res.message)
            res.body!!.bytes()
        }
    }

    private fun fail(it: DownloadItem, e: Exception) {
        it.status = Status.FAILED
        it.speed = 0
        it.error = e.message ?: e.javaClass.simpleName
    }

    // ---------- progress / persistence ----------

    private suspend fun ticker() {
        val lastBytes = HashMap<String, Long>()
        var lastTime = System.nanoTime()
        while (scope.isActive) {
            delay(tickMs)
            val now = System.nanoTime()
            val secs = (now - lastTime) / 1e9
            lastTime = now
            for (it in items.values) {
                if (it.status != Status.ACTIVE || it.via != Route.DIRECT) continue
                it.downloaded = it.segments.sumOf { s -> s.done }
                val prev = lastBytes[it.id]
                if (prev != null && secs > 0) {
                    val inst = ((it.downloaded - prev) / secs).toLong().coerceAtLeast(0)
                    it.speed = if (it.speed == 0L) inst else (it.speed * 0.6 + inst * 0.4).toLong()
                }
                lastBytes[it.id] = it.downloaded
                dirty = true
            }
            lastBytes.keys.retainAll { id -> items[id]?.status == Status.ACTIVE }
            if (items.values.any { it.status == Status.ACTIVE }) dirty = true
            publish()
            if (dirty && System.currentTimeMillis() - lastSave > 2000) save()
        }
    }

    private fun publish() {
        items.values.filter { it.isPackage }.forEach { rollUp(it) }
        _items.value = items.values.map { it.copy() }.sortedByDescending { it.createdAt }
    }

    /**
     * Read the saved list. A file that can't be parsed is kept as downloads.json.corrupt (instead of being
     * overwritten by the next save), and the temp copy from an interrupted save is used when it is complete.
     */
    private fun loadState(f: File): SavedState? {
        val tmp = File(f.path + ".tmp")
        fun parse(file: File) = runCatching { json.decodeFromString<SavedState>(file.readText()) }.getOrNull()
        if (!f.exists()) return if (tmp.exists()) parse(tmp) else null
        parse(f)?.let { return it }
        runCatching { f.copyTo(File(f.path + ".corrupt"), overwrite = true) }
        corruptStateKept = true
        return if (tmp.exists()) parse(tmp) else null
    }

    /** True when the saved list was damaged at start; the old file is kept as downloads.json.corrupt. */
    var corruptStateKept = false
        private set

    /** Last save failure (e.g. storage full), or null. The list stays unsaved-but-dirty and is retried. */
    var saveError: String? = null
        private set

    private fun save() {
        lastSave = System.currentTimeMillis()
        val f = stateFile ?: run { dirty = false; return }
        try {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(json.encodeToString(SavedState.serializer(), SavedState(items.values.toList())))
            try {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            dirty = false
            saveError = null
        } catch (e: IOException) {
            // Storage full or the disk is unavailable: keep running, keep the list in memory, try again later.
            dirty = true
            saveError = e.message ?: e.javaClass.simpleName
        }
    }

    /** Persist now (the app calls this when it goes to the background). */
    suspend fun flush() = withContext(state) { save() }
}

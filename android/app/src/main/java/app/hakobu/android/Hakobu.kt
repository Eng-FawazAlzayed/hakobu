package app.hakobu.android

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.hakobu.core.DownloadManager
import app.hakobu.core.HosterRegistry
import app.hakobu.core.Route
import app.hakobu.core.Settings
import app.hakobu.core.Status
import app.hakobu.core.debrid.DebridProvider
import app.hakobu.core.debrid.RealDebrid
import app.hakobu.core.debrid.TorBox
import app.hakobu.core.AddRequest
import app.hakobu.core.LinkKind
import app.hakobu.core.ParsedLink
import app.hakobu.core.search.PluginSearchEngine
import app.hakobu.core.search.PluginStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** App-wide objects: the engine, settings and the hook that keeps the download service running. */
class Hakobu(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e("Hakobu", "Background task failed", e) })

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val settingsStore = SettingsStore(context)
    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    val store = MediaStoreFileStore(context)

    val xAccount = XAccount(context)

    val media = YtDlpEngine(context, store, client, xAccount)

    /** BitTorrent on the device (LibreTorrent-style libtorrent session). */
    val torrents = LibtorrentEngine(context, store)

    val manager = DownloadManager(
        client = client,
        store = store,
        stateFile = File(context.filesDir, "downloads.json"),
        hosters = HosterRegistry(client, File(context.filesDir, "hosters.json")),
        initialSettings = _settings.value,
        onFinished = { item -> Notifications.finished(context, item) },
        mediaEngine = media,
        torrentEngine = torrents,
    )

    /** Search plugins (Unchained format). None are bundled; the user adds a repository or a plugin file. */
    val plugins = PluginStore(File(context.filesDir, "plugins"), client)
    val search = PluginSearchEngine(client)

    /** A torrent waiting for the user to pick debrid or P2P (when Settings says "Ask each time"). */
    data class PendingTorrent(val source: String, val name: String, val bytes: ByteArray?)

    /** Torrents waiting for the start sheet: where to save, and debrid or the built-in client. */
    val pendingTorrents = MutableStateFlow<List<PendingTorrent>>(emptyList())

    sealed interface StartResult {
        data object Started : StartResult
        data object Asking : StartResult
        data class Problem(val message: String) : StartResult
    }

    /** Debrid service and the built-in client are both possible, so the start sheet offers both. */
    fun canChooseRoute(s: Settings = settings.value) = s.configuredDebrid() != null && s.torrentRoute == Route.AUTO

    /** The route a torrent takes when the user doesn't pick one. */
    fun torrentRoute(source: String, name: String): Route? =
        manager.defaultRoute(ParsedLink(LinkKind.TORRENT, source, name, infoHash = app.hakobu.core.LinkParser.infoHashFromMagnet(source)))

    /**
     * A magnet, a .torrent file or a link to one. [route] null = not confirmed yet: the start sheet asks where
     * to save (and debrid or P2P) when Settings say so; otherwise it starts right away in the default folder.
     */
    suspend fun startTorrent(
        source: String, name: String, torrentBytes: ByteArray? = null, route: Route? = null, location: String? = null,
        wantedFiles: Set<String>? = null,
    ): StartResult {
        val link = ParsedLink(LinkKind.TORRENT, source, name, infoHash = app.hakobu.core.LinkParser.infoHashFromMagnet(source))
        val s = settings.value
        if (route == null && (s.askLocation || canChooseRoute(s))) {
            pendingTorrents.value = pendingTorrents.value + PendingTorrent(source, name, torrentBytes)
            return StartResult.Asking
        }
        val via = route ?: manager.defaultRoute(link) ?: return StartResult.Problem("Add your Real-Debrid token or TorBox key in Settings, or pick the torrent client.")
        manager.blocker(link, via)?.let { return StartResult.Problem(it) }
        val where = location ?: s.defaultLocation.ifEmpty { null }
        manager.add(listOf(AddRequest(link = link, via = via, torrentBytes = torrentBytes, location = where, wantedFiles = wantedFiles)))
        return StartResult.Started
    }

    /** A torrent's file list, and its .torrent data when that had to be fetched (so the download can reuse it). */
    data class TorrentListing(val meta: app.hakobu.core.TorrentMeta, val bytes: ByteArray?)

    /**
     * The files inside a torrent, for the "Choose files" list: read from the .torrent data, or for a magnet from
     * TorBox's cache (instant when it's cached there) or from peers with the built-in client (up to a minute).
     */
    suspend fun listTorrentFiles(pending: PendingTorrent): TorrentListing = kotlinx.coroutines.withContext(Dispatchers.IO) {
        pending.bytes?.let { return@withContext TorrentListing(app.hakobu.core.TorrentFiles.parse(it), null) }
        if (pending.source.startsWith("http", ignoreCase = true)) {
            val bytes = client.newCall(okhttp3.Request.Builder().url(pending.source).build()).execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException("Couldn't download the .torrent file (${r.code})")
                r.body?.bytes() ?: throw java.io.IOException("The .torrent file is empty")
            }
            return@withContext TorrentListing(app.hakobu.core.TorrentFiles.parse(bytes), bytes)
        }
        val hash = app.hakobu.core.LinkParser.infoHashFromMagnet(pending.source)
        val s = settings.value
        if (hash != null && s.torboxKey.isNotBlank()) {
            runCatching { TorBox(s.torboxKey, client).cachedFiles(hash) }.getOrNull()?.let { return@withContext TorrentListing(it, null) }
        }
        val bytes = torrents.fetchMetadata(pending.source)
            ?: throw java.io.IOException("No peers sent the file list within a minute. You can still download everything.")
        TorrentListing(app.hakobu.core.TorrentFiles.parse(bytes), bytes)
    }

    /** Keep access to a folder picked with the system picker across restarts. */
    fun keepFolder(uri: android.net.Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    /** The renamer's first guess for a finished download, checked against TMDB when there's a key. */
    suspend fun scrapeGuess(id: String): Pair<app.hakobu.core.ScrapeSource, app.hakobu.core.ScrapeGuess>? {
        val source = manager.scrapeSource(id) ?: return null
        var guess = app.hakobu.core.MediaNamer.guess(source.packageName, source.files)
        val key = settings.value.tmdbKey
        if (key.isNotBlank()) guess = app.hakobu.core.Tmdb(client, key).improve(guess)
        return source to guess
    }

    init {
        // Unpack yt-dlp and keep it current in the background.
        scope.launch { runCatching { media.update() } }
        scope.launch {
            manager.start()
            // Keep a foreground service alive while anything is moving, so Android doesn't stop the downloads.
            manager.itemsFlow
                .map { list -> list.any { it.status == Status.ACTIVE || it.status == Status.RESOLVING || it.status == Status.QUEUED } }
                .distinctUntilChanged()
                .collect { busy -> if (busy) startService() }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                scope.launch { manager.flush() }
            }
        })
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
        } catch (e: Exception) {
            // Android 12+ refuses to start a foreground service from the background; the next app start retries.
            Log.w("Hakobu", "Couldn't start the download service", e)
        }
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        val next = transform(_settings.value)
        _settings.value = next
        settingsStore.save(next)
        scope.launch { manager.updateSettings { next } }
    }

    fun provider(route: Route, s: Settings = settings.value): DebridProvider =
        if (route == Route.TORBOX) TorBox(s.torboxKey, client) else RealDebrid(s.realdebridToken, client)
}

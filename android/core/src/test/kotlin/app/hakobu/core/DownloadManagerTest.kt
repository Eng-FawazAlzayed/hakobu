package app.hakobu.core

import app.hakobu.core.debrid.DebridProvider
import app.hakobu.core.debrid.DebridUser
import app.hakobu.core.debrid.RemoteFile
import app.hakobu.core.debrid.RemoteProgress
import app.hakobu.core.debrid.TorrentJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DownloadManagerTest {
    private val payload = Random(1).nextBytes(12 * 1024 * 1024)
    private val server = MockWebServer()
    private var rangeRequests = 0
    private lateinit var tmp: File
    private val client = OkHttpClient()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @BeforeTest
    fun setUp() {
        tmp = Files.createTempDirectory("hakobu-test").toFile()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/page")) return MockResponse().setHeader("Content-Type", "text/html").setBody("<html></html>")
                if (path.startsWith("/missing")) return MockResponse().setResponseCode(404)
                if (path.startsWith("/noname")) {
                    return MockResponse().setHeader("Content-Disposition", "attachment; filename=\"named by server.bin\"")
                        .setBody(Buffer().write(payload))
                }
                val m = Regex("""bytes=(\d+)-(\d*)""").find(request.getHeader("Range").orEmpty())
                    ?: return MockResponse().setBody(Buffer().write(payload))
                synchronized(this@DownloadManagerTest) { rangeRequests++ }
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: (payload.size - 1)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload, start, end - start + 1))
                    .throttleBody(256 * 1024, 20, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
        tmp.deleteRecursively()
    }

    private fun manager(provider: DebridProvider? = null, settings: Settings = Settings(connectionsPerDownload = 4), media: MediaEngine? = null, torrents: TorrentEngine? = null) = DownloadManager(
        client = client,
        store = LocalFileStore(File(tmp, "dl")),
        stateFile = File(tmp, "state.json"),
        hosters = HosterRegistry(client, null, tbUrl = server.url("/x").toString(), rdUrl = server.url("/x").toString(), rdDomainsUrl = server.url("/x").toString()),
        initialSettings = settings,
        providerFactory = { _, _ -> provider ?: error("no provider") },
        tickMs = 50,
        mediaEngine = media,
        torrentEngine = torrents,
    )

    private suspend fun DownloadManager.waitFor(what: String, ms: Long = 30_000, cond: (List<DownloadItem>) -> Boolean) {
        try {
            withTimeout(ms) { while (!cond(itemsFlow.value)) delay(25) }
        } catch (e: Exception) {
            throw AssertionError("Timed out waiting for $what: ${itemsFlow.value}")
        }
    }

    private fun link(path: String) = ParsedLink(LinkKind.HTTP, server.url(path).toString(), path.trimStart('/'))

    @Test
    fun segmentedDownloadPausesAndResumes() = runBlocking {
        val m = manager()
        m.start()
        val item = m.add(listOf(AddRequest(link("/file.bin"))))[0]
        m.waitFor("progress") { it[0].downloaded > 1_000_000 }
        m.pause(item.id)
        val paused = m.itemsFlow.value[0]
        assertEquals(Status.PAUSED, paused.status)
        assertTrue(paused.downloaded < payload.size, "paused before the end")
        assertEquals(4, paused.segments.size)
        m.resume(item.id)
        m.waitFor("completion") { it[0].status == Status.COMPLETED }
        val done = File(tmp, "dl/file.bin")
        assertEquals(sha(payload), sha(done.readBytes()))
        assertTrue(!File(tmp, "dl/file.bin.part").exists())
        m.close()
        // State survives a restart.
        val m2 = manager()
        m2.start()
        assertEquals(Status.COMPLETED, m2.itemsFlow.value[0].status)
        m2.close()
    }

    @Test
    fun usesServerFilenameAndAvoidsClashes() = runBlocking {
        val m = manager()
        m.start()
        m.add(listOf(AddRequest(link("/noname"))))
        m.waitFor("first") { it.all { i -> i.status == Status.COMPLETED } }
        m.add(listOf(AddRequest(link("/noname"))))
        m.waitFor("second") { it.size == 2 && it.all { i -> i.status == Status.COMPLETED } }
        assertTrue(File(tmp, "dl/named by server.bin").exists())
        assertTrue(File(tmp, "dl/named by server (1).bin").exists())
        m.close()
    }

    @Test
    fun webPagesAndMissingFilesFail() = runBlocking {
        val m = manager()
        m.start()
        m.add(listOf(AddRequest(link("/page")), AddRequest(link("/missing"))))
        m.waitFor("failures") { it.size == 2 && it.all { i -> i.status == Status.FAILED } }
        val errors = m.itemsFlow.value.map { it.error.orEmpty() }
        assertTrue(errors.any { "web page" in it }, errors.toString())
        assertTrue(errors.any { "404" in it }, errors.toString())
        m.close()
    }

    private fun fakeTorrent(name: String, files: List<RemoteFile>, onResolve: () -> Unit = {}) = object : DebridProvider {
        override val name = "Fake"
        var gotWanted: Set<String>? = null
        var resolves = 0
        override suspend fun user() = DebridUser("me", true, null)
        override suspend fun resolveLink(link: String, remoteId: String?, onRemoteId: (String) -> Unit, onProgress: (RemoteProgress) -> Unit) =
            listOf(RemoteFile(server.url("/a.bin").toString(), "a.bin", payload.size.toLong()))
        override suspend fun resolveTorrent(job: TorrentJob, onRemoteId: (String) -> Unit, onProgress: (RemoteProgress) -> Unit): List<RemoteFile> {
            resolves++
            onResolve()
            gotWanted = job.wanted
            onRemoteId("42")
            onProgress(RemoteProgress(0.5, "downloading", 1000, 3, name))
            delay(100)
            return files
        }
    }

    private val magnet get() = LinkParser.parse("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567")[0]

    @Test
    fun torrentFilesLandInAFolderNamedAfterTheTorrent() = runBlocking {
        val fake = fakeTorrent(
            "Linux ISO",
            listOf(
                RemoteFile(server.url("/one.bin").toString(), "one.bin", payload.size.toLong(), "Disc 1/one.bin"),
                RemoteFile(server.url("/two.bin").toString(), "two.bin", payload.size.toLong(), "two.bin"),
            ),
        )
        val finished = mutableListOf<DownloadItem>()
        val m = DownloadManager(
            client = client, store = LocalFileStore(File(tmp, "dl")), stateFile = File(tmp, "state.json"),
            hosters = HosterRegistry(client, null, tbUrl = server.url("/x").toString(), rdUrl = server.url("/x").toString(), rdDomainsUrl = server.url("/x").toString()),
            initialSettings = Settings(torboxKey = "k", connectionsPerDownload = 2),
            providerFactory = { _, _ -> fake }, tickMs = 50, onFinished = { synchronized(finished) { finished.add(it) } },
        )
        m.start()
        val parent = m.add(listOf(AddRequest(magnet, wantedFiles = setOf("one.bin|1"))))[0]
        assertEquals(Route.TORBOX, parent.via)
        m.waitFor("the torrent to finish on the device") { list -> list.find { it.id == parent.id }?.status == Status.COMPLETED }
        val p = m.itemsFlow.value.first { it.id == parent.id }
        assertEquals("Linux ISO", p.name)
        assertEquals("42", p.remoteId)
        assertEquals(1.0, p.remoteProgress)
        assertEquals(2L * payload.size, p.deviceSize)
        assertEquals(2L * payload.size, p.deviceDownloaded)
        assertEquals(setOf("one.bin|1"), fake.gotWanted)
        // Every file goes into a folder named exactly after the torrent, keeping the torrent's own sub folders.
        assertEquals(sha(payload), sha(File(tmp, "dl/Linux ISO/Disc 1/one.bin").readBytes()))
        assertTrue(File(tmp, "dl/Linux ISO/two.bin").exists())
        // One "finished" notice for the torrent, not one per file.
        assertEquals(listOf(parent.id), finished.map { it.id })
        m.close()
    }

    @Test
    fun makeScrapableRenamesAFinishedTorrentIntoPlexFolders() = runBlocking {
        val fake = fakeTorrent(
            "The.Bear.S02.1080p.WEB.h264-GRP",
            listOf(
                RemoteFile(server.url("/e1.bin").toString(), "The.Bear.S02E01.1080p.WEB.h264-GRP.mkv", payload.size.toLong(), "The.Bear.S02E01.1080p.WEB.h264-GRP.mkv"),
                RemoteFile(server.url("/e2.bin").toString(), "The.Bear.S02E02.1080p.WEB.h264-GRP.mkv", payload.size.toLong(), "The.Bear.S02E02.1080p.WEB.h264-GRP.mkv"),
            ),
        )
        val m = manager(fake, Settings(torboxKey = "k", connectionsPerDownload = 2))
        m.start()
        val parent = m.add(listOf(AddRequest(magnet)))[0]
        m.waitFor("done") { list -> list.find { it.id == parent.id }?.status == Status.COMPLETED }
        val source = m.scrapeSource(parent.id)!!
        assertEquals("", source.base)
        assertEquals(2, source.files.size)
        val guess = MediaNamer.guess(source.packageName, source.files)
        val plan = MediaNamer.plan(source.base, source.files, guess)
        val progress = mutableListOf<Int>()
        m.rename(parent.id, plan) { done, _ -> progress.add(done) }
        assertEquals(listOf(1, 2), progress)
        assertEquals(sha(payload), sha(File(tmp, "dl/The Bear/Season 02/The Bear - S02E01.mkv").readBytes()))
        assertTrue(File(tmp, "dl/The Bear/Season 02/The Bear - S02E02.mkv").exists())
        assertTrue(!File(tmp, "dl/The.Bear.S02.1080p.WEB.h264-GRP").exists(), "the emptied torrent folder is cleaned up")
        val p = m.itemsFlow.value.first { it.id == parent.id }
        assertEquals("The Bear", p.scrapedAs)
        // Renaming again finds the files where they are now: nothing left to move.
        val again = m.scrapeSource(parent.id)!!
        assertTrue(MediaNamer.plan(again.base, again.files, guess).steps.isEmpty())
        // Deleting with files still finds the renamed files.
        m.remove(parent.id, deleteFile = true)
        assertTrue(!File(tmp, "dl/The Bear/Season 02/The Bear - S02E01.mkv").exists())
        assertTrue(!File(tmp, "dl/The Bear").exists(), "the emptied library folder goes too")
        m.close()
    }

    @Test
    fun aChosenLocationReachesTheFileStoreForEveryFile() = runBlocking {
        val seen = mutableListOf<String?>()
        val local = LocalFileStore(File(tmp, "dl"))
        val spy = object : FileStore by local {
            override fun create(folder: String, name: String, location: String?): StoredFile {
                synchronized(seen) { seen.add(location) }
                return local.create(folder, name, location)
            }
        }
        val fake = fakeTorrent("Pack", listOf(
            RemoteFile(server.url("/a.bin").toString(), "a.bin", payload.size.toLong(), "a.bin"),
            RemoteFile(server.url("/b.bin").toString(), "b.bin", payload.size.toLong(), "b.bin"),
        ))
        val m = DownloadManager(
            client = client, store = spy, stateFile = File(tmp, "state.json"),
            hosters = HosterRegistry(client, null, tbUrl = server.url("/x").toString(), rdUrl = server.url("/x").toString(), rdDomainsUrl = server.url("/x").toString()),
            initialSettings = Settings(torboxKey = "k", connectionsPerDownload = 2),
            providerFactory = { _, _ -> fake }, tickMs = 50,
        )
        m.start()
        val parent = m.add(listOf(AddRequest(magnet, location = "content://tree/Movies")))[0]
        m.waitFor("done") { list -> list.find { it.id == parent.id }?.status == Status.COMPLETED }
        assertEquals<List<String?>>(listOf("content://tree/Movies", "content://tree/Movies"), seen)
        m.close()
    }

    @Test
    fun singleFileTorrentStillGetsItsOwnFolder() = runBlocking {
        val fake = fakeTorrent("Movie (2024) 1080p.mkv", listOf(RemoteFile(server.url("/m.bin").toString(), "Movie (2024) 1080p.mkv", payload.size.toLong(), "Movie (2024) 1080p.mkv")))
        val m = manager(fake, Settings(realdebridToken = "t", connectionsPerDownload = 2))
        m.start()
        val parent = m.add(listOf(AddRequest(magnet)))[0]
        m.waitFor("done") { list -> list.find { it.id == parent.id }?.status == Status.COMPLETED }
        assertTrue(File(tmp, "dl/Movie (2024) 1080p/Movie (2024) 1080p.mkv").exists())
        m.close()
    }

    @Test
    fun torrentControlsActOnItsFilesAndSurviveARestart() = runBlocking {
        val fake = fakeTorrent("Pack", listOf(RemoteFile(server.url("/big.bin").toString(), "big.bin", payload.size.toLong(), "big.bin")))
        val m = manager(fake, Settings(torboxKey = "k", connectionsPerDownload = 2))
        m.start()
        val parent = m.add(listOf(AddRequest(magnet)))[0]
        m.waitFor("device download to start") { list -> list.find { it.id == parent.id }?.let { it.isPackage && it.status == Status.ACTIVE && it.deviceDownloaded > 0 } == true }
        m.pause(parent.id)
        m.waitFor("paused") { list -> list.find { it.id == parent.id }?.status == Status.PAUSED && list.filter { it.parentId == parent.id }.all { it.status == Status.PAUSED } }
        m.close()

        val m2 = manager(fake, Settings(torboxKey = "k", connectionsPerDownload = 2))
        m2.start()
        m2.resume(parent.id)
        m2.waitFor("done after restart") { list -> list.find { it.id == parent.id }?.status == Status.COMPLETED }
        assertEquals(1, fake.resolves, "the cloud side is not asked again once the files are known")
        assertEquals(1, m2.itemsFlow.value.count { it.parentId == parent.id })
        assertEquals(sha(payload), sha(File(tmp, "dl/Pack/big.bin").readBytes()))

        m2.remove(parent.id, deleteFile = true)
        assertTrue(m2.itemsFlow.value.isEmpty(), "removing the torrent removes its files from the list")
        assertTrue(!File(tmp, "dl/Pack/big.bin").exists())
        m2.close()
    }

    private class FakeP2p : TorrentEngine {
        val calls = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        @Volatile var hold = true
        @Volatile var wanted: Set<String>? = null
        override suspend fun download(item: DownloadItem, torrent: ByteArray?, onProgress: (TorrentProgress) -> Unit): List<MediaFile> {
            synchronized(calls) { calls.add(item.source) }
            wanted = item.wantedFiles
            onProgress(TorrentProgress("Big Buck Bunny", 50, 100, 10, 7, 3, "downloading"))
            while (hold) delay(20)
            onProgress(TorrentProgress("Big Buck Bunny", 100, 100, 0, 0, 0, "saving"))
            return listOf(MediaFile("ref-a", "a.mkv", 60), MediaFile("ref-b", "b.srt", 40))
        }
        override fun discard(id: String) { discarded.add(id) }
    }

    @Test
    fun pickedTorrentFilesSurviveARestartAndReachDebridAndTheBuiltInClient() = runBlocking {
        val fake = fakeTorrent("Pack", listOf(RemoteFile(server.url("/a.bin").toString(), "a.bin", payload.size.toLong(), "a.bin")))
        val picked = setOf(app.hakobu.core.debrid.fileKey("a.bin", payload.size.toLong()))
        val m = manager(fake, Settings(torboxKey = "k"))
        val added = m.add(listOf(AddRequest(magnet, wantedFiles = picked)))[0]
        assertEquals(picked, added.wantedFiles)
        m.close()

        val m2 = manager(fake, Settings(torboxKey = "k"))
        m2.start()
        m2.waitFor("resolved after restart") { list -> list.find { it.id == added.id }?.childIds?.isNotEmpty() == true }
        assertEquals(picked, fake.gotWanted, "the picked files are kept across a restart")
        m2.close()

        val p2p = FakeP2p().apply { hold = false }
        val m3 = manager(settings = Settings(torrentRoute = Route.P2P), torrents = p2p)
        m3.start()
        val item = m3.add(listOf(AddRequest(magnet, via = Route.P2P, wantedFiles = picked)))[0]
        m3.waitFor("p2p done") { list -> list.find { it.id == item.id }?.status == Status.COMPLETED }
        assertEquals(picked, p2p.wanted, "the built-in client gets the picked files")
        m3.close()
    }

    @Test
    fun p2pTorrentsUseTheBuiltInClientWhenChosen() = runBlocking {
        val p2p = FakeP2p()
        val m = manager(settings = Settings(realdebridToken = "t", torrentRoute = Route.P2P), torrents = p2p)
        assertEquals(Route.P2P, m.defaultRoute(magnet))
        m.start()
        val item = m.add(listOf(AddRequest(magnet)))[0]
        assertEquals(Route.P2P, item.via)
        m.waitFor("progress") { it[0].downloaded == 50L && it[0].peers == 7 }
        assertEquals("Big Buck Bunny", m.itemsFlow.value[0].name)
        assertEquals(0.5, m.itemsFlow.value[0].progress)
        m.pause(item.id)
        assertEquals(Status.PAUSED, m.itemsFlow.value[0].status)
        m.resume(item.id)
        m.waitFor("running again") { it[0].status == Status.ACTIVE && p2p.calls.size == 2 }
        p2p.hold = false
        m.waitFor("done") { it[0].status == Status.COMPLETED }
        assertEquals(2, m.itemsFlow.value[0].fileCount)
        assertEquals(100L, m.itemsFlow.value[0].size)
        m.close()
    }

    @Test
    fun p2pIsTheFallbackWithoutDebridAndCancellingDiscardsData() = runBlocking {
        val p2p = FakeP2p()
        val m = manager(settings = Settings(), torrents = p2p)
        assertEquals(Route.P2P, m.defaultRoute(magnet))
        m.start()
        val item = m.add(listOf(AddRequest(magnet)))[0]
        m.waitFor("started") { it[0].status == Status.ACTIVE && p2p.calls.isNotEmpty() }
        m.remove(item.id, deleteFile = false)
        assertEquals(listOf(item.id), p2p.discarded)
        m.close()
    }

    @Test
    fun routing() = runBlocking {
        val m = manager(settings = Settings())
        val magnet = LinkParser.parse("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567")[0]
        val yt = LinkParser.parse("https://youtu.be/dQw4w9WgXcQ")[0]
        val mega = LinkParser.parse("https://mega.nz/file/abc")[0]
        assertEquals(null, m.defaultRoute(magnet))
        assertEquals(null, m.defaultRoute(yt))
        assertEquals(Route.DIRECT, m.defaultRoute(mega))
        m.updateSettings { it.copy(realdebridToken = "t") }
        assertEquals(Route.REALDEBRID, m.defaultRoute(magnet))
        assertEquals(Route.REALDEBRID, m.defaultRoute(mega))
        m.start()
        val added = m.add(listOf(AddRequest(yt)))
        assertEquals(Status.FAILED, added[0].status)
        m.close()
    }

    @Test
    fun mediaGoesThroughTheEngine() = runBlocking {
        var seen: DownloadItem? = null
        val engine = object : MediaEngine {
            override suspend fun info(url: String, playlist: Boolean) = MediaInfo("Title", "Chan", null, 60, "YouTube", false, null)
            override suspend fun download(item: DownloadItem, onProgress: (MediaProgress) -> Unit): List<MediaFile> {
                seen = item
                onProgress(MediaProgress(0.5, 1000, 3, 2000, "Merging audio & video"))
                delay(200)
                if (item.mediaFormat == "mp3") throw RuntimeException("ERROR: [youtube] abc: Private video")
                return listOf(MediaFile("ref://1", "Title.mp4", 2000))
            }
        }
        val m = manager(settings = Settings(ytVideoQuality = "720"), media = engine)
        m.start()
        val yt = LinkParser.parse("https://youtu.be/dQw4w9WgXcQ")[0]
        val item = m.add(listOf(AddRequest(yt, thumbnail = "https://img/x.jpg")))[0]
        assertEquals(Route.YTDLP, item.via)
        assertEquals("mp4", item.mediaFormat)
        assertEquals("720", item.mediaQuality)
        m.waitFor("progress") { it[0].remoteState == "Merging audio & video" }
        assertEquals(0.5, m.itemsFlow.value[0].progress)
        m.waitFor("done") { it[0].status == Status.COMPLETED }
        val done = m.itemsFlow.value[0]
        assertEquals("Title.mp4", done.name)
        assertEquals("ref://1", done.storeRef)
        assertEquals("https://img/x.jpg", seen?.thumbnail)
        m.add(listOf(AddRequest(yt, mediaFormat = "mp3", mediaQuality = "320")))
        m.waitFor("failure") { it.any { i -> i.status == Status.FAILED } }
        assertEquals("This video is private.", m.itemsFlow.value.first { it.status == Status.FAILED }.error)
        val clip = m.add(listOf(AddRequest(yt.copy(name = "Song"), mediaFormat = "mp3", clipStart = 30.0, clipEnd = 45.0)))[0]
        assertEquals("Song (0:30–0:45)", clip.name)
        assertEquals(30.0, clip.clipStart)
        assertEquals(45.0, clip.clipEnd)
        val bad = m.add(listOf(AddRequest(yt.copy(name = "Song"), mediaFormat = "mp3", clipStart = 45.0, clipEnd = 30.0)))[0]
        assertEquals("Song", bad.name)
        assertEquals(null, bad.clipStart)
        m.close()
    }

    @Test
    fun clearMediaHistoryDropsFinishedMediaButKeepsFilesAndOtherDownloads() = runBlocking {
        val deleted = mutableListOf<String>()
        val local = LocalFileStore(File(tmp, "dl"))
        val spy = object : FileStore by local {
            override fun delete(ref: String) { deleted.add(ref); local.delete(ref) }
        }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = object : MediaEngine {
            override suspend fun info(url: String, playlist: Boolean) = MediaInfo("T", "C", null, 60, "YouTube", false, null)
            override suspend fun download(item: DownloadItem, onProgress: (MediaProgress) -> Unit): List<MediaFile> {
                if (item.name == "slow") gate.await()
                if (item.name == "bad") throw RuntimeException("ERROR: Private video")
                return listOf(MediaFile("ref://${item.name}", "${item.name}.mp4", 10))
            }
        }
        val m = DownloadManager(
            client = client, store = spy, stateFile = File(tmp, "state.json"),
            hosters = HosterRegistry(client, null, tbUrl = server.url("/x").toString(), rdUrl = server.url("/x").toString(), rdDomainsUrl = server.url("/x").toString()),
            initialSettings = Settings(maxActive = 5), providerFactory = { _, _ -> error("no") }, tickMs = 50, mediaEngine = engine,
        )
        m.start()
        val yt = LinkParser.parse("https://youtu.be/dQw4w9WgXcQ")[0]
        m.add(listOf(AddRequest(yt.copy(name = "done")), AddRequest(yt.copy(name = "bad")), AddRequest(yt.copy(name = "slow"))))
        val file = m.add(listOf(AddRequest(LinkParser.parse(server.url("/f.bin").toString())[0])))[0]
        m.waitFor("media settled") { l -> l.any { it.name == "done.mp4" && it.status == Status.COMPLETED } && l.any { it.status == Status.FAILED } }
        m.waitFor("file done") { l -> l.find { it.id == file.id }?.status == Status.COMPLETED }
        assertEquals(2, m.clearMediaHistory())
        val left = m.itemsFlow.value
        assertEquals(setOf("slow", file.name), left.map { it.name }.toSet(), "running media and other downloads stay")
        assertTrue(deleted.isEmpty(), "clearing history never deletes files")
        gate.complete(Unit)
        m.close()
    }

    @Test
    fun removingMediaCleansUpAndUndoBringsItBack() = runBlocking {
        val discarded = mutableListOf<String>()
        val engine = object : MediaEngine {
            override suspend fun info(url: String, playlist: Boolean) = MediaInfo("Title", null, null, 60, "YouTube", false, null)
            override suspend fun download(item: DownloadItem, onProgress: (MediaProgress) -> Unit): List<MediaFile> {
                if (item.name == "stuck") delay(60_000)
                return listOf(MediaFile("ref://1", "Title.mp4", 2000))
            }
            override fun discard(id: String) { discarded += id }
        }
        val m = manager(media = engine)
        m.start()
        val yt = LinkParser.parse("https://youtu.be/dQw4w9WgXcQ")[0]
        val stuck = m.add(listOf(AddRequest(yt.copy(name = "stuck"))))[0]
        m.remove(stuck.id, false)
        assertEquals(listOf(stuck.id), discarded)
        assertEquals(0, m.itemsFlow.value.size)
        val done = m.add(listOf(AddRequest(yt.copy(name = "done"))))[0]
        m.waitFor("done") { it.firstOrNull()?.status == Status.COMPLETED }
        val finished = m.itemsFlow.value[0]
        m.remove(done.id, false)
        assertEquals(listOf(stuck.id), discarded)
        m.restore(finished)
        assertEquals(yt.source, m.itemsFlow.value.single().source)
        assertEquals(Status.COMPLETED, m.itemsFlow.value.single().status)
        m.close()
    }

    @Test
    fun mediaErrorsAndProgressLines() {
        assertEquals("That quality isn't available for this video.", MediaFormats.friendlyError("ERROR: [youtube] x: Requested format is not available"))
        assertEquals("Something odd", MediaFormats.friendlyError("WARNING: a\nERROR: [generic] id: Something odd"))
        val line = "[download]  45.3% of ~ 120.00MiB at  2.50MiB/s ETA 00:30"
        assertEquals((2.5 * 1024 * 1024).toLong(), MediaFormats.speedOf(line))
        assertEquals((120.0 * 1024 * 1024).toLong(), MediaFormats.totalOf(line))
        assertEquals("Merging audio & video", MediaFormats.stageOf("[Merger] Merging formats into \"a.mp4\""))
        assertEquals("Converting to MP3", MediaFormats.stageOf("[ExtractAudio] Destination: a.mp3"))
        assertEquals("Item 3 of 12", MediaFormats.itemOf("[download] Downloading item 3 of 12"))
    }
    @Test
    fun damagedStateIsKeptAndSaveFailuresDontCrash() = runBlocking {
        val state = File(tmp, "state.json")
        state.writeText("""{"items":[{"id":"x" """) // cut off mid-write
        val m = manager()
        m.start()
        assertTrue(m.corruptStateKept)
        assertTrue(File(tmp, "state.json.corrupt").readText().startsWith("""{"items""""))
        m.close()
        // Make every save fail: the state file's path is now a non-empty directory.
        state.delete()
        File(state, "block").apply { parentFile.mkdirs(); writeText("x") }
        val m2 = manager()
        m2.start()
        m2.add(listOf(AddRequest(link("/missing"))))
        m2.waitFor("the failed save to be recorded", 5_000) { m2.saveError != null }
        // The manager is still alive: it keeps scheduling and publishing.
        m2.add(listOf(AddRequest(link("/missing"))))
        m2.waitFor("two items", 5_000) { it.size == 2 }
        m2.close() // must not throw either
    }
}

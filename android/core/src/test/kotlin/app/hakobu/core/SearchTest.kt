package app.hakobu.core

import app.hakobu.core.search.PluginSearchEngine
import app.hakobu.core.search.PluginStore
import app.hakobu.core.search.SearchOutcome
import app.hakobu.core.search.SearchPlugin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Search plugins in Unchained's format, against a made-up site. */
class SearchTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val tmp: File = Files.createTempDirectory("hakobu-search").toFile()

    @AfterTest
    fun tearDown() {
        server.shutdown()
        tmp.deleteRecursively()
    }

    private val tablePage = """
        <html><body><table class="results"><thead><tr><th>Name</th></tr></thead>
        <tr><td><a href="/view/1" title="Some Show S01 1080p">x</a></td><td><a href="magnet:?xt=urn:btih:ABCDEF0123456789ABCDEF0123456789ABCDEF01&amp;dn=Some+Show">m</a></td>
            <td>1.5 GiB</td><td>120</td><td>4</td></tr>
        <tr><td><a href="/view/2" title="Other &amp; Thing">x</a></td><td><a href="/download/2.torrent">t</a></td>
            <td>700 MiB</td><td>9</td><td>1</td></tr>
        <tr><td>broken row without links</td></tr>
        </table></body></html>
    """.trimIndent()

    private fun plugin(base: String, layout: String, version: String = "1.0") = """
        {
          "engine_version": 2.5, "version": $version, "url": "$base", "name": "Test site",
          "supported_categories": {"all": "0", "tv": "4"},
          "search": {"category": "${'$'}{url}/search?q=${'$'}{query}&c=${'$'}{category}&p=${'$'}{page}", "no_category": "${'$'}{url}/search?q=${'$'}{query}&p=${'$'}{page}", "page_start": 1},
          "download": {
            $layout,
            "regexes": {
              "name": {"regexps": [{"regex": "title=\"([^\"]+)", "group": 1, "slug_type": "complete"}]},
              "magnet": {"regex_use": "all", "regexps": [{"regex": "href=\"(magnet:\\?xt=urn:btih:[^\"]+)", "group": 1}]},
              "torrents": {"regexps": [{"regex": "(/download/\\d+\\.torrent)", "group": 1, "slug_type": "append_url"}]},
              "size": {"regexps": [{"regex": "([\\w\\s.]+)", "group": 1}]},
              "seeders": {"regexps": [{"regex": "(\\d+)", "group": 1}]},
              "leechers": {"regexps": [{"regex": "(\\d+)", "group": 1}]},
              "details": {"regexps": [{"regex": "href=\"(/view/\\d+)\"", "group": 1, "slug_type": "append_url"}]},
            },
          },
        }
    """.trimIndent()

    private val tableLayout = """"table_direct": {"class": "results", "columns": {"name_column": 0, "magnet_column": 1, "torrent_column": 1, "size_column": 2, "seeders_column": 3, "leechers_column": 4, "details_column": 0}}"""

    @Test
    fun tableSearchReadsNamesMagnetsTorrentsAndNumbers() = runBlocking {
        val paths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths.add(request.path!!)
                return MockResponse().setBody(tablePage)
            }
        }
        server.start()
        val base = server.url("").toString().trimEnd('/')
        val p = SearchPlugin.parse(plugin(base, tableLayout))
        val out = PluginSearchEngine(client).search(p, "some show", category = "tv")
        assertIs<SearchOutcome.Ok>(out)
        assertEquals("/search?q=some+show&c=4&p=1", paths.single())
        val (a, b) = out.results
        assertEquals("Some Show S01 1080p", a.name)
        assertEquals("magnet:?xt=urn:btih:abcdef0123456789abcdef0123456789abcdef01&amp;dn=Some+Show".replace("&amp;", "&"), a.magnets.single())
        assertEquals("abcdef0123456789abcdef0123456789abcdef01", a.infoHash)
        assertEquals(120, a.seeders)
        assertEquals(4, a.leechers)
        assertEquals((1.5 * 1024 * 1024 * 1024).toLong(), a.bytes)
        assertEquals("$base/view/1", a.details)
        assertEquals("Other & Thing", b.name)
        assertEquals(listOf("$base/download/2.torrent"), b.torrents)
        assertEquals(2, out.results.size)
    }

    @Test
    fun detailPagesAreOpenedForIndirectSites() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.startsWith("/search") -> MockResponse().setBody("""<a href="/view/7">one</a> <a href="/view/8">two</a>""")
                request.path == "/view/7" -> MockResponse().setBody("""<h1 title="Seven">x</h1> <a href="magnet:?xt=urn:btih:7777777777777777777777777777777777777777">m</a>""")
                else -> MockResponse().setBody("""<h1 title="Eight">no links here</h1>""")
            }
        }
        server.start()
        val base = server.url("").toString().trimEnd('/')
        val p = SearchPlugin.parse(plugin(base, """"internal": {"link": {"regexps": [{"regex": "href=\"(/view/\\d+)\"", "group": 1, "slug_type": "append_url"}]}}"""))
        val out = PluginSearchEngine(client).search(p, "x")
        assertIs<SearchOutcome.Ok>(out)
        assertEquals(listOf("Seven"), out.results.map { it.name })
    }

    @Test
    fun botChecksAreReportedNotBypassed() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setResponseCode(403).setHeader("Server", "cloudflare").setBody("<title>Just a moment...</title>")
        }
        server.start()
        val base = server.url("").toString().trimEnd('/')
        val out = PluginSearchEngine(client).search(SearchPlugin.parse(plugin(base, tableLayout)), "x")
        assertIs<SearchOutcome.Blocked>(out)
        assertTrue(out.url.startsWith("$base/search"))
    }

    @Test
    fun repositoriesInstallCompatiblePluginsOnly() = runBlocking {
        lateinit var base: String
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/repo.json" -> MockResponse().setBody(
                    """{"repository_version": 1.0, "name": "R", "plugins": [
                        {"id": "site", "versions": [{"plugin": 1.0, "engine": 2.0, "link": "$base/site_v1.unchained"}, {"plugin": 2.0, "engine": 2.5, "link": "$base/site_v2.unchained"}]},
                        {"id": "future", "versions": [{"plugin": 1.0, "engine": 3.0, "link": "$base/future.unchained"}]}
                    ]}"""
                )
                "/site_v2.unchained" -> MockResponse().setBody(plugin(base, tableLayout, version = "2.0"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        base = server.url("").toString().trimEnd('/')
        val store = PluginStore(File(tmp, "plugins"), client)
        assertEquals(1, store.addRepository("$base/repo.json"))
        assertEquals(listOf("site"), store.plugins.value.map { it.id })
        assertEquals(0, store.updateAll(), "nothing newer to fetch")
        store.setEnabled("site", false)
        assertEquals(false, PluginStore(File(tmp, "plugins"), client).plugins.value.single().enabled)
        store.removeRepository("$base/repo.json")
        assertTrue(store.plugins.value.isEmpty())
    }

    @Test
    fun sizes() {
        assertEquals(1536L * 1024 * 1024, PluginSearchEngine.parseSize("1.5 GiB"))
        assertEquals(700L * 1024 * 1024, PluginSearchEngine.parseSize("700 MB"))
        assertEquals(null, PluginSearchEngine.parseSize("n/a"))
    }

    @Test
    fun setupFileCarriesPluginsRepositoriesAndPreferencesAndKeysOnlyWhenAsked() {
        val a = PluginStore(File(tmp, "a"), client)
        val id = a.installText(plugin("https://site.example", tableLayout), repository = "https://repo.example/repo.json")
        a.setEnabled(id, false)
        val settings = Settings(maxActive = 5, torboxKey = "tb-secret", realdebridToken = "rd-secret", tmdbKey = "tm", askLocation = false, defaultLocation = "content://tree/x", ytFormat = "mp3")

        val noKeys = SetupFile.export(settings, a, includeKeys = false, app = "0.7.1")
        assertTrue("tb-secret" !in noKeys && "rd-secret" !in noKeys && "content://tree/x" !in noKeys, "keys and device folders stay out")

        val b = PluginStore(File(tmp, "b"), client)
        val mine = Settings(torboxKey = "mine", defaultLocation = "content://tree/mine")
        val r = SetupFile.import(noKeys, mine, b)
        assertEquals(1, r.plugins)
        assertEquals(false, r.keys)
        assertEquals(5, r.settings.maxActive)
        assertEquals("mp3", r.settings.ytFormat)
        assertEquals("mine", r.settings.torboxKey, "a file without keys keeps this device's keys")
        assertEquals("content://tree/mine", r.settings.defaultLocation)
        assertEquals(listOf("https://repo.example/repo.json"), b.repositories)
        assertEquals(listOf(false), b.plugins.value.map { it.enabled })
        assertEquals("https://repo.example/repo.json", b.plugins.value.single().repository)

        val withKeys = SetupFile.import(SetupFile.export(settings, a, includeKeys = true, app = "0.7.1"), mine, PluginStore(File(tmp, "c"), client))
        assertEquals(true, withKeys.keys)
        assertEquals(listOf("tb-secret", "rd-secret", "tm"), listOf(withKeys.settings.torboxKey, withKeys.settings.realdebridToken, withKeys.settings.tmdbKey))

        assertFailsWith<java.io.IOException> { SetupFile.import("{\"hello\": 1}", mine, b) }
    }
}

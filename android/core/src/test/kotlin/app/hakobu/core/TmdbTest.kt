package app.hakobu.core

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TmdbTest {
    @Test
    fun showLookupFixesTitleAndYearAndSendsTheKey() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"results":[{"id":136315,"name":"The Bear","first_air_date":"2022-06-23"}]}"""))
        server.start()
        val tmdb = Tmdb(OkHttpClient(), "abc", server.url("/3/").toString())
        val fixed = tmdb.improve(ScrapeGuess(MediaKind.SHOW, "the bear", null))
        assertEquals("The Bear", fixed.title)
        assertEquals(2022, fixed.year)
        val req = server.takeRequest()
        assertEquals("/3/search/tv", req.requestUrl!!.encodedPath)
        assertEquals("the bear", req.requestUrl!!.queryParameter("query"))
        assertEquals("abc", req.requestUrl!!.queryParameter("api_key"))
        server.shutdown()
    }

    @Test
    fun movieLookupUsesTheYearAndALongKeyAsBearerToken() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"results":[{"id":1,"title":"Dune: Part Two","release_date":"2024-02-27"}]}"""))
        server.start()
        val token = "eyJ" + "a".repeat(60) + ".b.c"
        val fixed = Tmdb(OkHttpClient(), token, server.url("/3/").toString()).improve(ScrapeGuess(MediaKind.MOVIE, "Dune Part Two", 2024))
        assertEquals("Dune: Part Two", fixed.title)
        val req = server.takeRequest()
        assertEquals("/3/search/movie", req.requestUrl!!.encodedPath)
        assertEquals("2024", req.requestUrl!!.queryParameter("year"))
        assertEquals("Bearer $token", req.getHeader("Authorization"))
        assertNull(req.requestUrl!!.queryParameter("api_key"))
        server.shutdown()
    }

    @Test
    fun noMatchOrErrorKeepsTheGuess() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()
        val tmdb = Tmdb(OkHttpClient(), "abc", server.url("/3/").toString())
        val g = ScrapeGuess(MediaKind.MOVIE, "Home Video", null, ambiguous = true)
        assertEquals(g, tmdb.improve(g))
        assertEquals(g, tmdb.improve(g))
        server.shutdown()
    }
}

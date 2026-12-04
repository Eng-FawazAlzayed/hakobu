package app.hakobu.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Optional title check against The Movie Database, so the library name matches what Plex and Jellyfin
 * look up. Takes a v3 API key or a v4 read access token. Any failure keeps the guess as it was.
 */
class Tmdb(private val client: OkHttpClient, private val key: String, private val baseUrl: String = "https://api.themoviedb.org/3/") {
    private val json = Json { ignoreUnknownKeys = true }
    private val bearer get() = key.length > 40 && key.count { it == '.' } >= 2

    suspend fun improve(guess: ScrapeGuess): ScrapeGuess = withContext(Dispatchers.IO) {
        runCatching {
            val movie = guess.kind == MediaKind.MOVIE
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegments(if (movie) "search/movie" else "search/tv")
                .addQueryParameter("query", guess.title)
                .apply {
                    if (guess.year != null) addQueryParameter(if (movie) "year" else "first_air_date_year", guess.year.toString())
                    if (!bearer) addQueryParameter("api_key", key)
                }
                .build()
            val req = Request.Builder().url(url).apply { if (bearer) header("Authorization", "Bearer $key") }.build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@runCatching guess
                val first = json.parseToJsonElement(r.body!!.string()).jsonObject["results"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?: return@runCatching guess
                val title = first[if (movie) "title" else "name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching guess
                val year = first[if (movie) "release_date" else "first_air_date"]?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull()
                guess.copy(title = title, year = year ?: guess.year, ambiguous = guess.ambiguous && guess.season != null, reason = if (guess.season != null) guess.reason else null)
            }
        }.getOrDefault(guess)
    }
}

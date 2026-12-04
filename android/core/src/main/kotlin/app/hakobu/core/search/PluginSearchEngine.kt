package app.hakobu.core.search

import app.hakobu.core.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements

/*
 * Runs a search with an Unchained-format plugin: fetch the site's search page and pull results out with the
 * plugin's tables and regexes. Port of Unchained's Parser.kt (https://github.com/LivingWithHippos/unchained-android,
 * GPL-3.0) by LivingWithHippos and contributors, reworked for coroutines and without Android dependencies.
 *
 * Sites behind a bot check (Cloudflare and the like) are reported as [SearchOutcome.Blocked]: Hakobu doesn't try
 * to get around them, the app offers to open the page in the browser instead.
 */

sealed interface SearchOutcome {
    val plugin: SearchPlugin

    data class Ok(override val plugin: SearchPlugin, val results: List<SearchResult>) : SearchOutcome
    data class Blocked(override val plugin: SearchPlugin, val url: String) : SearchOutcome
    data class Failed(override val plugin: SearchPlugin, val message: String) : SearchOutcome
}

class PluginSearchEngine(private val client: OkHttpClient, private val maxDetailPages: Int = 25) {

    private class Page(val code: Int, val body: String, val blocked: Boolean)

    suspend fun search(plugin: SearchPlugin, query: String, category: String? = null, page: Int? = null): SearchOutcome {
        if (!plugin.compatible) return SearchOutcome.Failed(plugin, "Made for a newer search engine (${plugin.engineVersion})")
        if (query.isBlank()) return SearchOutcome.Ok(plugin, emptyList())
        val cat = category?.takeIf { it != "all" }?.let { plugin.categories[it] }
        val template = if (cat != null && plugin.search.category != null) plugin.search.category else plugin.search.noCategory
        val url = searchUrl(template, plugin, query, cat, page ?: plugin.search.pageStart ?: 1)
        val res = try {
            fetch(url)
        } catch (e: Exception) {
            return SearchOutcome.Failed(plugin, e.message ?: e.javaClass.simpleName)
        }
        if (res.blocked) return SearchOutcome.Blocked(plugin, url)
        if (res.code !in 200..299) return SearchOutcome.Failed(plugin, "The site answered ${res.code}")
        if (res.body.isBlank()) return SearchOutcome.Failed(plugin, "The site sent an empty page")
        val d = plugin.download
        return try {
            val results = when {
                d.internal != null -> detailPages(plugin, parseList(d.internal.link, res.body, plugin.url))
                d.direct != null -> parseDirect(d.direct, d.regexes, res.body, plugin)
                d.tableDirect != null -> parseTable(d.tableDirect, d.regexes, res.body, plugin)
                d.tableIndirect != null -> detailPages(plugin, parseIndirectTable(d.tableIndirect, d.regexes, res.body, plugin.url))
                else -> return SearchOutcome.Failed(plugin, "This plugin uses a layout Hakobu doesn't know")
            }
            SearchOutcome.Ok(plugin, results.filter { it.magnets.isNotEmpty() || it.torrents.isNotEmpty() || it.hosting.isNotEmpty() })
        } catch (e: Exception) {
            SearchOutcome.Failed(plugin, "Couldn't read the results: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---------- fetching ----------

    private suspend fun fetch(url: String): Page = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", BROWSER_UA).header("Accept-Language", "en-US,en;q=0.8").build()
        client.newCall(req).await().use { r ->
            val body = r.body?.string().orEmpty()
            val cfChallenge = r.header("cf-mitigated") != null ||
                (r.code in setOf(403, 429, 503) && (r.header("Server").orEmpty().contains("cloudflare", true) || body.contains("challenge-platform") || body.contains("Just a moment")))
            Page(r.code, body, cfChallenge || r.code == 403)
        }
    }

    /** Sites that list results that only link to a page with the real links: open those pages, a few at a time. */
    private suspend fun detailPages(plugin: SearchPlugin, links: List<String>): List<SearchResult> = coroutineScope {
        val gate = Semaphore(4)
        links.distinct().take(maxDetailPages).map { link ->
            async {
                gate.withPermit {
                    runCatching { fetch(link) }.getOrNull()
                        ?.takeIf { it.code in 200..299 && it.body.isNotBlank() }
                        ?.let { parseInnerPage(plugin.download.regexes, it.body, link, plugin) }
                }
            }
        }.awaitAll().filterNotNull()
    }

    // ---------- layouts ----------

    private fun parseInnerPage(rx: PluginRegexes, source: String, link: String, plugin: SearchPlugin): SearchResult? {
        val base = plugin.url
        val name = rx.name.regexps.firstNotNullOfOrNull { r -> cleanName(single(r, source, base) ?: "").takeIf { it.isNotBlank() } } ?: return null
        val magnets = parseList(rx.magnet, removeWebFormatting(source), base).map { it.lowercaseMagnetHash() }
        val torrents = parseList(rx.torrents, source, base)
        val hosting = parseList(rx.hosting, source, base)
        val size = rx.size?.regexps?.firstNotNullOfOrNull { single(it, source, base)?.takeIf(String::isNotBlank) }
        return SearchResult(
            name = name,
            source = plugin.name,
            details = link,
            seeders = rx.seeders?.regexps?.firstNotNullOfOrNull { single(it, source, base)?.toIntOrNullLoose() },
            leechers = rx.leechers?.regexps?.firstNotNullOfOrNull { single(it, source, base)?.toIntOrNullLoose() },
            size = size?.let(::cleanScrapingResult),
            bytes = parseSize(size),
            added = rx.dateAdded?.regexps?.firstNotNullOfOrNull { single(it, source, base)?.takeIf(String::isNotBlank) }?.let(::cleanScrapingResult),
            magnets = magnets,
            torrents = torrents,
            hosting = hosting,
        )
    }

    private fun findTable(doc: Document, t: TableParser): Element? = when {
        t.idName != null -> doc.getElementById(t.idName)
        t.className != null -> doc.getElementsByClass(t.className).firstOrNull()
        t.index != null -> doc.getElementsByTag("table").getOrNull(t.index)
        else -> doc.getElementsByTag("table").firstOrNull()
    }

    private fun parseIndirectTable(t: TableParser, rx: PluginRegexes, source: String, base: String): List<String> {
        val table = findTable(Jsoup.parse(source), t) ?: return emptyList()
        val col = t.columns.details ?: return emptyList()
        val out = mutableListOf<String>()
        for (row in rowsOf(table)) {
            val cell = row.select("td").getOrNull(col) ?: continue
            single(rx.details, cell.html(), base)?.let { out.add(it) }
        }
        return out
    }

    private fun rowsOf(table: Element): List<Element> {
        val rows = table.select("tr")
        val skip = if (table.select("thead").isNotEmpty()) 1 else 0
        return rows.drop(skip)
    }

    private fun parseTable(t: TableParser, rx: PluginRegexes, source: String, plugin: SearchPlugin): List<SearchResult> {
        val base = plugin.url
        val table = findTable(Jsoup.parse(source), t) ?: return emptyList()
        val c = t.columns
        val out = mutableListOf<SearchResult>()
        for (row in rowsOf(table)) {
            val cells = row.select("td")
            fun cell(i: Int?) = i?.let { cells.getOrNull(it)?.html() }
            val name = cell(c.name)?.let { cleanName(single(rx.name, it, base) ?: "") }?.takeIf { it.isNotBlank() } ?: continue
            val magnets = cell(c.magnet)?.let { parseList(rx.magnet, removeWebFormatting(it), base).map { m -> m.lowercaseMagnetHash() } }.orEmpty()
            val torrents = cell(c.torrent)?.let { parseList(rx.torrents, it, base) }.orEmpty()
            val hosting = cell(c.hosting)?.let { parseList(rx.hosting, it, base) }.orEmpty()
            if (magnets.isEmpty() && torrents.isEmpty()) continue
            val size = cell(c.size)?.let { single(rx.size, it, base) }
            out.add(
                SearchResult(
                    name = name,
                    source = plugin.name,
                    details = cell(c.details)?.let { single(rx.details, it, base) },
                    seeders = cell(c.seeders)?.let { single(rx.seeders, it, base) }?.toIntOrNullLoose(),
                    leechers = cell(c.leechers)?.let { single(rx.leechers, it, base) }?.toIntOrNullLoose(),
                    size = size?.let(::cleanScrapingResult),
                    bytes = parseSize(size),
                    added = cell(c.addedDate)?.let { single(rx.dateAdded, it, base) }?.let(::cleanScrapingResult),
                    magnets = magnets,
                    torrents = torrents,
                    hosting = hosting,
                )
            )
        }
        return out
    }

    private fun parseDirect(p: DirectParser, rx: PluginRegexes, source: String, plugin: SearchPlugin): List<SearchResult> {
        if (p.entryClass == null && p.entryTag == null) return emptyList()
        val base = plugin.url
        val doc = Jsoup.parse(source)
        val container = when {
            p.className != null -> doc.getElementsByClass(p.className).firstOrNull()
            p.idName != null -> doc.getElementById(p.idName)
            else -> null
        }
        val root: Element = container ?: doc
        val entries: Elements = if (p.entryClass != null) root.getElementsByClass(p.entryClass) else root.getElementsByTag(p.entryTag!!)
        return entries.mapNotNull { e ->
            val html = e.html()
            val name = single(rx.name, html, base, clean = true)?.let(::cleanName)
            val magnets = parseList(rx.magnet, html, base).map { removeWebFormatting(it).lowercaseMagnetHash() }
            val torrents = parseList(rx.torrents, html, base)
            val hosting = parseList(rx.hosting, html, base)
            if (name.isNullOrBlank() || (magnets.isEmpty() && torrents.isEmpty() && hosting.isEmpty())) return@mapNotNull null
            val size = single(rx.size, html, base, clean = true)
            SearchResult(
                name = name,
                source = plugin.name,
                details = single(rx.details, html, base),
                seeders = single(rx.seeders, html, base)?.toIntOrNullLoose(),
                leechers = single(rx.leechers, html, base)?.toIntOrNullLoose(),
                size = size,
                bytes = parseSize(size),
                added = single(rx.dateAdded, html, base, clean = true),
                magnets = magnets,
                torrents = torrents,
                hosting = hosting,
            )
        }
    }

    // ---------- regex helpers (same rules as Unchained) ----------

    private fun slug(r: CustomRegex, match: String, base: String): String = when (r.slugType) {
        "append_url" -> join(base, match)
        "append_other" -> join(r.other.orEmpty(), match)
        else -> match
    }

    private fun join(a: String, b: String) = if (a.endsWith("/") && b.startsWith("/")) a.removeSuffix("/") + b else a + b

    private fun single(r: CustomRegex, source: String, base: String): String? {
        val m = Regex(r.regex, RegexOption.DOT_MATCHES_ALL).find(source)?.groupValues?.getOrNull(r.group) ?: return null
        return slug(r, m, base)
    }

    private fun single(g: RegexGroup?, source: String, base: String, clean: Boolean = false): String? {
        g ?: return null
        var last: String? = null
        for (r in g.regexps) {
            val v = single(r, source, base) ?: continue
            last = v
            if (v.isNotBlank()) return if (clean) cleanScrapingResult(v) else v
        }
        return last
    }

    private fun parseList(g: RegexGroup?, source: String, base: String): List<String> {
        if (g == null) return emptyList()
        val out = LinkedHashSet<String>()
        for (r in g.regexps) {
            Regex(r.regex).findAll(source).forEach { m ->
                val v = m.groupValues.getOrNull(r.group).orEmpty()
                if (v.isNotBlank()) out.add(slug(r, v, base))
            }
            if (g.use == "single" && out.isNotEmpty()) break
        }
        return out.toList()
    }

    companion object {
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

        fun searchUrl(template: String, plugin: SearchPlugin, query: String, category: String?, page: Int): String {
            val q = query.trim().replace(Regex("\\s+"), "+").replace("%", "%25").replace("&", "%26").replace("#", "%23")
            var u = template.replace("\${url}", plugin.url).replace("\${query}", q).replace("\${page}", page.toString())
            if (category != null) u = u.replace("\${category}", category)
            return u.replace("\${sorting}", "").replace("\${order}", "")
        }

        fun cleanName(name: String): String =
            Jsoup.parse(name).text().replace(Regex("\\s+"), " ").replace(Regex("<[^>]+>"), "").trim()

        fun removeWebFormatting(s: String) = s.replace("%3A", ":").replace("%3F", "?").replace("&#x3D;", "=").replace("%3D", "=")
            .replace("%26", "&").replace("&amp;", "&").replace("&nbsp;", " ").replace("%2B", "+").replace("%25", "%")

        fun cleanScrapingResult(s: String) = removeWebFormatting(s.replace(Regex("<b\\s[^>]+>"), "").replace("</b>", ""))
            .replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()

        private val SIZE = Regex("""(\d+(?:[.,]\d+)?)\s*([KMGT]?)i?B""", RegexOption.IGNORE_CASE)

        /** "1.4 GiB", "700 MB", "12.5 GB" -> bytes. */
        fun parseSize(raw: String?): Long? {
            val m = SIZE.find(cleanScrapingResult(raw ?: return null)) ?: return null
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val mult = when (m.groupValues[2].uppercase()) {
                "K" -> 1024.0
                "M" -> 1024.0 * 1024
                "G" -> 1024.0 * 1024 * 1024
                "T" -> 1024.0 * 1024 * 1024 * 1024
                else -> 1.0
            }
            return (n * mult).toLong()
        }

        private fun String.toIntOrNullLoose(): Int? = filter { it.isDigit() }.takeIf { it.isNotEmpty() }?.take(9)?.toIntOrNull()

        /** Unchained lowercases magnets so duplicates collapse; only the hash part needs it, so keep names readable. */
        private fun String.lowercaseMagnetHash(): String =
            replace(Regex("(xt=urn:btih:)([A-Za-z0-9]+)")) { it.groupValues[1] + it.groupValues[2].lowercase() }
    }
}

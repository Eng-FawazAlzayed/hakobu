package app.hakobu.core

import kotlinx.serialization.Serializable

/** A finished file in the download store. [folder] is relative to the download root (or the chosen location). */
@Serializable
data class SavedFile(val ref: String, val folder: String, val name: String, val size: Long? = null)

enum class MediaKind { MOVIE, SHOW }

/**
 * What the renamer thinks a download is. [season] is only used for absolute episode numbers (anime "- 05"),
 * which have no season of their own. [ambiguous] means the user should check the guess before renaming.
 */
data class ScrapeGuess(
    val kind: MediaKind,
    val title: String,
    val year: Int?,
    val season: Int? = null,
    val ambiguous: Boolean = false,
    val reason: String? = null,
) {
    val display: String get() = MediaNamer.display(title, year)
}

data class RenameStep(val file: SavedFile, val folder: String, val name: String)

/** [root] is the new top folder; [unmatched] are files the renamer leaves where they are. */
data class ScrapePlan(val root: String, val steps: List<RenameStep>, val unmatched: List<SavedFile>)

/**
 * Renames downloads the way Plex, Jellyfin, Emby and Kodi expect:
 * `Movie (Year)/Movie (Year).ext` and `Show (Year)/Season 01/Show (Year) - S01E05.ext`.
 */
object MediaNamer {
    private val VIDEO = setOf("mkv", "mp4", "avi", "m4v", "mov", "wmv", "ts", "m2ts", "webm", "mpg", "mpeg", "flv", "ogv", "3gp")
    private val SUBS = setOf("srt", "ass", "ssa", "sub", "idx", "vtt", "sup", "smi")

    private val SXXEYY = Regex("""(?i)(?<![a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})(?:[ ._-]?-?[ ._-]?e(\d{1,3}))?(?![0-9])""")
    private val NXNN = Regex("""(?i)(?<![a-z0-9])(\d{1,2})x(\d{2,3})(?![0-9a-z])""")
    private val SEASON_ONLY = Regex("""(?i)(?<![a-z0-9])(?:s(\d{1,2})(?![0-9a-z])|season[ ._-]?(\d{1,2}))""")
    private val ABSOLUTE = Regex("""\s-\s(\d{1,4})(?:v\d)?(?=\s|$)""")
    private val QUALITY = Regex(
        """(?i)(?<![a-z0-9])(2160p|1080p|1080i|720p|576p|480p|4k|uhd|blu-?ray|bdrip|brrip|bdremux|web-?dl|webrip|web|hdtv|hdrip|dvdrip|dvd|remux|x264|x265|h[ .]?264|h[ .]?265|hevc|avc|10bit|hdr10?|dv|proper|repack|complete|multi|dual[ .-]?audio|extended|unrated|imax|internal|limited|ddp?5[ .]1|aac|ac3|dts|atmos)(?![a-z0-9])""",
    )
    private val YEAR = Regex("""(?<![0-9])(19\d{2}|20\d{2})(?![0-9])""")
    private val SAMPLE = Regex("""(?i)(?<![a-z])sample(?![a-z])""")
    private val PART = Regex("""(?i)(?<![a-z])(?:cd|disc|disk|part|pt)[ ._-]?(\d{1,2})(?![0-9])""")
    private val FLAGS = setOf("forced", "sdh", "cc", "default", "hi")
    private val LANG_CODES = setOf(
        "en", "eng", "es", "spa", "fr", "fre", "fra", "de", "ger", "deu", "it", "ita", "pt", "por", "ru", "rus", "ja", "jpn",
        "zh", "chi", "zho", "ko", "kor", "ar", "ara", "nl", "dut", "nld", "sv", "swe", "no", "nor", "da", "dan", "fi", "fin",
        "pl", "pol", "tr", "tur", "el", "gre", "ell", "he", "heb", "hi", "hin", "id", "ind", "th", "tha", "vi", "vie", "cs",
        "cze", "ces", "hu", "hun", "ro", "rum", "ron", "uk", "ukr", "ms", "may", "msa", "fa", "per", "fas", "ur", "urd",
        "bn", "ben", "ta", "tam", "pt-br", "zh-cn", "zh-tw",
    )
    private val LANG_NAMES = setOf(
        "english", "spanish", "french", "german", "italian", "portuguese", "russian", "japanese", "chinese", "korean",
        "arabic", "dutch", "swedish", "norwegian", "danish", "finnish", "polish", "turkish", "greek", "hebrew", "hindi",
        "indonesian", "thai", "vietnamese", "czech", "hungarian", "romanian", "ukrainian", "malay", "persian", "urdu",
        "bengali", "tamil", "brazilian", "latin", "castilian", "simplified", "traditional",
    )

    private data class Episode(val season: Int?, val first: Int, val last: Int?, val absolute: Boolean)

    fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isVideo(name: String) = ext(name) in VIDEO
    fun isSubtitle(name: String) = ext(name) in SUBS
    private fun isSample(f: SavedFile) = SAMPLE.containsMatchIn(f.name) || f.folder.split('/').any { SAMPLE.matches(it) }

    /** "Title (Year)" made safe as a folder and file name. */
    fun display(title: String, year: Int?): String {
        val t = title.replace(Regex("""\s*:\s*"""), " - ").replace(Regex("""[<>"/\\|?*\x00-\x1f]"""), "")
            .replace(Regex("""\s+"""), " ").trim().trimEnd('.', ' ').ifEmpty { "Untitled" }
        return if (year != null) "$t ($year)" else t
    }

    private fun stripExt(name: String): String {
        val e = ext(name)
        return if (e in VIDEO || e in SUBS || e in setOf("torrent", "nfo", "txt")) name.dropLast(e.length + 1) else name
    }

    /** Brackets and filler gone, dots and underscores turned into spaces; years in brackets kept. */
    private fun tidy(raw: String): String {
        var s = stripExt(raw)
        s = s.replace(Regex("""\[[^\]]*]"""), " ")
        s = s.replace(Regex("""\(([^)]*)\)""")) { m -> if (YEAR.matches(m.groupValues[1].trim())) " ${m.groupValues[1].trim()} " else " " }
        s = s.replace('_', ' ')
        if (!s.contains(' ') || s.count { it == '.' } >= 2 && !s.trim().contains(' ')) s = s.replace('.', ' ')
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    private data class Title(val title: String, val year: Int?)

    private fun title(raw: String): Title {
        val s = tidy(raw)
        var cut = s.length
        listOf(SXXEYY, NXNN, SEASON_ONLY, ABSOLUTE, QUALITY).forEach { r ->
            r.findAll(s).firstOrNull { it.range.first > 0 }?.let { cut = minOf(cut, it.range.first) }
        }
        val year = YEAR.findAll(s).lastOrNull { it.range.first in 1 until cut }
        if (year != null) cut = year.range.first
        var t = s.substring(0, cut).trim().trimEnd('-', ' ', '.').trim()
        if (t.isNotEmpty() && t == t.lowercase()) t = t.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        return Title(t, year?.value?.toInt())
    }

    private fun episode(text: String, allowAbsolute: Boolean): Episode? {
        val s = tidy(text)
        SXXEYY.find(s)?.let { m ->
            return Episode(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt(), false)
        }
        NXNN.find(s)?.let { m -> return Episode(m.groupValues[1].toInt(), m.groupValues[2].toInt(), null, false) }
        if (allowAbsolute) ABSOLUTE.find(s)?.let { m -> return Episode(null, m.groupValues[1].toInt(), null, true) }
        return null
    }

    /** The episode of a video or subtitle: from its own name, else from the folders it sits in. */
    private fun episodeOf(f: SavedFile): Episode? =
        episode(f.name, allowAbsolute = true)
            ?: f.folder.split('/').asReversed().firstNotNullOfOrNull { episode(it, allowAbsolute = false) }

    fun guess(packageName: String, files: List<SavedFile>): ScrapeGuess {
        val videos = files.filter { isVideo(it.name) && !isSample(it) }
        val episodes = videos.mapNotNull { episodeOf(it) }
        val fromPackage = title(packageName)
        val fallback = videos.maxByOrNull { it.size ?: 0 }?.let { title(it.name) }
        val t = if (fromPackage.title.isNotBlank()) fromPackage else fallback ?: fromPackage
        val year = t.year ?: fallback?.year
        val name = t.title.ifBlank { "Untitled" }
        return when {
            episodes.any { !it.absolute } -> ScrapeGuess(MediaKind.SHOW, name, year)
            episodes.isNotEmpty() -> {
                val season = SEASON_ONLY.find(tidy(packageName))?.let { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }).toInt() }
                ScrapeGuess(MediaKind.SHOW, name, year, season ?: 1, ambiguous = true, reason = "Episodes are numbered without a season. Check the season.")
            }
            videos.size > 1 && PART.findAll(videos.joinToString(" ") { it.name }).none() ->
                ScrapeGuess(MediaKind.MOVIE, name, year, ambiguous = true, reason = "Several videos without episode numbers. Check that this is one movie.")
            year == null -> ScrapeGuess(MediaKind.MOVIE, name, null, ambiguous = true, reason = "No year found. Adding it helps Plex and Jellyfin match it.")
            else -> ScrapeGuess(MediaKind.MOVIE, name, year)
        }
    }

    /** ".en", ".English.forced" and the like, taken from the end of a subtitle's name. */
    private fun subtitleTags(name: String): String {
        val tokens = stripExt(name).replace(Regex("""^\d+_"""), "").split('.', '_', ' ', '-').filter { it.isNotEmpty() }
        val tags = mutableListOf<String>()
        for (tok in tokens.asReversed()) {
            val low = tok.lowercase()
            if (low in FLAGS || low in LANG_CODES || low in LANG_NAMES) tags.add(0, tok) else break
            if (tags.size >= 3) break
        }
        return tags.joinToString("") { ".$it" }
    }

    fun plan(base: String, files: List<SavedFile>, guess: ScrapeGuess): ScrapePlan {
        val disp = display(guess.title, guess.year)
        val root = listOf(base, disp).filter { it.isNotEmpty() }.joinToString("/")
        val used = HashMap<String, MutableSet<String>>()
        val steps = mutableListOf<RenameStep>()
        val unmatched = mutableListOf<SavedFile>()

        fun place(f: SavedFile, folder: String, name: String) {
            val taken = used.getOrPut(folder.lowercase()) { mutableSetOf() }
            val unique = Names.uniqueName(name) { it.lowercase() in taken }
            taken.add(unique.lowercase())
            if (folder != f.folder || unique != f.name) steps.add(RenameStep(f, folder, unique))
        }

        fun dotExt(f: SavedFile) = f.name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        val samples = files.filter { isVideo(it.name) && isSample(it) }
        val videos = files.filter { isVideo(it.name) && !isSample(it) }.sortedByDescending { it.size ?: 0 }
        val subs = files.filter { isSubtitle(it.name) }
        val others = files - samples.toSet() - videos.toSet() - subs.toSet()

        if (guess.kind == MediaKind.MOVIE) {
            val parts = videos.map { v -> PART.find(v.name)?.groupValues?.get(1)?.toInt() }
            val split = videos.size > 1 && parts.all { it != null } && parts.toSet().size == parts.size
            videos.forEachIndexed { i, v ->
                when {
                    split -> place(v, root, "$disp - part${parts[i]}${dotExt(v)}")
                    i == 0 -> place(v, root, "$disp${dotExt(v)}")
                    else -> place(v, "$root/Other", v.name)
                }
            }
            subs.forEach { s -> place(s, root, "$disp${subtitleTags(s.name)}${dotExt(s)}") }
        } else {
            fun episodeName(e: Episode): Pair<String, String> {
                val season = if (e.absolute || e.season == null) guess.season ?: 1 else e.season
                val folder = if (season == 0) "$root/Specials" else "$root/Season %02d".format(season)
                val range = "S%02dE%02d".format(season, e.first) + (e.last?.let { "-E%02d".format(it) } ?: "")
                return folder to "$disp - $range"
            }
            videos.forEach { v ->
                val e = episodeOf(v)
                if (e == null) unmatched.add(v) else episodeName(e).let { (folder, n) -> place(v, folder, "$n${dotExt(v)}") }
            }
            subs.forEach { s ->
                val e = episodeOf(s)
                if (e == null) unmatched.add(s) else episodeName(e).let { (folder, n) -> place(s, folder, "$n${subtitleTags(s.name)}${dotExt(s)}") }
            }
        }
        samples.forEach { s -> place(s, "$root/Other", s.name) }
        others.forEach { o -> place(o, root, o.name) }
        return ScrapePlan(root, steps, unmatched)
    }
}

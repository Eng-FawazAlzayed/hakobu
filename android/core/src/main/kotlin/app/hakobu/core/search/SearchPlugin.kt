package app.hakobu.core.search

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * Search plugin format, compatible with Unchained's ".unchained" plugins and plugin repositories.
 * Ported from Unchained (https://github.com/LivingWithHippos/unchained-android, GPL-3.0,
 * app/.../plugins/model/Plugin.kt) by LivingWithHippos and contributors.
 * Hakobu ships no plugins: the user adds a repository or a plugin file themselves.
 */

@Serializable
data class SearchPlugin(
    @SerialName("engine_version") val engineVersion: Float,
    val version: Float,
    val url: String,
    val name: String,
    val description: String? = null,
    val author: String? = null,
    @SerialName("supported_categories") val categories: Map<String, String?> = emptyMap(),
    val search: PluginSearch,
    val download: PluginDownload,
) {
    /** Same major engine version, and not newer than what this parser understands. */
    val compatible: Boolean
        get() = engineVersion.toInt() == ENGINE_VERSION.toInt() && engineVersion <= ENGINE_VERSION

    companion object {
        /** Unchained parser engine version this port implements (2.6: entry tag in direct mode). */
        const val ENGINE_VERSION = 2.6f

        @OptIn(ExperimentalSerializationApi::class)
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            allowTrailingComma = true
            allowComments = true
            coerceInputValues = true
        }

        fun parse(text: String): SearchPlugin = json.decodeFromString(serializer(), text)
    }
}

@Serializable
data class PluginSearch(
    val category: String? = null,
    @SerialName("no_category") val noCategory: String,
    @SerialName("page_start") val pageStart: Int? = 1,
    val sorting: Map<String, String?>? = null,
    val order: Map<String, String?>? = null,
)

@Serializable
data class PluginDownload(
    val internal: InternalParser? = null,
    val direct: DirectParser? = null,
    @SerialName("table_direct") val tableDirect: TableParser? = null,
    @SerialName("table_indirect") val tableIndirect: TableParser? = null,
    val regexes: PluginRegexes,
)

@Serializable
data class RegexGroup(
    @SerialName("regex_use") val use: String = "first",
    val regexps: List<CustomRegex> = emptyList(),
)

@Serializable
data class CustomRegex(
    val regex: String,
    val group: Int = 1,
    @SerialName("slug_type") val slugType: String = "complete",
    val other: String? = null,
)

@Serializable
data class InternalParser(val link: RegexGroup)

@Serializable
data class TableParser(
    @SerialName("class") val className: String? = null,
    @SerialName("id") val idName: String? = null,
    val index: Int? = null,
    val columns: Columns,
)

@Serializable
data class DirectParser(
    @SerialName("class") val className: String? = null,
    @SerialName("id") val idName: String? = null,
    @SerialName("entry-class") val entryClass: String? = null,
    @SerialName("entry-tag") val entryTag: String? = null,
)

@Serializable
data class PluginRegexes(
    val name: RegexGroup,
    val seeders: RegexGroup? = null,
    val leechers: RegexGroup? = null,
    val size: RegexGroup? = null,
    @SerialName("date_added") val dateAdded: RegexGroup? = null,
    val magnet: RegexGroup? = null,
    val torrents: RegexGroup? = null,
    val hosting: RegexGroup? = null,
    val details: RegexGroup? = null,
)

@Serializable
data class Columns(
    @SerialName("name_column") val name: Int? = null,
    @SerialName("seeders_column") val seeders: Int? = null,
    @SerialName("leechers_column") val leechers: Int? = null,
    @SerialName("added_date_column") val addedDate: Int? = null,
    @SerialName("size_column") val size: Int? = null,
    @SerialName("magnet_column") val magnet: Int? = null,
    @SerialName("torrent_column") val torrent: Int? = null,
    @SerialName("details_column") val details: Int? = null,
    @SerialName("hosting_column") val hosting: Int? = null,
)

/** One search hit. */
@Serializable
data class SearchResult(
    val name: String,
    val source: String,
    val details: String? = null,
    val seeders: Int? = null,
    val leechers: Int? = null,
    val size: String? = null,
    /** Size in bytes, parsed from [size] when possible (for sorting). */
    val bytes: Long? = null,
    val added: String? = null,
    val magnets: List<String> = emptyList(),
    val torrents: List<String> = emptyList(),
    val hosting: List<String> = emptyList(),
) {
    val infoHash: String? get() = magnets.firstNotNullOfOrNull { app.hakobu.core.LinkParser.infoHashFromMagnet(it) }
}

/** A plugin repository index (repo.json). */
@Serializable
data class PluginRepository(
    @SerialName("repository_version") val repositoryVersion: Float = 1f,
    val name: String = "",
    val description: String? = null,
    val author: String? = null,
    val plugins: List<RepositoryPlugin> = emptyList(),
)

@Serializable
data class RepositoryPlugin(val id: String, val versions: List<RepositoryPluginVersion> = emptyList())

@Serializable
data class RepositoryPluginVersion(val plugin: Float, val engine: Float, val link: String)

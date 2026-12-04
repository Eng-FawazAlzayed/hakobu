package app.hakobu.core

import app.hakobu.core.search.PluginStore
import app.hakobu.core.search.SetupPlugin
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * "Export setup" / "Import setup": one JSON file with the search plugins, their repositories and the preferences,
 * so another device can be set up the same way. Keys go in only when the user asks; the save folder (a picked
 * folder only means something on the device that picked it) never does.
 */
@Serializable
data class SetupFile(
    val format: String = FORMAT,
    val version: Int = 1,
    val app: String = "",
    val keysIncluded: Boolean = false,
    val settings: Settings = Settings(),
    val repositories: List<String> = emptyList(),
    val plugins: List<SetupPlugin> = emptyList(),
) {
    data class Result(val settings: Settings, val plugins: Int, val keys: Boolean)

    companion object {
        const val FORMAT = "hakobu-setup"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

        fun export(settings: Settings, plugins: PluginStore, includeKeys: Boolean, app: String): String {
            var s = settings.copy(defaultLocation = "")
            if (!includeKeys) s = s.copy(torboxKey = "", realdebridToken = "", tmdbKey = "")
            val list = plugins.exportPlugins()
            val repos = (plugins.repositories + list.mapNotNull { it.repository }).distinct()
            return json.encodeToString(serializer(), SetupFile(app = app, keysIncluded = includeKeys, settings = s, repositories = repos, plugins = list))
        }

        /** Applies a setup file: installs its plugins and returns the settings to save. This device's keys and save folder stay unless the file has keys. */
        fun import(text: String, current: Settings, plugins: PluginStore): Result {
            val file = try {
                val obj = json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
                if ((obj?.get("format") as? kotlinx.serialization.json.JsonPrimitive)?.content != FORMAT) throw IOException("not a setup file")
                json.decodeFromJsonElement(serializer(), obj!!)
            } catch (e: Exception) {
                throw IOException("That isn't a Hakobu setup file")
            }
            if (file.format != FORMAT) throw IOException("That isn't a Hakobu setup file")
            val n = plugins.importSetup(file.plugins, file.repositories)
            var s = file.settings.copy(defaultLocation = current.defaultLocation)
            s = if (file.keysIncluded) s.copy(
                torboxKey = s.torboxKey.ifBlank { current.torboxKey },
                realdebridToken = s.realdebridToken.ifBlank { current.realdebridToken },
                tmdbKey = s.tmdbKey.ifBlank { current.tmdbKey },
            ) else s.copy(torboxKey = current.torboxKey, realdebridToken = current.realdebridToken, tmdbKey = current.tmdbKey)
            return Result(s, n, file.keysIncluded)
        }
    }
}

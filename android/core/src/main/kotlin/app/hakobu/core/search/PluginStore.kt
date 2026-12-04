package app.hakobu.core.search

import app.hakobu.core.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/** One plugin in a setup file. */
@Serializable
data class SetupPlugin(val id: String, val text: String, val repository: String? = null, val enabled: Boolean = true)

/** An installed search plugin, keyed by file name. */
data class InstalledPlugin(val id: String, val plugin: SearchPlugin, val repository: String?, val enabled: Boolean)

@Serializable
private data class PluginState(
    val repositories: List<String> = emptyList(),
    val disabled: Set<String> = emptySet(),
    /** plugin id -> repository URL it came from. */
    val origin: Map<String, String> = emptyMap(),
)

/**
 * Installed search plugins live as files in [dir] (one ".unchained" JSON each). Repositories use Unchained's
 * repo.json format, so existing plugin repositories work as they are. Nothing is installed by default.
 */
class PluginStore(private val dir: File, private val client: OkHttpClient) {
    private val stateFile = File(dir, "plugins-state.json")
    private val json = SearchPlugin.json
    private var state = load()
    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()
    val repositories: List<String> get() = state.repositories

    init {
        dir.mkdirs()
        refreshList()
    }

    private fun load(): PluginState = runCatching { json.decodeFromString(PluginState.serializer(), stateFile.readText()) }.getOrElse { PluginState() }

    private fun save() {
        runCatching {
            val tmp = File(dir, "plugins-state.json.tmp")
            tmp.writeText(json.encodeToString(PluginState.serializer(), state))
            if (!tmp.renameTo(stateFile)) {
                stateFile.delete()
                tmp.renameTo(stateFile)
            }
        }
    }

    @Synchronized
    private fun refreshList() {
        _plugins.value = dir.listFiles { f -> f.name.endsWith(".unchained") }.orEmpty().sortedBy { it.name.lowercase() }.mapNotNull { f ->
            val id = f.name.removeSuffix(".unchained")
            val p = runCatching { SearchPlugin.parse(f.readText()) }.getOrNull() ?: return@mapNotNull null
            InstalledPlugin(id, p, state.origin[id], id !in state.disabled)
        }.sortedBy { it.plugin.name.lowercase() }
    }

    private fun idFor(name: String) = name.lowercase().replace(Regex("[^a-z0-9._-]+"), "_").trim('_').ifEmpty { "plugin" }

    /** Install (or replace) a plugin from its JSON text. Returns its id. */
    @Synchronized
    fun installText(text: String, repository: String? = null, id: String? = null): String {
        val plugin = try {
            SearchPlugin.parse(text)
        } catch (e: Exception) {
            throw IOException("That isn't a search plugin: ${e.message?.lineSequence()?.firstOrNull()}")
        }
        if (!plugin.compatible) throw IOException("${plugin.name} needs a newer search engine (${plugin.engineVersion})")
        val pid = idFor(id ?: plugin.name)
        File(dir, "$pid.unchained").writeText(text)
        state = state.copy(origin = if (repository != null) state.origin + (pid to repository) else state.origin - pid)
        save()
        refreshList()
        return pid
    }

    /** Every installed plugin's file text, where it came from and whether it's on (for a setup file). */
    @Synchronized
    fun exportPlugins(): List<SetupPlugin> = _plugins.value.mapNotNull { p ->
        val text = runCatching { File(dir, "${p.id}.unchained").readText() }.getOrNull() ?: return@mapNotNull null
        SetupPlugin(p.id, text, p.repository, p.enabled)
    }

    /** Install plugins and repositories from a setup file (existing ones with the same id are replaced). */
    @Synchronized
    fun importSetup(plugins: List<SetupPlugin>, repositories: List<String>): Int {
        var n = 0
        for (p in plugins) {
            val id = runCatching { installText(p.text, p.repository, p.id) }.getOrNull() ?: continue
            setEnabled(id, p.enabled)
            n++
        }
        state = state.copy(repositories = (state.repositories + repositories).distinct())
        save()
        refreshList()
        return n
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean) {
        state = state.copy(disabled = if (enabled) state.disabled - id else state.disabled + id)
        save()
        refreshList()
    }

    @Synchronized
    fun remove(id: String) {
        File(dir, "$id.unchained").delete()
        state = state.copy(disabled = state.disabled - id, origin = state.origin - id)
        save()
        refreshList()
    }

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).header("User-Agent", PluginSearchEngine.BROWSER_UA).build()).await().use { r ->
            if (!r.isSuccessful) throw IOException("${r.code} from ${r.request.url.host}")
            r.body?.string().orEmpty()
        }
    }

    /** Download a single plugin file (a link to a .unchained file). */
    suspend fun installUrl(url: String): String = installText(get(url))

    /**
     * Add a repository (repo.json) and install or update every plugin in it that this engine can run.
     * Returns how many plugins were installed or updated.
     */
    suspend fun addRepository(url: String): Int {
        val repo = try {
            json.decodeFromString(PluginRepository.serializer(), get(url))
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("That link isn't a plugin repository")
        }
        synchronized(this) {
            if (url !in state.repositories) state = state.copy(repositories = state.repositories + url)
            save()
        }
        return syncRepository(url, repo)
    }

    /** Re-download every repository's plugins. Returns how many were installed or updated. */
    suspend fun updateAll(): Int = state.repositories.sumOf { url ->
        runCatching { syncRepository(url, json.decodeFromString(PluginRepository.serializer(), get(url))) }.getOrDefault(0)
    }

    private suspend fun syncRepository(url: String, repo: PluginRepository): Int {
        var n = 0
        for (p in repo.plugins) {
            val best = p.versions.filter { v -> v.engine.toInt() == SearchPlugin.ENGINE_VERSION.toInt() && v.engine <= SearchPlugin.ENGINE_VERSION }
                .maxByOrNull { it.plugin } ?: continue
            val installed = _plugins.value.find { it.id == idFor(p.id) }
            if (installed != null && installed.plugin.version >= best.plugin) continue
            runCatching { installText(get(best.link), repository = url, id = p.id) }.onSuccess { n++ }
        }
        return n
    }

    @Synchronized
    fun removeRepository(url: String, removePlugins: Boolean = true) {
        if (removePlugins) state.origin.filterValues { it == url }.keys.forEach { File(dir, "$it.unchained").delete() }
        state = state.copy(repositories = state.repositories - url, origin = if (removePlugins) state.origin.filterValues { it != url } else state.origin)
        save()
        refreshList()
    }
}

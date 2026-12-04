package app.hakobu.android.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hakobu.android.Hakobu
import app.hakobu.core.debrid.TorBox
import app.hakobu.core.search.SearchOutcome
import app.hakobu.core.search.SearchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CATEGORIES = listOf("all" to "All", "movies" to "Movies", "tv" to "TV", "anime" to "Anime", "games" to "Games", "software" to "Apps", "music" to "Music", "books" to "Books")

private enum class Sort(val label: String) { SEEDERS("Seeders"), SIZE("Size"), NAME("Name") }

/** Search screen state, kept across tab switches. */
class SearchState {
    var query by mutableStateOf("")
    var category by mutableStateOf("all")
    var searching by mutableStateOf(false)
    val results = mutableStateListOf<SearchResult>()
    /** Sites that answered with a bot check, a failure, or nothing: plugin name -> (message, url). */
    val problems = mutableStateMapOf<String, Pair<String, String?>>()
    val counts = mutableStateMapOf<String, Int>()
    var sourceFilter by mutableStateOf<String?>(null)
    val cached = mutableStateMapOf<String, Boolean>()
    val started = mutableStateMapOf<String, Boolean>()
    var searchedFor by mutableStateOf<String?>(null)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(hakobu: Hakobu, state: SearchState, modifier: Modifier, onHosterLinks: (String) -> Unit, onStarted: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val plugins by hakobu.plugins.plugins.collectAsState()
    val settings by hakobu.settings.collectAsState()
    var managing by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(Sort.SEEDERS) }

    fun runSearch() {
        val q = state.query.trim()
        if (q.isEmpty() || state.searching) return
        focus.clearFocus()
        state.searching = true
        state.results.clear()
        state.problems.clear()
        state.counts.clear()
        state.cached.clear()
        state.sourceFilter = null
        state.searchedFor = q
        scope.launch {
            val enabled = plugins.filter { it.enabled }
            enabled.map { p ->
                async(Dispatchers.IO) {
                    val out = hakobu.search.search(p.plugin, q, state.category.takeIf { it != "all" })
                    withContext(Dispatchers.Main) {
                        when (out) {
                            is SearchOutcome.Ok -> {
                                state.counts[p.plugin.name] = out.results.size
                                val seen = state.results.mapNotNullTo(HashSet()) { it.infoHash }
                                state.results.addAll(out.results.filter { r -> r.infoHash == null || r.infoHash !in seen })
                            }
                            is SearchOutcome.Blocked -> state.problems[p.plugin.name] = "Bot check: open it in your browser" to out.url
                            is SearchOutcome.Failed -> state.problems[p.plugin.name] = out.message to null
                        }
                    }
                }
            }.awaitAll()
            state.searching = false
            // TorBox can tell which results are already in its cloud, so they start instantly.
            if (settings.hasTorBox) {
                val hashes = state.results.mapNotNull { it.infoHash }.distinct().take(100)
                runCatching { withContext(Dispatchers.IO) { TorBox(settings.torboxKey, hakobu.client).checkCached(hashes) } }
                    .onSuccess { state.cached.putAll(it) }
            }
        }
    }

    fun download(r: SearchResult) {
        val key = r.infoHash ?: r.name
        val magnet = r.magnets.firstOrNull()
        val torrent = r.torrents.firstOrNull()
        if (magnet == null && torrent == null) {
            onHosterLinks(r.hosting.joinToString("\n"))
            return
        }
        scope.launch {
            when (val res = hakobu.startTorrent(magnet ?: torrent!!, r.name)) {
                is Hakobu.StartResult.Problem -> Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                Hakobu.StartResult.Asking -> state.started[key] = true
                Hakobu.StartResult.Started -> {
                    state.started[key] = true
                    Toast.makeText(context, "Downloading: ${r.name}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Search", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { managing = true }) { Icon(Icons.Filled.Extension, "Search sources") }
        }
        OutlinedTextField(
            value = state.query,
            onValueChange = { state.query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            placeholder = { Text("Movies, shows, anime, games…") },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (state.searching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else if (state.query.isNotEmpty()) IconButton(onClick = { state.query = "" }) { Icon(Icons.Filled.Close, "Clear") }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { runSearch() }),
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CATEGORIES.forEach { (id, label) ->
                FilterChip(selected = state.category == id, onClick = { state.category = id; if (state.searchedFor != null) runSearch() }, label = { Text(label) })
            }
        }

        when {
            plugins.isEmpty() -> EmptyState(
                "No search sources yet",
                "Add a plugin repository (Unchained-compatible) or import a plugin file. Sources stay on this device.",
                "Add sources",
            ) { managing = true }
            state.searchedFor == null -> EmptyState(
                "Find something to download",
                "Searching ${plugins.count { it.enabled }} source${if (plugins.count { it.enabled } == 1) "" else "s"}. Tap a result and it downloads straight to this device, through ${settings.configuredDebrid()?.label ?: "the torrent client"}${if (settings.configuredDebrid() != null) " or the torrent client" else ""}.",
                null,
            ) {}
            else -> {
                val shown = state.results
                    .filter { state.sourceFilter == null || it.source == state.sourceFilter }
                    .let { list ->
                        when (sort) {
                            Sort.SEEDERS -> list.sortedWith(compareByDescending<SearchResult> { state.cached[it.infoHash] == true }.thenByDescending { it.seeders ?: -1 })
                            Sort.SIZE -> list.sortedByDescending { it.bytes ?: -1 }
                            Sort.NAME -> list.sortedBy { it.name.lowercase() }
                        }
                    }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    var sortOpen by remember { mutableStateOf(false) }
                    Box {
                        FilterChip(selected = false, onClick = { sortOpen = true }, label = { Text(sort.label) }, leadingIcon = { Icon(Icons.Filled.Tune, null, Modifier.size(16.dp)) })
                        androidx.compose.material3.DropdownMenu(sortOpen, onDismissRequest = { sortOpen = false }) {
                            Sort.entries.forEach { s -> androidx.compose.material3.DropdownMenuItem(text = { Text(s.label) }, onClick = { sort = s; sortOpen = false }) }
                        }
                    }
                    state.counts.keys.sorted().forEach { name ->
                        FilterChip(
                            selected = state.sourceFilter == name,
                            onClick = { state.sourceFilter = if (state.sourceFilter == name) null else name },
                            label = { Text("$name ${state.counts[name]}") },
                        )
                    }
                }
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shown, key = { (it.infoHash ?: it.details ?: it.name) + it.source }) { r ->
                        ResultCard(
                            r,
                            cached = state.cached[r.infoHash] == true,
                            started = state.started[r.infoHash ?: r.name] == true,
                            onDownload = { download(r) },
                            onOpenPage = r.details?.let { d -> { openUrl(context, d) } },
                        )
                    }
                    if (!state.searching && shown.isEmpty()) item {
                        Text("No results.", Modifier.padding(vertical = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (state.problems.isNotEmpty()) item {
                        Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Sources that didn't answer", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            state.problems.toSortedMap().forEach { (name, p) ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("$name: ${p.first}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    p.second?.let { url -> TextButton(onClick = { openUrl(context, url) }) { Text("Open") } }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (managing) SourcesSheet(hakobu, onDismiss = { managing = false })
}

@Composable
private fun EmptyState(title: String, text: String, action: String?, onAction: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.Search, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(12.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            if (action != null) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onAction) { Text(action) }
            }
        }
    }
}

@Composable
private fun ResultCard(r: SearchResult, cached: Boolean, started: Boolean, onDownload: () -> Unit, onOpenPage: (() -> Unit)?) {
    Card(
        onClick = onDownload,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(Modifier.padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Badge(r.source, MaterialTheme.colorScheme.primary)
                    if (cached) Badge("Instant", Color(0xFF4CC38A), Icons.Filled.Bolt)
                    r.size?.takeIf { it.isNotBlank() }?.let { Meta(it) }
                    r.seeders?.let { Meta("$it", Icons.Filled.ArrowUpward, Color(0xFF4CC38A)) }
                    r.leechers?.let { Meta("$it", Icons.Filled.ArrowDownward, MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                r.added?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(2.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                FilledTonalIconButton(onClick = onDownload) {
                    Icon(if (started) Icons.Filled.Check else Icons.Filled.Download, if (started) "Started" else "Download")
                }
                if (onOpenPage != null) IconButton(onClick = onOpenPage, Modifier.size(36.dp)) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, "Open page", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: Color, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    Row(
        Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(12.dp), tint = color)
        Text(text, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

@Composable
private fun Meta(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, Modifier.size(12.dp), tint = tint)
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
    }
}

/** Repositories and plugins: add, update, switch on and off, remove. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcesSheet(hakobu: Hakobu, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val plugins by hakobu.plugins.plugins.collectAsState()
    var repoUrl by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var repos by remember { mutableStateOf(hakobu.plugins.repositories) }
    var confirmRemoveRepo by remember { mutableStateOf<String?>(null) }

    fun work(label: String, block: suspend () -> String) {
        busy = true
        scope.launch {
            val msg = try {
                block()
            } catch (e: Exception) {
                "$label failed: ${e.message}"
            }
            repos = hakobu.plugins.repositories
            busy = false
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        work("Import") {
            val text = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } } ?: error("Couldn't read the file")
            val id = withContext(Dispatchers.IO) { hakobu.plugins.installText(text) }
            "Added $id"
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Search sources", style = MaterialTheme.typography.titleLarge)
            Text(
                "Hakobu reads Unchained-format search plugins. Add a repository link (a repo.json) or a single .unchained file. Sites behind a bot check can't be searched directly; Hakobu offers to open them in your browser instead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = repoUrl,
                onValueChange = { repoUrl = it.trim() },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Repository or plugin link") },
                // A web address: no autocorrect (Gboard turned "unchained-plugins" into "unchained plugins").
                keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri, autoCorrectEnabled = false),
                shape = RoundedCornerShape(14.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy && repoUrl.startsWith("http"),
                    onClick = {
                        val url = repoUrl
                        work("Adding") {
                            if (url.substringBefore('?').endsWith(".unchained")) "Added ${hakobu.plugins.installUrl(url)}"
                            else {
                                val n = hakobu.plugins.addRepository(url)
                                repoUrl = ""
                                "Installed or updated $n plugin${if (n == 1) "" else "s"}"
                            }
                        }
                    },
                ) { Text("Add") }
                OutlinedButton(enabled = !busy, onClick = { pickFile.launch(arrayOf("*/*")) }) { Text("Import file") }
                if (repos.isNotEmpty()) OutlinedButton(enabled = !busy, onClick = { work("Update") { "Updated ${hakobu.plugins.updateAll()}" } }) { Text("Update") }
                if (busy) CircularProgressIndicator(Modifier.size(24.dp).align(Alignment.CenterVertically), strokeWidth = 2.dp)
            }
            if (repos.isNotEmpty()) {
                Text("Repositories", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                repos.forEach { url ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(url, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        IconButton(onClick = { confirmRemoveRepo = url }) { Icon(Icons.Filled.Close, "Remove repository") }
                    }
                }
            }
            if (plugins.isNotEmpty()) {
                HorizontalDivider()
                Text("Plugins", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                plugins.forEach { p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.plugin.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                listOfNotNull(p.plugin.url.removePrefix("https://").removePrefix("http://"), "v${p.plugin.version}").joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = p.enabled, onCheckedChange = { on -> hakobu.plugins.setEnabled(p.id, on) })
                        Spacer(Modifier.width(4.dp))
                        IconButton(onClick = { hakobu.plugins.remove(p.id) }) { Icon(Icons.Filled.Close, "Remove plugin") }
                    }
                }
            }
        }
    }

    confirmRemoveRepo?.let { url ->
        AlertDialog(
            onDismissRequest = { confirmRemoveRepo = null },
            title = { Text("Remove repository?") },
            text = { Text("Its plugins are removed too.") },
            confirmButton = {
                TextButton(onClick = {
                    hakobu.plugins.removeRepository(url)
                    repos = hakobu.plugins.repositories
                    confirmRemoveRepo = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoveRepo = null }) { Text("Cancel") } },
        )
    }
}

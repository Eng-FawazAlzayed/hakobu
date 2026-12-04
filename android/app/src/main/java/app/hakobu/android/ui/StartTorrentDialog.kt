package app.hakobu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hakobu.android.Hakobu
import app.hakobu.android.MediaStoreFileStore
import app.hakobu.core.Route
import app.hakobu.core.TorrentMeta
import kotlinx.coroutines.launch

/**
 * "Save to" row: shows Download/Hakobu (or the picked folder); tapping it opens the system folder picker.
 * [onPick] gets the tree URI, or null to go back to Download/Hakobu.
 */
@Composable
fun SaveToRow(hakobu: Hakobu, location: String?, onPick: (String?) -> Unit, modifier: Modifier = Modifier) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            hakobu.keepFolder(uri)
            onPick(uri.toString())
        }
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.clickable { picker.launch(null) }.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Folder, null, tint = HakobuGold, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text("Save to", style = MutedSmall)
                Text(MediaStoreFileStore.label(location), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (location != null) TextButton(onClick = { onPick(null) }) { Text("Default") }
            Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The files picked in the start sheet: debrid fileKey()s, and the fetched .torrent so the client can skip the metadata step. */
class TorrentPickResult(val wanted: Set<String>, val torrent: ByteArray?)

/** Before a torrent starts: where to save it, which files, and (when both are set up) debrid or the built-in client. */
@Composable
fun StartTorrentDialog(hakobu: Hakobu, pending: Hakobu.PendingTorrent, onStart: (Route, String?, Boolean, TorrentPickResult?) -> Unit, onDismiss: () -> Unit) {
    val settings = hakobu.settings.value
    var location by remember { mutableStateOf(settings.defaultLocation.ifEmpty { null }) }
    var remember by remember { mutableStateOf(false) }
    var meta by remember { mutableStateOf<TorrentMeta?>(null) }
    var picked by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // null = every file (nothing picked, or all of them).
    val pick: TorrentPickResult? = meta?.let { m ->
        if (picked.size == m.files.size) null else TorrentPickResult(m.files.filter { it.index in picked }.map { it.key }.toSet(), m.torrent)
    }
    val nothing = meta != null && picked.isEmpty()
    fun openPicker() {
        if (meta != null) { choosing = true; return }
        loading = true
        problem = null
        scope.launch {
            runCatching { hakobu.torrentFiles(pending.source, pending.bytes) }
                .onSuccess { m -> meta = m; picked = m.files.map { it.index }.toSet(); choosing = true }
                .onFailure { e -> problem = e.message ?: "Couldn't get the file list." }
            loading = false
        }
    }
    val debrid = settings.configuredDebrid()
    val choose = hakobu.canChooseRoute(settings)
    val route = hakobu.torrentRoute(pending.source, pending.name)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (choose) "Download with" else "Download torrent") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(pending.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                SaveToRow(hakobu, location, onPick = { location = it })
                FilesRow(
                    summary = when {
                        loading -> "Getting the file list…"
                        meta == null -> "All files"
                        else -> meta!!.let { m ->
                            val size = m.files.filter { it.index in picked }.sumOf { it.size }
                            if (picked.size == m.files.size) "All ${m.files.size} files · ${formatBytes(size)}" else "${picked.size} of ${m.files.size} files · ${formatBytes(size)}"
                        }
                    },
                    loading = loading,
                    onClick = { if (!loading) openPicker() },
                )
                problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (choose && debrid != null) {
                    Choice(Icons.Filled.Cloud, debrid.label, "Fast. ${debrid.label} fetches it, then it comes to this device.", enabled = !nothing && !loading) { onStart(debrid, location, remember, pick) }
                    Choice(Icons.Filled.Hub, "Torrent", "Downloads from other peers directly on this device.", enabled = !nothing && !loading) { onStart(Route.P2P, location, remember, pick) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = remember, onCheckedChange = { remember = it })
                    Text(
                        if (choose) "Always use this and don't ask again (change in Settings)" else "Always save here and don't ask again (change in Settings)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            if (!choose && route != null) Button(enabled = !nothing && !loading, onClick = { onStart(route, location, remember, pick) }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    val m = meta
    if (choosing && m != null) FilePicker(m, picked, onChange = { picked = it }, onDone = { choosing = false })
}

/** "Files" row under "Save to": what will download; tapping it opens the file list. */
@Composable
private fun FilesRow(summary: String, loading: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Checklist, null, tint = HakobuGold, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text("Files", style = MutedSmall)
                Text(summary, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Text("Choose", color = HakobuGold, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 8.dp))
            Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Tick the files to download. Folders inside the torrent show under each name. */
@Composable
private fun FilePicker(meta: TorrentMeta, picked: Set<Int>, onChange: (Set<Int>) -> Unit, onDone: () -> Unit) {
    val all = meta.files.map { it.index }.toSet()
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Choose files") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${picked.size} of ${meta.files.size} · ${formatBytes(meta.files.filter { it.index in picked }.sumOf { it.size })}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onChange(all) }) { Text("All") }
                    TextButton(onClick = { onChange(emptySet()) }) { Text("None") }
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(meta.files, key = { it.index }) { f ->
                        val on = f.index in picked
                        Row(
                            Modifier.fillMaxWidth().clickable { onChange(if (on) picked - f.index else picked + f.index) }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = on, onCheckedChange = { onChange(if (it) picked + f.index else picked - f.index) })
                            Column(Modifier.weight(1f)) {
                                Text(f.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val folder = f.path.replace('\\', '/').substringBeforeLast('/', "").substringAfter('/', "")
                                Text(if (folder.isEmpty()) formatBytes(f.size) else "${formatBytes(f.size)} · $folder", style = MutedSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { Button(enabled = picked.isNotEmpty(), onClick = onDone) { Text("Done") } },
    )
}

@Composable
private fun Choice(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, enabled: Boolean = true, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null)
            Column(Modifier.padding(start = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

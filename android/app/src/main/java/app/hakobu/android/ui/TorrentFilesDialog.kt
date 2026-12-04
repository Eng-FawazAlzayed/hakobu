package app.hakobu.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hakobu.android.Hakobu
import app.hakobu.core.TorrentFile
import app.hakobu.core.TorrentFiles

/** What the user picked: the file list (once loaded), the picked keys (null = all) and fetched .torrent data. */
data class FileChoice(val files: List<TorrentFile>? = null, val wanted: Set<String>? = null, val bytes: ByteArray? = null)

/** "Files" row in the start sheet: "All files" or "3 of 12 files · 4.2 GB"; tapping opens the file list. */
@Composable
fun FilesRow(choice: FileChoice, onClick: () -> Unit) {
    val files = choice.files
    val summary = when {
        files == null || choice.wanted == null -> "All files" + (files?.let { " (${it.size}) · ${formatBytes(it.sumOf { f -> f.size })}" } ?: "")
        else -> files.filter { it.key in choice.wanted }.let { "${it.size} of ${files.size} files · ${formatBytes(it.sumOf { f -> f.size })}" }
    }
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
            Text("Choose", style = MaterialTheme.typography.labelLarge, color = HakobuGold)
            Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Loads the torrent's file list (if needed) and lets the user tick the files to download. */
@Composable
fun TorrentFilesDialog(hakobu: Hakobu, pending: Hakobu.PendingTorrent, choice: FileChoice, onDone: (FileChoice) -> Unit, onDismiss: () -> Unit) {
    var files by remember { mutableStateOf(choice.files) }
    var bytes by remember { mutableStateOf(choice.bytes) }
    var error by remember { mutableStateOf<String?>(null) }
    var picked by remember { mutableStateOf(choice.wanted ?: choice.files?.map { it.key }?.toSet() ?: emptySet()) }
    LaunchedEffect(pending) {
        if (files == null) {
            try {
                val listing = hakobu.listTorrentFiles(pending)
                files = listing.meta.files
                bytes = listing.bytes ?: pending.bytes
                if (choice.wanted == null) picked = listing.meta.files.map { it.key }.toSet()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Couldn't read the file list."
            }
        }
    }
    val list = files
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose files") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    error != null -> Text(error!!, style = MaterialTheme.typography.bodyMedium)
                    list == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Text("Getting the file list…", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                    else -> {
                        val chosen = list.filter { it.key in picked }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${chosen.size} of ${list.size} · ${formatBytes(chosen.sumOf { it.size })}", Modifier.weight(1f), style = MutedSmall)
                            TextButton(onClick = { picked = list.map { it.key }.toSet() }) { Text("All") }
                            TextButton(onClick = { picked = emptySet() }) { Text("None") }
                        }
                        LazyColumn(Modifier.heightIn(max = 380.dp)) {
                            items(list, key = { it.path + "|" + it.size }) { f ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { picked = if (f.key in picked) picked - f.key else picked + f.key },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = f.key in picked, onCheckedChange = { on -> picked = if (on) picked + f.key else picked - f.key })
                                    Column(Modifier.weight(1f)) {
                                        Text(f.path.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        val folder = f.path.substringBeforeLast('/', "")
                                        Text(if (folder.isEmpty()) formatBytes(f.size) else "$folder · ${formatBytes(f.size)}", style = MutedSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (list != null) Button(enabled = picked.isNotEmpty(), onClick = { onDone(FileChoice(list, TorrentFiles.wanted(list, picked), bytes)) }) { Text("Done") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

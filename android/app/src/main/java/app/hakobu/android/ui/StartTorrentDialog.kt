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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hakobu.android.Hakobu
import app.hakobu.android.MediaStoreFileStore
import app.hakobu.core.Route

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

/** Before a torrent starts: where to save it, and (when both are set up) debrid or the built-in client. */
@Composable
fun StartTorrentDialog(hakobu: Hakobu, pending: Hakobu.PendingTorrent, onStart: (Route, String?, Boolean, FileChoice) -> Unit, onDismiss: () -> Unit) {
    val settings = hakobu.settings.value
    var location by remember { mutableStateOf(settings.defaultLocation.ifEmpty { null }) }
    var files by remember { mutableStateOf(FileChoice()) }
    var choosing by remember { mutableStateOf(false) }
    if (choosing) TorrentFilesDialog(hakobu, pending, files, onDone = { files = it; choosing = false }, onDismiss = { choosing = false })
    var remember by remember { mutableStateOf(false) }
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
                FilesRow(files) { choosing = true }
                if (choose && debrid != null) {
                    Choice(Icons.Filled.Cloud, debrid.label, "Fast. ${debrid.label} fetches it, then it comes to this device.") { onStart(debrid, location, remember, files) }
                    Choice(Icons.Filled.Hub, "Torrent", "Downloads from other peers directly on this device.") { onStart(Route.P2P, location, remember, files) }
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
            if (!choose && route != null) Button(onClick = { onStart(route, location, remember, files) }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Choice(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null)
            Column(Modifier.padding(start = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

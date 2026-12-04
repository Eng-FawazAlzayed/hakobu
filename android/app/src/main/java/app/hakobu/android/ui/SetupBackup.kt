package app.hakobu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.hakobu.android.BuildConfig
import app.hakobu.android.Hakobu
import app.hakobu.core.SetupFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > Setup: save plugins, repositories and preferences (keys only when ticked) to one file, and load such a
 * file on another device. A file that holds keys is deleted after it's imported, like the key file.
 */
@Composable
fun SetupBackup(hakobu: Hakobu) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var includeKeys by remember { mutableStateOf(false) }
    fun toast(t: String) = android.widget.Toast.makeText(ctx, t, android.widget.Toast.LENGTH_LONG).show()

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val keys = includeKeys
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val text = SetupFile.export(hakobu.settings.value, hakobu.plugins, keys, BuildConfig.VERSION_NAME)
                    ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                }
            }
            toast(
                if (r.isSuccess) "Setup saved" + (if (keys) ". It holds your keys: delete it once the other device has it." else ". Open it on the other device with Import setup.")
                else "Couldn't save the setup: ${r.exceptionOrNull()?.message}",
            )
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                    SetupFile.import(text, hakobu.settings.value, hakobu.plugins)
                }
            }
            val res = r.getOrElse { toast(it.message ?: "Couldn't read that file"); return@launch }
            hakobu.updateSettings { res.settings }
            val deleted = res.keys && withContext(Dispatchers.IO) {
                runCatching { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri) }.getOrDefault(false)
            }
            toast(
                "Setup loaded: ${res.plugins} plugin" + (if (res.plugins == 1) "" else "s") +
                    (if (res.keys) ", keys" else "") + " and preferences" +
                    (if (res.keys) (if (deleted) ". The file was deleted." else ". Please delete the file now, it holds your keys.") else "."),
            )
        }
    }

    Text(
        "Copy this device's search plugins, repositories and preferences to another device: export here, then Import setup there. The save folder stays per device.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { includeKeys = false; asking = true }, modifier = Modifier.weight(1f)) { Text("Export setup") }
        OutlinedButton(onClick = { load.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("Import setup") }
    }

    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Export setup") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Saves ${hakobu.plugins.plugins.value.size} plugins, their repositories and your preferences to a file.", style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Checkbox(checked = includeKeys, onCheckedChange = { includeKeys = it })
                    Text("Include my keys (Real-Debrid, TorBox, TMDB)", style = MaterialTheme.typography.bodyMedium)
                }
                if (includeKeys) Text(
                    "The keys are written in plain text. Keep the file private and delete it after importing; the other device deletes it for you.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = { Button(onClick = { asking = false; save.launch("hakobu-setup.json") }) { Text("Save file") } },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
    )
}

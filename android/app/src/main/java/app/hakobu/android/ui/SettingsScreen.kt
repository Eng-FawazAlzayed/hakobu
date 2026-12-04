@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.hakobu.android.ui

import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.hakobu.android.BuildConfig
import app.hakobu.android.Hakobu
import app.hakobu.core.MediaFormats
import app.hakobu.core.Route
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(hakobu: Hakobu, modifier: Modifier, onSignInToX: () -> Unit) {
    val s by hakobu.settings.collectAsState()
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        Section("Media") {
            Text("Default format", style = MaterialTheme.typography.labelLarge)
            val formats = listOf("mp4" to "Video · MP4", "mp3" to "Audio · MP3")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                formats.forEachIndexed { i, (f, label) ->
                    SegmentedButton(
                        selected = s.ytFormat == f,
                        onClick = { hakobu.updateSettings { it.copy(ytFormat = f) } },
                        shape = SegmentedButtonDefaults.itemShape(i, formats.size),
                    ) { Text(label) }
                }
            }
            ChoiceRow("Video quality", MediaFormats.VIDEO_QUALITIES, s.ytVideoQuality, MediaFormats::videoLabel) { q -> hakobu.updateSettings { it.copy(ytVideoQuality = q) } }
            ChoiceRow("Audio quality", MediaFormats.AUDIO_QUALITIES, s.ytAudioQuality, { "$it kbps" }) { q -> hakobu.updateSettings { it.copy(ytAudioQuality = q) } }
            YtDlpRow(hakobu)
        }

        Section("Accounts") {
            val signedIn by hakobu.xAccount.signedIn.collectAsState()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("X (Twitter)", style = MaterialTheme.typography.titleSmall)
                    Text(if (signedIn) "Signed in" else "Needed for age-restricted posts", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (signedIn) OutlinedButton(onClick = { hakobu.xAccount.signOut() }) { Text("Sign out") }
                else FilledTonalButton(onClick = onSignInToX) { Text("Sign in") }
            }
            Text(
                "You sign in on X's own page, so Hakobu never sees your password. It keeps only the login cookies, encrypted on this device, and uses them only for X links.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("Debrid") {
            Text(
                "TorBox and Real-Debrid download torrents and hoster links in the cloud, then Hakobu fetches the files directly. Keys are encrypted on this phone and only sent to the provider.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            KeyField("TorBox API key", s.torboxKey, Route.TORBOX, hakobu) { v -> hakobu.updateSettings { it.copy(torboxKey = v) } }
            KeyField("Real-Debrid API token", s.realdebridToken, Route.REALDEBRID, hakobu) { v -> hakobu.updateSettings { it.copy(realdebridToken = v) } }
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val keyScope = androidx.compose.runtime.rememberCoroutineScope()
            // Keys come from a small .env file the user keeps on their PC; it's read once, then deleted.
            val importKeys = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
                uri ?: return@rememberLauncherForActivityResult
                keyScope.launch {
                    val keys = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { ctx.contentResolver.openInputStream(uri)?.use { app.hakobu.core.KeyFile.parse(it.readBytes().decodeToString()) } }.getOrNull()
                    }
                    if (keys == null || keys.isEmpty) {
                        android.widget.Toast.makeText(ctx, "No keys found in that file (REALDEBRID_TOKEN= / TORBOX_KEY=)", android.widget.Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    hakobu.updateSettings { st -> st.copy(realdebridToken = keys.realDebrid ?: st.realdebridToken, torboxKey = keys.torBox ?: st.torboxKey, tmdbKey = keys.tmdb ?: st.tmdbKey) }
                    val deleted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri) }.getOrDefault(false)
                    }
                    val found = listOfNotNull(keys.realDebrid?.let { "Real-Debrid" }, keys.torBox?.let { "TorBox" }, keys.tmdb?.let { "TMDB" })
                    val names = found.joinToString(" and ")
                    android.widget.Toast.makeText(
                        ctx,
                        "Saved $names key" + (if (found.size > 1) "s" else "") + if (deleted) ". The file was deleted." else ". Please delete the file now.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
            androidx.compose.material3.FilledTonalButton(onClick = { importKeys.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                Text("Import keys from file")
            }
            Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.OutlinedButton(onClick = {
                    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://real-debrid.com/apitoken"))) }
                }) { Text("Get Real-Debrid token") }
                androidx.compose.material3.OutlinedButton(onClick = {
                    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://torbox.app/settings"))) }
                }) { Text("Get TorBox key") }
            }
            Text("Preferred service", style = MaterialTheme.typography.labelLarge)
            val choices = listOf(Route.TORBOX, Route.REALDEBRID)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                choices.forEachIndexed { i, r ->
                    SegmentedButton(
                        selected = s.preferredDebrid == r,
                        onClick = { hakobu.updateSettings { it.copy(preferredDebrid = r) } },
                        shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                    ) { Text(r.label) }
                }
            }
        }

        Section("Torrents") {
            Text(
                "Debrid downloads the torrent in the cloud first, then to this device (fast, needs a key). Torrent downloads it from other peers right on this device, with the built-in client (libtorrent, set up like LibreTorrent).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("Magnets and .torrent files go to", style = MaterialTheme.typography.labelLarge)
            val opts = listOf(Route.AUTO to "Ask", (s.configuredDebrid() ?: s.preferredDebrid) to "Debrid", Route.P2P to "Torrent")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                opts.forEachIndexed { i, (r, label) ->
                    val selected = when (r) {
                        Route.AUTO -> s.torrentRoute == Route.AUTO
                        Route.P2P -> s.torrentRoute == Route.P2P
                        else -> s.torrentRoute.isDebrid
                    }
                    SegmentedButton(
                        selected = selected,
                        onClick = { hakobu.updateSettings { it.copy(torrentRoute = r) } },
                        shape = SegmentedButtonDefaults.itemShape(i, opts.size),
                    ) { Text(label) }
                }
            }
        }

        Section("Saving") {
            Text("Default folder", style = MaterialTheme.typography.labelLarge)
            SaveToRow(hakobu, s.defaultLocation.ifEmpty { null }, onPick = { loc -> hakobu.updateSettings { it.copy(defaultLocation = loc.orEmpty()) } })
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Ask where to save each torrent", style = MaterialTheme.typography.titleSmall)
                    Text("Shows the folder before a torrent starts, so you can pick another one.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                androidx.compose.material3.Switch(checked = s.askLocation, onCheckedChange = { v -> hakobu.updateSettings { it.copy(askLocation = v) } })
            }
        }

        Section("Media library") {
            Text(
                "\"Make scrapable\" renames finished movies and shows the way Plex and Jellyfin expect. A free TMDB key lets it check titles and years; without one it goes by the file names.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            var tmdb by remember { mutableStateOf(s.tmdbKey) }
            LaunchedEffect(s.tmdbKey) { if (s.tmdbKey != tmdb) tmdb = s.tmdbKey }
            OutlinedTextField(
                value = tmdb,
                onValueChange = { v -> tmdb = v.trim(); hakobu.updateSettings { it.copy(tmdbKey = tmdb) } },
                label = { Text("TMDB API key (optional)") },
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val ctx2 = androidx.compose.ui.platform.LocalContext.current
            androidx.compose.material3.OutlinedButton(onClick = {
                runCatching { ctx2.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://www.themoviedb.org/settings/api"))) }
            }) { Text("Get a TMDB key") }
        }

        Section("Downloads") {
            SliderSetting("Connections per download", s.connectionsPerDownload, 1..16) { v -> hakobu.updateSettings { it.copy(connectionsPerDownload = v) } }
            SliderSetting("Downloads at once", s.maxActive, 1..6) { v -> hakobu.updateSettings { it.copy(maxActive = v) } }
            var limit by remember { mutableStateOf(if (s.speedLimitKB > 0) s.speedLimitKB.toString() else "") }
            OutlinedTextField(
                value = limit,
                onValueChange = { v ->
                    limit = v.filter(Char::isDigit).take(7)
                    hakobu.updateSettings { it.copy(speedLimitKB = limit.toIntOrNull() ?: 0) }
                },
                label = { Text("Speed limit (KB/s, empty = unlimited)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Unfinished downloads that sit paused for more than a week may be cleaned up by Android.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("Setup") {
            SetupBackup(hakobu)
        }

        Section("About") {
            Text("Hakobu ${BuildConfig.VERSION_NAME} for Android", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Videos and music via yt-dlp, plus direct links, hoster links and torrents through TorBox or Real-Debrid. Torrent search uses Unchained-format plugins; the search engine and Real-Debrid flow are ported from Unchained by LivingWithHippos (GPL-3.0). The torrent client uses libtorrent4j with LibreTorrent's session setup (Yaroslav Pronin, GPL-3.0).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChoiceRow(label: String, options: List<String>, selected: String, display: (String) -> String, onPick: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { o ->
                FilterChip(selected = o == selected, onClick = { onPick(o) }, label = { Text(display(o)) })
            }
        }
    }
}

@Composable
private fun YtDlpRow(hakobu: Hakobu) {
    var version by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        version = runCatching { hakobu.media.ensureReady(); hakobu.media.version() }.getOrNull()
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("yt-dlp ${version ?: ""}".trim(), style = MaterialTheme.typography.bodyMedium)
            Text(status ?: "Updated automatically once a day", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = {
            status = "Updating…"
            scope.launch {
                status = try {
                    version = hakobu.media.update(force = true)
                    "Up to date"
                } catch (e: Exception) {
                    "Update failed: ${e.message?.take(80)}"
                }
            }
        }) { Text("Update") }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun KeyField(label: String, value: String, route: Route, hakobu: Hakobu, onChange: (String) -> Unit) {
    var text by remember { mutableStateOf(value) }
    // An import from a key file changes the saved value while this field is on screen; show it right away.
    LaunchedEffect(value) { if (value != text) text = value }
    var result by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it.trim()
                result = null
                onChange(text)
            },
            label = { Text(label) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(enabled = text.isNotBlank(), onClick = {
                result = "Checking…"
                scope.launch {
                    val r = runCatching { hakobu.provider(route, hakobu.settings.value).user() }
                    ok = r.isSuccess && r.getOrNull()?.premium == true
                    result = r.fold(
                        onSuccess = { u ->
                            val who = u.username ?: "your account"
                            if (u.premium) "Signed in as $who · Premium" + (u.expires?.let { " until ${it.take(10)}" } ?: "")
                            else "Signed in as $who, but the account isn't premium"
                        },
                        onFailure = { it.message ?: "Couldn't sign in" },
                    )
                }
            }) { Text("Test") }
            result?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok || it == "Checking…") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun SliderSetting(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    var v by remember(value) { mutableStateOf(value.toFloat()) }
    Column {
        Text("$label: ${v.roundToInt()}", style = MaterialTheme.typography.labelLarge)
        Slider(
            value = v,
            onValueChange = { v = it },
            onValueChangeFinished = { onChange(v.roundToInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = range.last - range.first - 1,
        )
    }
}

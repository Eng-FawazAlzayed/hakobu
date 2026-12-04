package app.hakobu.android.ui

import androidx.compose.runtime.mutableStateOf
import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Search
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.hakobu.android.Hakobu
import app.hakobu.android.Incoming
import app.hakobu.core.LinkKind
import app.hakobu.core.LinkParser
import kotlinx.coroutines.flow.MutableStateFlow

private enum class Tab(val label: String) { MEDIA("Media"), SEARCH("Search"), LINKS("Links"), DOWNLOADS("Downloads"), SETTINGS("Settings") }

@Composable
fun HakobuRoot(hakobu: Hakobu, incoming: MutableStateFlow<Incoming?>, readTorrent: (Uri) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val grabber = remember { GrabberState() }
    val media = remember { MediaState() }
    val search = remember { SearchState() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val pickTorrent = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri -> uri?.let(readTorrent) }

    /** Magnets and .torrent files skip the LinkGrabber: they go to the debrid service and on to the device. */
    suspend fun startTorrents(items: List<Triple<String, String, ByteArray?>>): Boolean {
        var problem: String? = null
        for ((source, name, bytes) in items) problem = hakobu.startTorrent(source, name, bytes) ?: problem
        if (problem != null) android.widget.Toast.makeText(context, problem, android.widget.Toast.LENGTH_LONG).show()
        return problem == null
    }

    fun takeText(text: String) {
        val links = LinkParser.parse(text)
        if (links.isNotEmpty() && links.all { it.kind == LinkKind.TORRENT }) {
            scope.launch {
                if (startTorrents(links.map { Triple(it.source, it.name, null) })) tab = Tab.DOWNLOADS.ordinal
                else { grabber.appendText(text); tab = Tab.LINKS.ordinal }
            }
            return
        }
        val first = links.firstOrNull()
        if (links.size == 1 && first?.kind == LinkKind.MEDIA) {
            media.url = first.source
            tab = Tab.MEDIA.ordinal
        } else {
            grabber.appendText(text)
            tab = Tab.LINKS.ordinal
        }
    }
    val pending by incoming.collectAsState()
    var signingInToX by rememberSaveable { mutableStateOf(false) }

    // Shared video links open on the media screen; everything else lands in Links.
    LaunchedEffect(pending) {
        when (val p = pending) {
            is Incoming.Text -> takeText(p.text)
            is Incoming.Torrent -> {
                if (startTorrents(listOf(Triple("file:${p.name}", p.name.removeSuffix(".torrent"), p.bytes)))) tab = Tab.DOWNLOADS.ordinal
                else {
                    grabber.addTorrent(p.name, p.bytes)
                    tab = Tab.LINKS.ordinal
                }
            }
            null -> return@LaunchedEffect
        }
        incoming.value = null
    }

    if (signingInToX) {
        XSignInScreen(
            hakobu,
            onClose = { signingInToX = false },
            onSignedIn = {
                signingInToX = false
                // Look the link up again, now with the login.
                media.infoFor = null
                media.attempt++
            },
        )
        return
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t.ordinal,
                        onClick = { tab = t.ordinal },
                        icon = {
                            Icon(
                                when (t) {
                                    Tab.MEDIA -> Icons.Filled.OndemandVideo
                                    Tab.SEARCH -> Icons.Filled.Search
                                    Tab.LINKS -> Icons.Filled.Link
                                    Tab.DOWNLOADS -> Icons.Filled.Download
                                    Tab.SETTINGS -> Icons.Filled.Settings
                                },
                                contentDescription = null,
                            )
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when (Tab.entries[tab]) {
            Tab.MEDIA -> MediaScreen(
                hakobu, media, modifier,
                onSeeAll = { tab = Tab.DOWNLOADS.ordinal },
                onSignInToX = { signingInToX = true },
                onFileLink = { text ->
                    grabber.appendText(text)
                    tab = Tab.LINKS.ordinal
                },
            )
            Tab.LINKS -> GrabberScreen(hakobu, grabber, modifier, readTorrent, onStarted = { tab = Tab.DOWNLOADS.ordinal })
            Tab.SEARCH -> SearchScreen(
                hakobu, search, modifier,
                onHosterLinks = { text -> grabber.appendText(text); tab = Tab.LINKS.ordinal },
                onStarted = { tab = Tab.DOWNLOADS.ordinal },
            )
            Tab.DOWNLOADS -> DownloadsScreen(
                hakobu, modifier,
                onAddLinks = { tab = Tab.LINKS.ordinal },
                onPaste = {
                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (text.isNullOrBlank() || LinkParser.parse(text).isEmpty()) {
                        android.widget.Toast.makeText(context, "Copy a magnet or link first", android.widget.Toast.LENGTH_SHORT).show()
                    } else takeText(text)
                },
                onOpenTorrent = { pickTorrent.launch(arrayOf("application/x-bittorrent", "application/octet-stream")) },
            )
            Tab.SETTINGS -> SettingsScreen(hakobu, modifier, onSignInToX = { signingInToX = true })
        }
    }
}

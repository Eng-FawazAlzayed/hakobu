package app.hakobu.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.hakobu.android.Hakobu
import app.hakobu.core.DownloadItem
import app.hakobu.core.MediaKind
import app.hakobu.core.MediaNamer
import app.hakobu.core.ScrapeGuess
import app.hakobu.core.ScrapeSource
import app.hakobu.core.Status
import kotlinx.coroutines.launch

/** A finished download with videos in it (not a YouTube-style media download) can be renamed for a library. */
fun canScrape(item: DownloadItem, all: List<DownloadItem>): Boolean {
    if (item.status != Status.COMPLETED || item.kind == app.hakobu.core.LinkKind.MEDIA) return false
    val names = item.savedFiles.map { it.name } + listOfNotNull(item.filename, item.name) +
        item.childIds.mapNotNull { id -> all.find { it.id == id }?.let { c -> c.filename ?: c.name } }
    return names.any { MediaNamer.isVideo(it) }
}

private sealed interface Stage {
    data object Loading : Stage
    data class Review(val source: ScrapeSource) : Stage
    data class Renaming(val done: Int, val total: Int, val current: String) : Stage
    data class Done(val root: String, val left: Int) : Stage
    data class Failed(val message: String) : Stage
}

/**
 * "Make scrapable": first a window that explains what happens and shows the new names (editable when the
 * guess is unsure), then a progress window while the files move.
 */
@Composable
fun ScrapeDialog(hakobu: Hakobu, item: DownloadItem, onDismiss: () -> Unit) {
    var stage by remember { mutableStateOf<Stage>(Stage.Loading) }
    var guess by remember { mutableStateOf<ScrapeGuess?>(null) }
    var title by remember { mutableStateOf("") }
    var year by remember { mutableStateOf("") }
    var season by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(MediaKind.MOVIE) }

    LaunchedEffect(item.id) {
        val found = hakobu.scrapeGuess(item.id)
        if (found == null) stage = Stage.Failed("The files of this download aren't there any more.") else {
            val (source, g) = found
            guess = g
            title = g.title
            year = g.year?.toString().orEmpty()
            season = g.season?.toString().orEmpty()
            kind = g.kind
            stage = Stage.Review(source)
        }
    }

    when (val s = stage) {
        Stage.Loading -> AlertDialog(
            onDismissRequest = onDismiss,
            icon = { Icon(Icons.Filled.AutoFixHigh, null, tint = HakobuGold) },
            title = { Text("Make scrapable") },
            text = { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text("  Reading the files…") } },
            confirmButton = {},
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )

        is Stage.Review -> {
            val g = guess!!
            val edited = g.copy(kind = kind, title = title.trim().ifEmpty { g.title }, year = year.trim().toIntOrNull(), season = season.trim().toIntOrNull() ?: g.season)
            val plan = MediaNamer.plan(s.source.base, s.source.files, edited)
            AlertDialog(
                onDismissRequest = onDismiss,
                icon = { Icon(Icons.Filled.AutoFixHigh, null, tint = HakobuGold) },
                title = { Text("Make scrapable") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "This renames the folder and the files inside it so Plex, Jellyfin and other media apps recognize them. " +
                                "Subtitles follow their video. Nothing is deleted.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (g.ambiguous && g.reason != null) Row(verticalAlignment = Alignment.Top) {
                            Icon(Icons.Filled.Info, null, tint = HakobuGold, modifier = Modifier.size(18.dp).padding(top = 2.dp))
                            Text("  ${g.reason}", style = MaterialTheme.typography.bodySmall, color = HakobuGold)
                        }
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf(MediaKind.MOVIE to "Movie", MediaKind.SHOW to "TV show").forEachIndexed { i, (k, label) ->
                                SegmentedButton(selected = kind == k, onClick = { kind = k }, shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
                            }
                        }
                        OutlinedTextField(title, { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                year, { year = it.filter(Char::isDigit).take(4) }, label = { Text("Year") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                            )
                            if (kind == MediaKind.SHOW && g.season != null) OutlinedTextField(
                                season, { season = it.filter(Char::isDigit).take(2) }, label = { Text("Season") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                            )
                        }
                        Text("New names", style = MaterialTheme.typography.titleSmall)
                        Column(Modifier.heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (plan.steps.isEmpty()) Text("Everything already has the right name.", style = MutedSmall)
                            plan.steps.take(12).forEach { step ->
                                Column {
                                    Text(step.file.name, style = MutedSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "→ " + "${step.folder}/${step.name}".removePrefix("${s.source.base}/"),
                                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (plan.steps.size > 12) Text("…and ${plan.steps.size - 12} more", style = MutedSmall)
                            if (plan.unmatched.isNotEmpty()) Text("${plan.unmatched.size} file(s) without an episode number stay as they are.", style = MutedSmall)
                        }
                    }
                },
                confirmButton = {
                    Button(enabled = plan.steps.isNotEmpty(), onClick = {
                        stage = Stage.Renaming(0, plan.steps.size, plan.steps.first().name)
                        hakobu.scope.launch {
                            try {
                                hakobu.manager.rename(item.id, plan) { done, total ->
                                    stage = Stage.Renaming(done, total, plan.steps.getOrNull(done)?.name ?: "")
                                }
                                stage = Stage.Done(plan.root.removePrefix("${s.source.base}/"), plan.unmatched.size)
                            } catch (e: Exception) {
                                stage = Stage.Failed(e.message ?: "Renaming stopped.")
                            }
                        }
                    }) { Text(if (plan.steps.size == 1) "Rename 1 file" else "Rename ${plan.steps.size} files") }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
            )
        }

        is Stage.Renaming -> AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text("Renaming…") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LinearProgressIndicator(
                        progress = { if (s.total == 0) 0f else s.done.toFloat() / s.total },
                        modifier = Modifier.fillMaxWidth(),
                        color = HakobuGold,
                    )
                    Text("${s.done} of ${s.total}", style = MaterialTheme.typography.bodyMedium)
                    if (s.current.isNotEmpty()) Text(s.current, style = MutedSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            },
            confirmButton = {},
        )

        is Stage.Done -> AlertDialog(
            onDismissRequest = onDismiss,
            icon = { Icon(Icons.Filled.CheckCircle, null, tint = DeviceGreen) },
            title = { Text("Ready for your library") },
            text = {
                Text(
                    "Saved as \"${s.root}\"." + if (s.left > 0) " ${s.left} file(s) without an episode number were left as they were." else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = { Button(onClick = onDismiss) { Text("Done") } },
        )

        is Stage.Failed -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Couldn't rename") },
            text = { Text(s.message) },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        )
    }
}

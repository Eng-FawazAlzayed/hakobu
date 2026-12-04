package app.hakobu.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hakobu.core.DownloadItem
import app.hakobu.core.Status

internal val DeviceGreen = Color(0xFF4CC38A)

/**
 * A torrent on its way to the phone: one card, two bars. The top bar is the debrid service fetching it into its
 * cloud; the bottom bar is this device downloading the files, which starts the moment they're ready.
 */
@Composable
fun TorrentCard(item: DownloadItem, onPause: () -> Unit, onResume: () -> Unit, onDetails: () -> Unit) {
    val cloudDone = item.isPackage || item.remoteProgress >= 1.0
    val failedInCloud = item.status == Status.FAILED && !item.isPackage
    Card(
        onClick = onDetails,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f).padding(top = 2.dp)) {
                    Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        summary(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.status == Status.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when (item.status) {
                    Status.ACTIVE, Status.QUEUED, Status.RESOLVING -> IconButton(onClick = onPause) { Icon(Icons.Filled.Pause, "Pause") }
                    Status.PAUSED -> IconButton(onClick = onResume) { Icon(Icons.Filled.PlayArrow, "Resume") }
                    Status.FAILED -> IconButton(onClick = onResume) { Icon(Icons.Filled.Refresh, "Retry") }
                    Status.COMPLETED, Status.HANDED_OFF -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.TaskAlt, "Done", tint = DeviceGreen)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Column(Modifier.padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Lane(
                    icon = if (cloudDone) Icons.Filled.CloudDone else Icons.Filled.Cloud,
                    label = item.via.label,
                    detail = cloudDetail(item),
                    progress = if (cloudDone) 1f else item.remoteProgress.toFloat(),
                    indeterminate = item.status == Status.RESOLVING && item.remoteProgress <= 0.0,
                    color = MaterialTheme.colorScheme.primary,
                    dim = failedInCloud,
                )
                Lane(
                    icon = Icons.Filled.PhoneAndroid,
                    label = "This device",
                    detail = deviceDetail(item),
                    progress = item.deviceProgress.toFloat(),
                    indeterminate = item.isPackage && item.status == Status.ACTIVE && item.deviceSize == null,
                    color = DeviceGreen,
                    dim = !item.isPackage,
                )
            }
        }
    }
}

@Composable
private fun Lane(icon: ImageVector, label: String, detail: String, progress: Float, indeterminate: Boolean, color: Color, dim: Boolean) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(20.dp).clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = if (dim) 0.10f else 0.18f)),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, null, Modifier.size(13.dp), tint = if (dim) MaterialTheme.colorScheme.onSurfaceVariant else color) }
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.width(8.dp))
            Text(
                detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
            )
        }
        Spacer(Modifier.height(6.dp))
        val m = Modifier.fillMaxWidth().height(6.dp)
        if (indeterminate) LinearProgressIndicator(m, color = color, trackColor = track, strokeCap = StrokeCap.Round)
        else LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = m,
            color = if (dim) color.copy(alpha = 0.35f) else color,
            trackColor = track,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
    }
}

private fun pct(p: Double) = "${(p * 100).toInt()}%"

/** Debrid states in plain words (Real-Debrid and TorBox names). */
fun cloudState(state: String?): String = when (state?.lowercase()) {
    null, "" -> "Starting"
    "magnet_conversion", "metadl", "checkingresumedata" -> "Reading the magnet"
    "waiting_files_selection" -> "Choosing files"
    "queued" -> "Queued"
    "downloading" -> "Downloading"
    "compressing" -> "Packing"
    "uploading" -> "Finishing"
    "downloaded", "cached", "ready", "completed", "uploading (completed)" -> "Ready"
    "stalled (no seeds)", "stalled" -> "Stalled: no seeders"
    "paused" -> "Paused"
    else -> state.replaceFirstChar { it.uppercase() }
}

private fun cloudDetail(item: DownloadItem): String {
    if (item.isPackage || item.remoteProgress >= 1.0) return "Ready"
    return when (item.status) {
        Status.QUEUED -> "Waiting"
        Status.PAUSED -> "Paused" + if (item.remoteProgress > 0) " · ${pct(item.remoteProgress)}" else ""
        Status.FAILED -> "Failed"
        else -> buildList {
            add(cloudState(item.remoteState))
            if (item.remoteProgress > 0) add(pct(item.remoteProgress))
            if (item.speed > 0) add(formatSpeed(item.speed))
        }.joinToString(" · ")
    }
}

private fun deviceDetail(item: DownloadItem): String {
    if (!item.isPackage) return if (item.status == Status.FAILED) "—" else "Starts when ${item.via.label} is ready"
    val size = item.deviceSize
    return when (item.status) {
        Status.COMPLETED -> "Saved · ${formatBytes(size ?: item.deviceDownloaded)}"
        Status.PAUSED -> "Paused · ${pct(item.deviceProgress)}"
        Status.FAILED -> "Stopped · ${pct(item.deviceProgress)}"
        else -> buildList {
            if (size != null) add(pct(item.deviceProgress))
            if (item.deviceSpeed > 0) add(formatSpeed(item.deviceSpeed))
            if (size != null) formatEta(size - item.deviceDownloaded, item.deviceSpeed)?.let { add(it) }
        }.joinToString(" · ").ifEmpty { "Starting" }
    }
}

private fun summary(item: DownloadItem): String {
    if (item.status == Status.FAILED) return item.error ?: "Failed"
    return buildList {
        if (item.isPackage) {
            add("${item.fileCount} file${if (item.fileCount == 1) "" else "s"}")
            item.deviceSize?.let { add(if (item.status == Status.COMPLETED) formatBytes(it) else "${formatBytes(item.deviceDownloaded)} of ${formatBytes(it)}") }
            if (item.status == Status.COMPLETED) add(app.hakobu.android.MediaStoreFileStore.label(item.location))
        } else {
            add("Torrent")
            if (item.status == Status.RESOLVING) add("sent to ${item.via.label}")
        }
    }.joinToString(" · ")
}

/** A torrent downloading over BitTorrent on the device: one bar, with peers. */
@Composable
fun P2pCard(item: DownloadItem, onPause: () -> Unit, onResume: () -> Unit, onDetails: () -> Unit) {
    Card(
        onClick = onDetails,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f).padding(top = 2.dp)) {
                    Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(2.dp))
                    val sub = when (item.status) {
                        Status.FAILED -> item.error ?: "Failed"
                        Status.COMPLETED -> "${item.fileCount} file${if (item.fileCount == 1) "" else "s"} · ${formatBytes(item.size)} · ${app.hakobu.android.MediaStoreFileStore.label(item.location)}"
                        else -> listOfNotNull("Torrent", item.size?.let { "${formatBytes(item.downloaded)} of ${formatBytes(it)}" }).joinToString(" · ")
                    }
                    Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = if (item.status == Status.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when (item.status) {
                    Status.ACTIVE, Status.QUEUED, Status.RESOLVING -> IconButton(onClick = onPause) { Icon(Icons.Filled.Pause, "Pause") }
                    Status.PAUSED -> IconButton(onClick = onResume) { Icon(Icons.Filled.PlayArrow, "Resume") }
                    Status.FAILED -> IconButton(onClick = onResume) { Icon(Icons.Filled.Refresh, "Retry") }
                    Status.COMPLETED, Status.HANDED_OFF -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.TaskAlt, "Done", tint = DeviceGreen)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Column(Modifier.padding(end = 10.dp)) {
                val total = item.size
                val detail = when (item.status) {
                    Status.COMPLETED -> "Saved"
                    Status.PAUSED -> "Paused · ${pct(item.progress)}"
                    Status.QUEUED -> "Waiting"
                    Status.FAILED -> "Stopped"
                    else -> when (item.remoteState) {
                        "metadata" -> "Finding peers · ${item.peers} connected"
                        "checking" -> "Checking files"
                        "saving" -> "Moving to ${app.hakobu.android.MediaStoreFileStore.label(item.location)}"
                        else -> buildList {
                            if (total != null) add(pct(item.progress))
                            if (item.speed > 0) add(formatSpeed(item.speed))
                            add("${item.peers} peers (${item.seeds} seeds)")
                            if (total != null) formatEta(total - item.downloaded, item.speed)?.let { add(it) }
                        }.joinToString(" · ")
                    }
                }
                Lane(
                    icon = Icons.Filled.PhoneAndroid,
                    label = "BitTorrent",
                    detail = detail,
                    progress = item.progress.toFloat(),
                    indeterminate = item.status == Status.ACTIVE && (total == null || item.remoteState == "checking" || item.remoteState == "saving"),
                    color = DeviceGreen,
                    dim = false,
                )
            }
        }
    }
}

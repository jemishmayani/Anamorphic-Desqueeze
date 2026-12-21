package com.desqueeze.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/* ------------------------------------------------------------------ 1. Clips */

@Composable
fun ClipsStep(st: AppState, panes: Panes, onPick: () -> Unit, onAdd: () -> Unit) {
    val c = MaterialTheme.colorScheme
    // "Change clips" replaces the whole batch: ask first when that would lose several clips or any edits.
    var confirmReplace by remember { mutableStateOf(false) }
    val change: () -> Unit = { if (st.videos.size > 1 || st.hasClipEdits) { confirmReplace = true } else onPick() }
    if (confirmReplace) AlertDialog(
        onDismissRequest = { confirmReplace = false },
        title = { Text(if (st.videos.size > 1) "Replace all ${st.videos.size} clips?" else "Replace this clip?") },
        text = { Text(if (st.hasClipEdits) "Edits will be lost. To keep them, add clips instead." else "To keep the clips you have, add clips instead.") },
        confirmButton = { TextButton(onClick = { confirmReplace = false; onPick() }) { Text("Replace") } },
        dismissButton = { Row {
            TextButton(onClick = { confirmReplace = false }) { Text("Cancel") }
            TextButton(onClick = { confirmReplace = false; onAdd() }) { Text("Add clips") }
        } },
    )
    if (st.videos.isEmpty()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp)
            .then(if (panes.wide) Modifier.widthIn(max = 720.dp) else Modifier), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (st.importing != null) ImportProgress(st) else EmptyPreview(onPick)
            Row(verticalAlignment = Alignment.Top) {
                Icon(AppIcons.Info, null, Modifier.size(16.dp).padding(top = 1.dp), tint = c.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text("Tip: in your gallery, select clips, tap Share and choose De-Squeeze to open them here directly.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            OutlinedButton(onClick = { st.screen = Screen.Photos }, Modifier.fillMaxWidth().height(52.dp), shape = androidx.compose.foundation.shape.CircleShape) {
                Icon(AppIcons.Aspect, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("De-squeeze photos")
            }
        }
    } else TwoPane(panes, left = {
        ImportProgress(st)
        Section(if (st.videos.size == 1) "Your clip" else "${st.videos.size} clips", trailing = {
            TextButton(onClick = onAdd, enabled = !st.busy) { Text("Add clips") }
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                st.videos.forEachIndexed { i, v ->
                    ClipRow(v, selected = i == st.selected, num = if (st.videos.size > 1) i + 1 else 0, onClick = { st.selected = i },
                        onRemove = if (st.busy) null else ({
                            st.removeVideo(i)
                        }))
                }
            }
            if (st.videos.size > 1) Text("Each clip can have its own squeeze, trim and export method in the next steps.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
        TextButton(onClick = { st.screen = Screen.Photos }, enabled = !st.busy) {
            Icon(AppIcons.Aspect, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("De-squeeze photos")
        }
    }, right = {
        st.videos.getOrNull(st.selected)?.let { FootageCard(st, it, enabled = !st.busy, onChange = change) }
    })
}

@Composable
fun ClipRow(v: VideoInfo, selected: Boolean, num: Int = 0, onClick: () -> Unit, onRemove: (() -> Unit)?) {
    val c = MaterialTheme.colorScheme
    val border = if (selected) c.primary else c.outlineVariant
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surfaceContainer)
        .border(if (selected) 1.5.dp else 1.dp, border, RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
            val img = remember(v.thumb) { v.thumb?.asImageBitmap() }
            if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(AppIcons.Fps, null, tint = Color.White.copy(alpha = 0.4f))
            Box(Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.6f))
                .padding(horizontal = 5.dp, vertical = 1.dp)) {
                Text(fmtDuration(v.durationMs), style = MaterialTheme.typography.labelSmall.merge(Mono), color = Color.White)
            }
            if (num > 0) Box(Modifier.align(Alignment.TopStart).padding(4.dp).size(20.dp).clip(CircleShape)
                .background(if (selected) c.primary else Color.Black.copy(alpha = 0.65f)), contentAlignment = Alignment.Center) {
                Text("$num", style = MaterialTheme.typography.labelSmall, color = if (selected) c.onPrimary else Color.White)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(v.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(clipFacts(v), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 2)
            v.footage.camera?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1) }
        }
        if (onRemove != null) IconButton(onClick = onRemove) { Icon(AppIcons.Cross, "Remove ${v.name}", Modifier.size(16.dp), tint = c.onSurfaceVariant) }
    }
}

fun resolutionName(w: Int, h: Int): String {
    val long = maxOf(w, h); val short = minOf(w, h)
    return when {
        long >= 7680 -> "8K"; long >= 5120 -> "${long / 1000}K"; long >= 3840 || short >= 2160 -> "4K"
        short >= 1440 -> "2.7K"; short >= 1080 -> "1080p"; short >= 720 -> "720p"; else -> "${w}×$h"
    }
}

fun clipFacts(v: VideoInfo) = listOfNotNull(
    resolutionName(v.displayW, v.displayH), "${v.bitDepth}-bit",
    lookLabel(v.footage.gamma),
    if (v.fps > 0) fmtFps(v.fps) else null,
).joinToString(" • ")

/** Thumbnail strip to switch the clip being previewed/inspected. Optional caption under each (e.g. its export method). */
@Composable
fun ClipSwitcher(st: AppState, caption: ((VideoInfo) -> String?)? = null) {
    if (st.videos.size < 2) return
    val c = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Clip ${st.selected + 1} of ${st.videos.size}. Tap to switch.", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(st.videos.size) { i ->
                val v = st.videos[i]; val sel = i == st.selected
                Column(Modifier.width(96.dp).clip(RoundedCornerShape(12.dp)).clickable(enabled = !st.busy) { st.selected = i }) {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Color.Black)
                        .border(if (sel) 2.dp else 1.dp, if (sel) c.primary else c.outlineVariant, RoundedCornerShape(12.dp))) {
                        val img = remember(v.thumb) { v.thumb?.asImageBitmap() }
                        if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        Box(Modifier.align(Alignment.TopStart).padding(4.dp).size(18.dp).clip(CircleShape)
                            .background(if (sel) c.primary else Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                            Text("${i + 1}", style = MaterialTheme.typography.labelSmall, color = if (sel) c.onPrimary else Color.White)
                        }
                    }
                    Text(caption?.invoke(v) ?: v.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (sel) c.onSurface else c.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, start = 2.dp))
                }
            }
        }
    }
}

/** Determinate progress while clips are being read (thumbnails, log/HDR analysis). */
@Composable
fun ImportProgress(st: AppState) {
    val imp = st.importing ?: return
    val (done, total) = imp
    val p by androidx.compose.animation.core.animateFloatAsState(if (total > 0) done / total.toFloat() else 0f, label = "import")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(if (total > 1) "Reading clip ${minOf(done + 1, total)} of $total…" else "Reading clip…", style = MaterialTheme.typography.bodyMedium)
        }
        LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)))
        Text("Checking codec, color and log/HDR, and sampling a few frames.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

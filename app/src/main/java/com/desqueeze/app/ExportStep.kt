package com.desqueeze.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* ------------------------------------------------------------------ 4. Export */

@Composable
fun ExportStep(st: AppState, settings: Settings, exporter: Exporter, panes: Panes) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val v = st.videos.getOrNull(st.selected) ?: return
    val key = v.uri.toString()
    // Everything the recommendations, estimates and compatibility depend on. Copied only when one of them changes
    // (derivedStateOf), not on every recomposition, and compared by content so an unrelated change doesn't restart them.
    val deps by remember(st) { derivedStateOf(structuralEqualityPolicy()) {
        listOf<Any?>(st.clipFormat.toMap(), st.clipFill.toMap(), st.clipRes.toMap(), st.videos, st.clipSqueeze.toMap(), st.tagPolicy.toMap(),
            st.clipOrientation.toMap(), st.clipDirection.toMap(), st.clipLut.toMap(), st.clipStrength.toMap(), st.clipColor.toMap(), st.clipCrop.toMap(),
            st.codec, st.quality, st.followRecommendation, st.mode, st.clipModes.toMap(), st.formatFill, st.clipTrim.toMap(), st.keepHdrSetting)
    } }
    val recs by produceState<Map<String, Recommendation>>(emptyMap(), deps) {
        value = withContext(Dispatchers.Default) { st.videos.associate { it.uri.toString() to recommendFor(st, exporter, it) } }
    }
    val modes = st.videos.associate { clip ->
        clip.uri.toString() to st.resolveMode(clip, st.clipModes[clip.uri.toString()] ?: if (st.followRecommendation) recs[clip.uri.toString()]?.mode ?: st.mode else st.mode)
    }
    val mode = modes[key] ?: st.mode
    // Keyed on the resolved methods too: they change when the recommendations arrive.
    val est by produceState<Map<String, Estimate>?>(null, deps, modes) {
        value = withContext(Dispatchers.Default) {
            st.videos.associate { clip ->
                clip.uri.toString() to estimate(ctx, exporter, settings, clip, st.geoOf(clip),
                    modes[clip.uri.toString()] ?: st.mode, st.lengthMs(clip), st.formatOf(clip), st.resOf(clip))
            }
        }
    }
    fun setMode(m: ExportMode) { st.clipModes[key] = m; st.formatSwitch = null }

    val compat by produceState<CompatReport?>(null, key, mode, deps) {
        value = withContext(Dispatchers.Default) { compatFor(st, exporter, v, mode) }
    }
    TwoPane(panes, left = {
    ClipSwitcher(st) { clip ->
        val f = st.formatOf(clip)
        val m = modes[clip.uri.toString()] ?: st.mode
        if (m != ExportMode.REENCODE) st.methodLabel(clip, m) + (if (f != OutFormat.ORIGINAL) " ✗ ${f.short}" else "")
        else "Re-encode" + if (f != OutFormat.ORIGINAL) " ${f.short}" else ""
    }

    recs[key]?.let { rec -> RecommendationCard(rec, mode, enabled = !st.busy) { m ->
        setMode(m)
        if (m != ExportMode.REENCODE && st.formatOf(v) != OutFormat.ORIGINAL) { st.clipFormat.remove(key); st.formatSwitch = null }
    } }
        ?: LinearProgressIndicator(Modifier.fillMaxWidth())


    Section(if (st.videos.size > 1) "Export method for this clip" else "Export method") {
        MethodToggle(mode, if (st.hasEdits(v)) st.methodLabel(v, ExportMode.TAGGED) else null, enabled = !st.busy) { setMode(it) }
        Spacer(Modifier.height(8.dp))
        Text(when (mode) {
            ExportMode.LOSSLESS ->
                "Copies your file untouched and tags its pixel aspect ratio, like setting it in DaVinci Resolve. Editors and players like Resolve, Premiere, Final Cut and VLC show it wide; a few apps and social sites ignore the tag. " +
                    "Add a LUT, colour changes or an edge crop and this becomes Tagged, which bakes them in at full resolution."
            ExportMode.REENCODE ->
                "Renders new pixels so every app shows it de-squeezed${if (st.hasEdits(v)) ", with ${st.editsPhrase(v)} baked in" else ""}. Slower and re-compressed."
            ExportMode.TAGGED ->
                "Lossless can't change pixels, so this clip is re-encoded in its own pixel grid with ${st.editsPhrase(v)} baked in, then tagged like Lossless. " +
                    "Nothing is lost to this phone's encoder size limit. For editing: Resolve, Premiere, Final Cut and VLC show it wide; " +
                    "phone galleries and social apps may show it squeezed, so use Re-encode for sharing. Original frame only (no formats). " +
                    "Undo the edits for an untouched Lossless copy."
        },
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        if (st.videos.size > 1) Row(Modifier.padding(top = 4.dp)) {
            TextButton(onClick = { st.videos.forEach { st.clipModes[it.uri.toString()] = mode } }, enabled = !st.busy) {
                Text("Use ${if (mode == ExportMode.REENCODE) "Re-encode" else "Lossless / Tagged"} for all")
            }
            TextButton(onClick = { st.clipModes.clear() }, enabled = !st.busy && st.clipModes.isNotEmpty()) { Text("Reset to recommended") }
        }
        AnimatedVisibility(mode != ExportMode.LOSSLESS) {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PickerRow("Quality", st.quality.label, Quality.entries.map { it.label }, enabled = !st.busy) {
                    st.quality = Quality.entries[it]; settings.quality = st.quality }
                PickerRow("Codec", if (st.codec == Codec.HEVC) "HEVC" else "H.264", Codec.entries.map { it.label }, enabled = !st.busy) {
                    st.codec = Codec.entries[it]; settings.codec = st.codec }
            }
        }
    }

    FormatSection(st, settings, v, st.geoOf(v), mode, modes)
    }, right = {
    compat?.let { CompatibilityCard(it) }
    Section("Estimate") {
        val all = est
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surfaceContainer)
            .border(1.dp, c.outlineVariant, RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val e = all?.get(key)
            if (all == null || e == null) LoadingRow("Calculating size and time…")
            else {
                if (st.videos.size > 1) Text("This clip", style = MaterialTheme.typography.labelMedium, color = c.primary)
                EstRow("Output", "${e.outW} × ${e.outH}")
                EstRow("Output size", "≈ " + fmtSize(e.bytes))
                EstRow("Processing time", fmtEta(e.seconds))
                if (mode != ExportMode.LOSSLESS) {
                    val full = e.scaledNote == null
                    Row(verticalAlignment = Alignment.Top) {
                        StatusIcon(if (full) Status.OK else Status.WARN)
                        Spacer(Modifier.width(8.dp))
                        Text(when {
                                full && mode == ExportMode.TAGGED -> "Every pixel kept; shown ${st.geoOf(v).ratioLabel()} through the tag."
                                full -> "This phone's encoder handles the full size."
                                mode == ExportMode.REENCODE && st.formatOf(v) == OutFormat.ORIGINAL -> e.scaledNote + if (st.hasEdits(v)) " ${st.methodLabel(v, ExportMode.TAGGED)} keeps full resolution." else " Lossless keeps full resolution."
                                else -> e.scaledNote + " Lossless keeps full resolution."
                            },
                            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                    }
                }
                if (st.videos.size > 1) {
                    HorizontalDivider(color = c.outlineVariant)
                    val counts = ExportMode.entries.mapNotNull { m -> modes.values.count { it == m }.takeIf { it > 0 }?.let { "$it ${m.label}" } }
                    Text("All ${st.videos.size} clips (${counts.joinToString(", ")})", style = MaterialTheme.typography.labelMedium, color = c.primary)
                    EstRow("Total size", "≈ " + fmtSize(all.values.sumOf { it.bytes }))
                    EstRow("Total time", fmtEta(all.values.sumOf { it.seconds }))
                }
                Text("Estimates" + if (Speed.learned(ctx)) ", based on this phone's previous exports." else "; they get more accurate after your first export.",
                    style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
            }
        }
    }
    AnimatedVisibility(st.results.isNotEmpty()) { Results(st.results, settings.folder) }
    })
}

/** Social-ready output frames (Re-encode): fit with black bars or crop to fill, with a live mini preview. */
@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun FormatSection(st: AppState, settings: Settings, v: VideoInfo, g: Geometry, mode: ExportMode, modes: Map<String, ExportMode>) {
    val c = MaterialTheme.colorScheme
    val key = v.uri.toString()
    val format = st.formatOf(v)
    val fill = st.fillOf(v)

    /** Sets [f] on [clips]. A format needs new pixels, so any of them in Lossless are moved to Re-encode (with Undo). */
    fun choose(f: OutFormat, clips: List<VideoInfo>) {
        val switched = LinkedHashMap<String, Pair<ExportMode?, OutFormat>>()
        clips.forEach { clip ->
            val k = clip.uri.toString()
            val before = st.formatOf(clip)
            if (f == OutFormat.ORIGINAL) st.clipFormat.remove(k) else st.clipFormat[k] = f
            if (f != OutFormat.ORIGINAL && modes[k] != ExportMode.REENCODE) {
                switched[k] = st.clipModes[k] to before
                st.clipModes[k] = ExportMode.REENCODE
            }
        }
        st.formatSwitch = if (switched.isEmpty()) null else FormatSwitch(f, switched)
    }

    Section(if (st.videos.size > 1) "Format for this clip" else "Format") {
        // Icon tiles in two rows: cinema frames (wide, letterboxed shapes) and social frames (drawn in their real shape).
        val cinemaIcons = remember { OutFormat.entries.filter { it.cinema }.associateWith { AppIcons.frameLines(it.aspect) } }
        @Composable fun tileRow(title: String, list: List<OutFormat>) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp, top = 2.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                list.forEach { f ->
                    val (icon, sub) = when (f) {
                        OutFormat.ORIGINAL -> AppIcons.FormatWide to "Original"
                        OutFormat.SCOPE -> cinemaIcons.getValue(f) to "Scope"
                        OutFormat.UNIVISIUM -> cinemaIcons.getValue(f) to "2:1"
                        OutFormat.FLAT -> cinemaIcons.getValue(f) to "Flat"
                        OutFormat.YOUTUBE -> AppIcons.Format169 to "YouTube"
                        OutFormat.FEED -> AppIcons.Format45 to "Feed"
                        OutFormat.VERTICAL -> AppIcons.Format916 to "Reels"
                        OutFormat.SQUARE -> AppIcons.Format11 to "Square"
                    }
                    IconTile(icon, f.short, on = format == f, enabled = !st.busy, mono = f != OutFormat.ORIGINAL, sub = sub,
                        modifier = Modifier.weight(1f)) { choose(f, listOf(v)) }
                }
            }
        }
        tileRow("Cinema", listOf(OutFormat.ORIGINAL, OutFormat.SCOPE, OutFormat.UNIVISIUM, OutFormat.FLAT))
        Spacer(Modifier.height(8.dp))
        tileRow("Social", listOf(OutFormat.YOUTUBE, OutFormat.FEED, OutFormat.VERTICAL, OutFormat.SQUARE))

        // Resolution (per clip): Auto = the format's default (4K for cinema and YouTube, 1080p for social apps).
        if (format != OutFormat.ORIGINAL) {
            val res = st.resOf(v)
            Text("Resolution", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            Segmented(OutRes.entries.map { if (it == OutRes.AUTO) "Auto (${autoResLabel(format, g)})" else it.label }, res.ordinal, enabled = !st.busy) {
                val r = OutRes.entries[it]; if (r == OutRes.AUTO) st.clipRes.remove(key) else st.clipRes[key] = r
            }
            val size = formatSize(format, g, res)!!
            val capped = res != OutRes.AUTO && minOf(g.dispW, g.dispH) < res.px
            Text(buildString {
                append("${size.first} × ${size.second}. ")
                if (capped) append("Limited to the clip's own resolution, so nothing is upscaled. ")
                if (!format.cinema && format != OutFormat.YOUTUBE && (res == OutRes.P1440 || res == OutRes.P2160))
                    append("Instagram and TikTok show up to 1080p; higher uploads look slightly sharper after their compression but take longer.")
                else if (format == OutFormat.YOUTUBE && res != OutRes.P2160 && res != OutRes.AUTO)
                    append("YouTube streams 4K uploads at a higher quality, even to 1080p viewers.")
            }, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        }
        if (st.videos.size > 1) TextButton(onClick = {
            choose(format, st.videos)
            val r = st.resOf(v)
            st.videos.forEach { st.clipFill[it.uri.toString()] = fill; if (r == OutRes.AUTO) st.clipRes.remove(it.uri.toString()) else st.clipRes[it.uri.toString()] = r }
        },
            enabled = !st.busy, modifier = Modifier.padding(top = 2.dp)) { Text("Use ${format.short} for all clips") }

        // Amber notice: we changed the export method for them, and say why (with Undo).
        st.formatSwitch?.let { sw ->
            if (sw.previous.isNotEmpty()) Notice(
                color = Warm, icon = AppIcons.Warn,
                title = if (sw.previous.size == 1) "Switched to Re-encode" else "Switched ${sw.previous.size} clips to Re-encode",
                text = "Only Re-encode can reframe into ${sw.format.short}; Lossless and Tagged always keep the original wide frame. " +
                    "Re-encode makes new pixels" + if (st.tenBitOn) "; 10-bit log stays 10-bit (HEVC)." else ", so 10-bit log becomes 8-bit.",
                action = "Undo",
            ) {
                sw.previous.forEach { (k, prev) ->
                    if (prev.first == null) st.clipModes.remove(k) else st.clipModes[k] = prev.first!!
                    if (prev.second == OutFormat.ORIGINAL) st.clipFormat.remove(k) else st.clipFormat[k] = prev.second
                }
                st.formatSwitch = null
            }
        }

        // Red conflict: Lossless or Tagged is selected AND a format is set (e.g. after "Use Lossless for all").
        if (mode != ExportMode.REENCODE && format != OutFormat.ORIGINAL) Notice(
            color = c.error, icon = AppIcons.Cross,
            title = "${format.short} can't be made in ${mode.label}",
            text = (if (mode == ExportMode.LOSSLESS) "Lossless copies the original pixels" else "Tagged keeps the clip's own frame and only tags it wide") +
                ", so this clip would export in its original wide frame, not ${format.short}.",
            action = "Switch to Re-encode", secondary = "Use Wide",
            onSecondary = { st.clipFormat.remove(key); st.formatSwitch = null },
        ) { st.clipModes[key] = ExportMode.REENCODE; st.formatSwitch = null }

        Spacer(Modifier.height(8.dp))
        if (format == OutFormat.ORIGINAL) {
            Text("Keeps the full de-squeezed frame. Pick 16:9, 4:5, 9:16 or 1:1 to make a file ready for YouTube, Instagram, Reels, Shorts or TikTok (uses Re-encode).",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        } else {
            val size = formatSize(format, g, st.resOf(v))!!
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconTile(AppIcons.FitBars, "Fit", on = !fill, enabled = !st.busy, sub = "Whole picture, black bars",
                    modifier = Modifier.weight(1f)) { st.clipFill[key] = false; st.formatFill = false; settings.formatFill = false }
                IconTile(AppIcons.FillCrop, "Fill", on = fill, enabled = !st.busy, sub = "Fills the frame, crops sides",
                    modifier = Modifier.weight(1f)) { st.clipFill[key] = true; st.formatFill = true; settings.formatFill = true }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FormatPreview(v, g, format, fill, Modifier.width(if (format.aspect >= 1f) 140.dp else 92.dp))
                Spacer(Modifier.width(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${size.first} × ${size.second}", style = MaterialTheme.typography.titleMedium.merge(Mono))
                    Text("For ${format.where}.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                    Text(if (fill) "Crops the sides to fill the frame: ${fillKeepsPercent(g, format)}% of the picture is kept."
                        else "The whole wide picture fits, with black bars.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
            }
        }
    }
}

/** Mini mock-up of the chosen frame with the clip's thumbnail fitted or cropped, at its de-squeezed shape. */
@Composable
fun FormatPreview(v: VideoInfo, g: Geometry, f: OutFormat, fill: Boolean, modifier: Modifier = Modifier) {
    // Turned like the export when the orientation was changed here.
    val img = remember(v.thumb, g.extraRotation) { v.thumb?.let { t ->
        if (g.extraRotation % 360 == 0) t else android.graphics.Bitmap.createBitmap(t, 0, 0, t.width, t.height,
            android.graphics.Matrix().apply { postRotate(g.extraRotation.toFloat()) }, true) }?.asImageBitmap() }
    val c = MaterialTheme.colorScheme
    androidx.compose.foundation.Canvas(modifier.aspectRatio(f.aspect).clip(RoundedCornerShape(8.dp)).background(Color.Black)
        .border(1.dp, c.outlineVariant, RoundedCornerShape(8.dp))) {
        val W = size.width; val H = size.height; val pic = g.outRatio; val frame = W / H
        val (w, h) = if ((pic > frame) != fill) W to W / pic else H * pic to H
        val dst = androidx.compose.ui.unit.IntSize(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1))
        val off = androidx.compose.ui.unit.IntOffset(((W - w) / 2).toInt(), ((H - h) / 2).toInt())
        if (img != null) drawImage(img, dstOffset = off, dstSize = dst)
        else drawRect(c.primary.copy(alpha = 0.35f), topLeft = Offset(off.x.toFloat(), off.y.toFloat()), size = androidx.compose.ui.geometry.Size(w, h))
    }
}

@Composable
fun CompatibilityCard(r: CompatReport) {
    val c = MaterialTheme.colorScheme
    val tint = when (r.worst) { Status.OK -> Color(0xFF5BD68A); Status.WARN -> Warm; Status.NO -> c.error }
    Section("Compatibility", trailing = { StatusIcon(r.worst, 20) }) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surfaceContainer)
            .border(1.dp, if (r.worst == Status.OK) c.outlineVariant else tint.copy(alpha = 0.6f), RoundedCornerShape(16.dp)).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            r.rows.filter { it.first != "Result" }.forEach { (k, value) ->
                Column {
                    Text(k, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.bodyMedium.merge(Mono))
                }
            }
            HorizontalDivider(color = c.outlineVariant)
            Text("Result", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
            if (r.issues.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                StatusIcon(Status.OK); Spacer(Modifier.width(8.dp)); Text("Ready. No problems found.", style = MaterialTheme.typography.bodyMedium)
            }
            r.issues.sortedByDescending { it.first.ordinal }.forEach { (status, text) ->
                Row(verticalAlignment = Alignment.Top) {
                    StatusIcon(status); Spacer(Modifier.width(8.dp)); Text(text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** Shown when Export is pressed and some clips have warnings: nothing starts until you confirm. */
@Composable
fun PreflightDialog(st: AppState, onExport: () -> Unit) {
    val list = st.preflight ?: return
    AlertDialog(
        onDismissRequest = { st.preflight = null },
        icon = { Icon(AppIcons.Warn, null, tint = Warm) },
        title = { Text("Check before exporting") },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                list.forEach { (name, r) ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        r.issues.sortedByDescending { it.first.ordinal }.forEach { (status, text) ->
                            Row(verticalAlignment = Alignment.Top) { StatusIcon(status, 16); Spacer(Modifier.width(6.dp)); Text(text, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { st.preflight = null; onExport() }) { Text("Export anyway") } },
        dismissButton = { TextButton(onClick = { st.preflight = null; st.step = Step.Export }) { Text("Review") } },
    )
}

@Composable
private fun EstRow(k: String, v: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(k, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(v, style = MaterialTheme.typography.bodyMedium.merge(Mono))
}

@Composable
fun RecommendationCard(r: Recommendation, current: ExportMode, enabled: Boolean, onUse: (ExportMode) -> Unit) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surfaceContainer)
        .border(1.dp, c.outlineVariant, RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(r.facts.joinToString("\n"), style = MaterialTheme.typography.bodySmall.merge(Mono), color = c.onSurfaceVariant)
        HorizontalDivider(color = c.outlineVariant)
        Option(AppIcons.Spark, "Recommended", r.title, r.why, highlighted = true, chosen = current == r.mode, enabled = enabled) { onUse(r.mode) }
        if (r.alt != null) Option(null, "Alternative", r.altTitle!!, r.altWhy!!, highlighted = false, chosen = current == r.alt, enabled = enabled) { onUse(r.alt) }
    }
}

@Composable
private fun Option(icon: ImageVector?, kicker: String, title: String, why: String, highlighted: Boolean, chosen: Boolean, enabled: Boolean, onUse: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(if (chosen) c.primary.copy(alpha = 0.10f) else Color.Transparent)
        .border(1.dp, if (chosen) c.primary.copy(alpha = 0.6f) else c.outlineVariant, RoundedCornerShape(14.dp))
        .clickable(enabled = enabled, onClick = onUse).padding(12.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) { Icon(icon, null, Modifier.size(14.dp), tint = if (highlighted) c.primary else c.onSurfaceVariant); Spacer(Modifier.width(6.dp)) }
                Text(kicker, style = MaterialTheme.typography.labelMedium, color = if (highlighted) c.primary else c.onSurfaceVariant)
            }
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(why, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        if (chosen) Icon(AppIcons.Check, "Selected", Modifier.size(20.dp), tint = c.primary)
        else Text("Use", style = MaterialTheme.typography.labelLarge, color = c.primary, modifier = Modifier.padding(top = 2.dp))
    }
}

/** While exporting: overall progress (never goes backwards) plus one line per clip; drag the grip to see more clips. */
@Composable
fun ExportProgressPanel(st: AppState) {
    val c = MaterialTheme.colorScheme
    // Keyed by run, so a new export starts its bar at 0 instead of animating down from the last one.
    key(st.runId) {
        val p by animateFloatAsState(st.progress, tween(250), label = "progress")
        val done = st.runs.count { it.state == RunState.DONE }
        RunPanel(st, st.runs) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(if (st.runs.size > 1) "Exporting ${st.runs.size} videos · $done done" else "Exporting",
                    style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text("${(p * 100).toInt()}%", style = MaterialTheme.typography.titleSmall.merge(Mono))
            }
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)))
            Spacer(Modifier.height(10.dp))
        }
        Text("Keeps going in the background; you can lock the phone or use other apps.",
            style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(8.dp))
        // The panel stays until the work has really stopped (a copy can take a moment to unwind), so say so.
        val cancelling = st.status == "Cancelling…"
        OutlinedButton(onClick = { ExportController.cancel(st) }, Modifier.fillMaxWidth().height(52.dp), enabled = !cancelling,
            shape = androidx.compose.foundation.shape.CircleShape) { Text(if (cancelling) "Cancelling…" else "Cancel export") }
    }
}

/** After exporting: stays until Done, so even a one-second export is clearly confirmed (and not accidentally repeated). */
@Composable
fun ExportDonePanel(st: AppState, done: ExportSummary, requestExport: (Set<android.net.Uri>) -> Unit) {
    val c = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val good = done.failed == 0
    val tint = if (good) Color(0xFF5BD68A) else Warm
    RunPanel(st, st.runs) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(tint.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(if (good) AppIcons.Check else AppIcons.Warn, null, Modifier.size(20.dp), tint = tint)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(when {
                    good && done.ok == 1 -> "Exported"
                    good -> "Exported ${done.ok} videos"
                    else -> "${done.ok} exported, ${done.failed} failed"
                }, style = MaterialTheme.typography.titleMedium)
                Text(if (done.ok > 0) "Saved to ${done.folder}. Your originals are untouched." else "Nothing was saved. Your originals are untouched.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    Spacer(Modifier.height(10.dp))
    val retry = done.failedUris.filter { u -> st.videos.any { it.uri == u } }.toSet()
    if (retry.isNotEmpty()) {
        Button(onClick = { requestExport(retry) },
            Modifier.fillMaxWidth().height(52.dp), shape = androidx.compose.foundation.shape.CircleShape) {
            Icon(AppIcons.Rotate, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
            Text(if (retry.size == 1) "Export the failed clip again" else "Export the ${retry.size} failed clips again")
        }
        Spacer(Modifier.height(10.dp))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (done.lastUri != null) OutlinedButton(onClick = {
            runCatching {
                ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(done.lastUri, "video/*")
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }, Modifier.height(52.dp), shape = androidx.compose.foundation.shape.CircleShape) {
            Icon(AppIcons.Play, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Play")
        }
        if (retry.isEmpty()) Button(onClick = { st.exportDone = null }, Modifier.weight(1f).height(52.dp), shape = androidx.compose.foundation.shape.CircleShape) { Text("Done") }
        else OutlinedButton(onClick = { st.exportDone = null }, Modifier.weight(1f).height(52.dp), shape = androidx.compose.foundation.shape.CircleShape) { Text("Done") }
    }
}

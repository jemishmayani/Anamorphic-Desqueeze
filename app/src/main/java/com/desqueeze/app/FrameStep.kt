package com.desqueeze.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/* ------------------------------------------------------------------ 2. Frame */

@Composable
fun FrameStep(st: AppState, memory: PlayheadMemory, settings: Settings, panes: Panes, previewMax: androidx.compose.ui.unit.Dp?) {
    val v = st.videos.getOrNull(st.selected) ?: return
    val g = st.geoOf(v)
    val c = MaterialTheme.colorScheme
    val trim = st.trimFor(v)
    val tools = listOf(
        Tool("Squeeze", AppIcons.Aspect, fmtSqueeze(st.squeeze)) {
            Section(if (st.videos.size > 1) "Squeeze factor for clip ${st.selected + 1}" else "Squeeze factor", trailing = {
                Text(fmtSqueeze(st.squeeze), style = MaterialTheme.typography.titleLarge.merge(Mono), color = c.primary)
            }) {
                SqueezeChips(st)
                if (st.videos.size > 1) {
                    val allSame = st.videos.all { kotlin.math.abs(st.squeezeFor(it) - st.squeeze) < 0.001f }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        Text(if (allSame) "All clips use ${fmtSqueeze(st.squeeze)}." else "Clips use different factors, e.g. for different adapters.",
                            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
                        if (!allSame) TextButton(onClick = { val f = st.squeeze; st.videos.forEach { st.clipSqueeze[st.keyOf(it)] = f } }, enabled = !st.busy) {
                            Text("Apply ${fmtSqueeze(st.squeeze)} to all")
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text("${g.dispW} × ${g.dispH}  displays as  ${g.outW} × ${g.outH}", style = MaterialTheme.typography.bodyMedium.merge(Mono))
                Text("${g.ratioLabel()}. Full frame kept, nothing cropped.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            existingTag(v)?.let { tag -> TagProtectionCard(st, v, tag) }
        },
        Tool("Trim", AppIcons.Scissors, trim?.let { (a, b) -> fmtDuration(b - a) } ?: "Full", active = trim != null) { TrimSection(st, v, memory) },
        Tool("Guides", AppIcons.FrameLines, guidesSummary(st.guides), active = guidesSummary(st.guides) != null) {
            Section("Guides") { GuidesPanel(st.guides, enabled = !st.busy) { st.guides = it; settings.guides = it } }
        },
        Tool("Orientation", AppIcons.Rotate, run {
                val o = st.orientationOf(v); val d = st.directionOf(v)
                if (o == Orientation.AUTO && d == Direction.AUTO) "Auto" else "${o.label} · ${if (g.vertical) "↕" else "↔"}"
            },
            active = st.orientationOf(v) != Orientation.AUTO || st.directionOf(v) != Direction.AUTO) {
            val key = st.keyOf(v)
            val o = st.orientationOf(v); val d = st.directionOf(v)
            Section(if (st.videos.size > 1) "Orientation for this clip" else "Orientation") {
                Segmented(Orientation.entries.map { it.label }, o.ordinal, enabled = !st.busy) {
                    val n = Orientation.entries[it]; if (n == Orientation.AUTO) st.clipOrientation.remove(key) else st.clipOrientation[key] = n
                }
                Text("Turns the whole picture. Only needed when a clip plays sideways; to stretch up and down, use Desqueeze direction below.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                // Rotating a clip that wasn't rotated puts the picture on its side: say so, with a one-tap undo.
                if (g.extraRotation != 0) Notice(
                    color = Warm, icon = AppIcons.Rotate,
                    title = "Picture turned ${g.extraRotation}°",
                    text = "This clip was recorded ${if (v.rotation % 180 == 0 && v.width >= v.height) "in landscape" else "as shown on Auto"}, so ${o.label} lays it on its side. " +
                        "Lossless can only tag the rotation, and some players then show the wrong shape; Re-encode is recommended.",
                    action = "Reset to Auto",
                ) { st.clipOrientation.remove(key) }
            }
            Section(if (st.videos.size > 1) "Desqueeze direction for this clip" else "Desqueeze direction") {
                Segmented(Direction.entries.map { it.label }, d.ordinal, enabled = !st.busy) {
                    val n = Direction.entries[it]; if (n == Direction.AUTO) st.clipDirection.remove(key) else st.clipDirection[key] = n
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(AppIcons.Rotate, null, Modifier.size(16.dp).padding(top = 1.dp), tint = c.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(directionHint(v, g, o, d) + " Use Vertical when the camera or phone was turned 90° with the lens attached.",
                        style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
            }
            if (st.videos.size > 1) TextButton(onClick = {
                st.videos.forEach { clip ->
                    val k = st.keyOf(clip)
                    if (o == Orientation.AUTO) st.clipOrientation.remove(k) else st.clipOrientation[k] = o
                    if (d == Direction.AUTO) st.clipDirection.remove(k) else st.clipDirection[k] = d
                }
            }, enabled = !st.busy) { Text("Use ${o.label} / ${d.label} for all ${st.videos.size} clips") }
        },
        Tool("Crop", AppIcons.FillCrop, if (st.crop > 0f) "%.1f%%".format(st.crop * 100) else "None", active = st.crop > 0f) { CropSection(st) },
        Tool("Exposure", AppIcons.Histogram, st.scope.label, active = st.scope != Scope.OFF) { ExposureSection(st) },
    )
    // True while the preview is pressed and held (showing the squeezed original).
    var held by remember(v.uri) { mutableStateOf(false) }
    PreviewWithTools(st, panes, tools, st.frameTool, { st.frameTool = it }) { videoMod ->
        ClipSwitcher(st) { clip -> fmtSqueeze(st.squeezeFor(clip)) + (if (st.trimFor(clip) != null) "  · trimmed" else "") + if (existingTag(clip) != null) "  · tagged" else "" }
        key(v.uri) {
            if (st.busy) ExportingPlaceholder(g.outRatio, videoMod)
            else PreviewPlayer(v, g, st.desqueezed, memory, guides = st.guides, trim = trim, exposure = st.scope, scopeLarge = st.scopeLarge,
                onScopeLarge = { st.scopeLarge = it }, scopePos = st.scopePos, onScopePos = { st.scopePos = it }, onScopeClose = { st.scope = Scope.OFF }, onStats = { st.scopeStats = it }, maxHeight = if (panes.wide) previewMax else null,
                onHold = { held = it }, modifier = videoMod, crop = st.cropFor(v))
        }
        ViewToggle(st.desqueezed, held = held) { st.desqueezed = it }
    }
}

/** Trim before export: in and out points per clip. */
@Composable
fun TrimSection(st: AppState, v: VideoInfo, memory: PlayheadMemory) {
    val c = MaterialTheme.colorScheme
    val dur = v.durationMs.coerceAtLeast(0)
    // Shorter than a second (or no length in the file): nothing to cut, and the 0.5 s minimum wouldn't fit.
    val canTrim = dur >= MIN_TRIMMABLE_MS
    val en = canTrim && !st.busy
    val cur = st.clipTrim[st.keyOf(v)]?.takeIf { canTrim }?.let { (a, b) -> val lo = a.coerceIn(0L, dur); lo to b.coerceIn(lo, dur) } ?: (0L to dur)
    fun set(a: Long, b: Long) {
        if (!canTrim) return
        val lo = a.coerceIn(0L, dur - MIN_TRIM_MS); val hi = b.coerceIn(lo + MIN_TRIM_MS, dur)
        st.clipTrim[st.keyOf(v)] = lo to hi
    }
    Section("Trim", trailing = {
        Text("${fmtDuration(cur.second - cur.first)} of ${fmtDuration(dur)}", style = MaterialTheme.typography.titleSmall.merge(Mono),
            color = if (st.trimFor(v) != null) Warm else c.onSurfaceVariant)
    }) {
        if (!canTrim) Text(if (dur <= 0) "This clip's length couldn't be read, so it can't be trimmed." else "This clip is too short to trim.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
        RangeSlider(
            value = if (canTrim) cur.first.toFloat()..cur.second.toFloat() else 0f..1f,
            onValueChange = { r -> set(r.start.toLong(), r.endInclusive.toLong()) },
            valueRange = if (canTrim) 0f..dur.toFloat() else 0f..1f, enabled = en,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(fmtDuration(cur.first), style = MaterialTheme.typography.labelMedium.merge(Mono))
            Spacer(Modifier.weight(1f))
            Text(fmtDuration(cur.second), style = MaterialTheme.typography.labelMedium.merge(Mono))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
            OutlinedButton(onClick = { set(memory.positionMs, cur.second) }, enabled = en, shape = androidx.compose.foundation.shape.CircleShape,
                contentPadding = PaddingValues(horizontal = 12.dp), modifier = Modifier.weight(1f)) { Text("Start here", maxLines = 1) }
            OutlinedButton(onClick = { set(cur.first, memory.positionMs) }, enabled = en, shape = androidx.compose.foundation.shape.CircleShape,
                contentPadding = PaddingValues(horizontal = 12.dp), modifier = Modifier.weight(1f)) { Text("End here", maxLines = 1) }
            TextButton(onClick = { st.clipTrim.remove(st.keyOf(v)) }, enabled = !st.busy && st.trimFor(v) != null) { Text("Reset") }
        }
        Text("Play to the moment you want and tap Start here / End here. Re-encode cuts exactly; Lossless starts on the nearest keyframe, usually under a second earlier.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
    }
}

/** Clips shorter than this can't be trimmed; a trim keeps at least [MIN_TRIM_MS]. */
private const val MIN_TRIMMABLE_MS = 1000L
private const val MIN_TRIM_MS = 500L

/** Exposure tools for judging log footage on the phone. */
@Composable
fun ExposureSection(st: AppState) {
    val c = MaterialTheme.colorScheme
    val icons = mapOf(Scope.OFF to AppIcons.Cross, Scope.HISTOGRAM to AppIcons.Histogram, Scope.WAVEFORM to AppIcons.Waveform,
        Scope.PARADE to AppIcons.Parade, Scope.VECTORSCOPE to AppIcons.Vectorscope, Scope.FALSE_COLOR to AppIcons.FalseColor)
    Section("Exposure") {
        // 3 × 2 grid of equal tiles: every scope one tap away, nothing squeezed.
        Scope.entries.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { sc ->
                    val on = st.scope == sc
                    Column(Modifier.weight(1f).height(64.dp).clip(RoundedCornerShape(14.dp))
                        .background(if (on) c.primary.copy(alpha = 0.16f) else c.surfaceContainer)
                        .border(1.dp, if (on) c.primary.copy(alpha = 0.7f) else c.outlineVariant, RoundedCornerShape(14.dp))
                        .clickable { st.scope = sc }, horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        Icon(icons.getValue(sc), null, Modifier.size(20.dp), tint = if (on) c.primary else c.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text(sc.short, style = MaterialTheme.typography.labelMedium, color = if (on) c.onSurface else c.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
        if (st.scope == Scope.OFF) {
            Text("Scopes appear in the corner of the video, so the picture stays in view while you adjust. Tap a scope to enlarge it; × turns it off.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            return@Section
        }
        if (st.scope != Scope.FALSE_COLOR) {
            Segmented(listOf("Small", "Large"), if (st.scopeLarge) 1 else 0) { st.scopeLarge = it == 1 }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Drag the scope to move it anywhere on the video.", Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { st.scopePos = androidx.compose.ui.geometry.Offset(1f, 0f) },
                    enabled = st.scopePos != androidx.compose.ui.geometry.Offset(1f, 0f)) { Text("Reset position") }
            }
            Spacer(Modifier.height(10.dp))
        }
        val s = st.scopeStats
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surfaceContainer)
            .border(1.dp, c.outlineVariant, RoundedCornerShape(14.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (s == null) Text("Reading the picture…", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            else {
                Reading("Shadows (5%)", "${s.p5.toInt()} IRE")
                Reading("Median", "${s.p50.toInt()} IRE")
                Reading("Highlights (95%)", "${s.p95.toInt()} IRE")
                Reading("Clipped (≥ 98 IRE)", "%.1f%%".format(s.clippedPct), warn = s.clippedPct > 1f)
                Reading("Crushed (≤ 2 IRE)", "%.1f%%".format(s.crushedPct), warn = s.crushedPct > 1f)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (st.scope == Scope.FALSE_COLOR) {
            ScopeMath.ZONES.filter { it.argb != 0 }.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                    pair.forEach { z ->
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(Color(z.argb)))
                            Spacer(Modifier.width(8.dp))
                            Text("${z.label}  ${z.from.toInt()}–${minOf(100, z.to.toInt())} IRE", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        Text(when (st.scope) {
            Scope.HISTOGRAM -> "How much of the picture sits at each brightness, black on the left, white on the right. Red, green and blue are drawn separately; the white outline is overall brightness."
            Scope.WAVEFORM -> "Brightness across the frame, left to right as in the picture: 0 IRE at the bottom, 100 at the top. Lines at 25, 50 and 75."
            Scope.PARADE -> "The waveform of red, green and blue side by side. Matching levels in a white or grey area mean a neutral white balance."
            Scope.VECTORSCOPE -> "Colour: angle is hue, distance from the centre is saturation. Squares mark 75% colour bars; skin tones fall near the beige line."
            Scope.FALSE_COLOR -> "Brightness shown as colours. Aim for mid grey (green) on a grey card and keep important highlights out of red."
            else -> ""
        }, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        st.videos.getOrNull(st.selected)?.let { v ->
            if (v.footage.gamma.isLog && st.lutId == null) Text(
                "This clip is ${v.footage.gamma.title.lowercase()}: readings are of the flat picture as shown, so highlights clip later than they look. In Look, turn a LUT on to judge the final image.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun Reading(label: String, value: String, warn: Boolean = false) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = MaterialTheme.typography.bodyMedium.merge(Mono), color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
}

/** Double Desqueeze Protection: the clip already says it's anamorphic. */
@Composable
fun TagProtectionCard(st: AppState, v: VideoInfo, tag: Float) {
    val c = MaterialTheme.colorScheme
    val key = st.keyOf(v)
    val policy = st.tagPolicy[key]
    val picked = st.squeezeFor(v)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Warm.copy(alpha = 0.10f))
        .border(1.dp, Warm.copy(alpha = if (policy == null) 0.8f else 0.35f), RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(AppIcons.Warn, null, Modifier.size(18.dp), tint = Warm)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("This video already contains a ${fmtSqueeze(tag)} desqueeze tag.", style = MaterialTheme.typography.titleSmall)
                Text(if (policy == null) "Applying ${fmtSqueeze(picked)} on top would stretch it to ${fmtSqueeze(tag * picked)}. Choose what to do:"
                     else "Chosen: ${policy.label}. Exports as ${fmtSqueeze(st.effectiveSqueeze(v))}.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
        }
        TagPolicy.entries.forEach { p ->
            val sel = policy == p
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(if (sel) c.primary.copy(alpha = 0.12f) else c.surfaceContainer)
                .border(1.dp, if (sel) c.primary.copy(alpha = 0.6f) else c.outlineVariant, RoundedCornerShape(12.dp))
                .clickable(enabled = !st.busy) { st.tagPolicy[key] = p }.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(p.label + when (p) {
                        TagPolicy.KEEP -> " (${fmtSqueeze(tag)})"; TagPolicy.REPLACE -> " (${fmtSqueeze(picked)})"
                        TagPolicy.FORCE -> " (${fmtSqueeze(tag * picked)})" }, style = MaterialTheme.typography.bodyMedium)
                    Text(p.detail, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
                if (sel) Icon(AppIcons.Check, "Selected", Modifier.size(18.dp), tint = c.primary)
            }
        }
    }
}

/** Edge crop for adapter vignetting: the same share from every edge, so the shape is kept. */
@Composable
fun CropSection(st: AppState) {
    val c = MaterialTheme.colorScheme
    val crop = st.crop
    Section(if (st.videos.size > 1) "Edge crop for clip ${st.selected + 1}" else "Edge crop", trailing = {
        Text("%.1f%%".format(crop * 100), style = MaterialTheme.typography.titleLarge.merge(Mono), color = c.primary)
    }) {
        CropSlider(crop, enabled = !st.busy) { st.crop = it }
        Text(
            "Zooms in evenly to hide dark or soft corners from an anamorphic adapter. The same share is cut from every edge, so the frame keeps its shape" +
                (if (crop > 0f) "; ${(100 - crop * 200).toInt()}% of the width and height is kept and scaled back up to full size." else ".") +
                " The preview shows the result. Cropping needs new pixels: Lossless becomes Tagged + crop, and Re-encode crops too.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.padding(top = 4.dp)) {
            TextButton(onClick = { st.crop = 0f }, enabled = !st.busy && crop > 0f) { Text("Reset") }
            if (st.videos.size > 1) TextButton(onClick = {
                st.videos.forEach { o -> if (crop < 0.0005f) st.clipCrop.remove(st.keyOf(o)) else st.clipCrop[st.keyOf(o)] = crop }
            }, enabled = !st.busy) { Text("Apply to all clips") }
        }
    }
}

/** 0–15% edge crop slider with quick marks (shared by clips and photos). */
@Composable
fun CropSlider(crop: Float, enabled: Boolean, onChange: (Float) -> Unit) {
    val c = MaterialTheme.colorScheme
    Slider(crop, { onChange(Math.round(it * 200f) / 200f) }, valueRange = 0f..0.15f, enabled = enabled)
    Row(Modifier.fillMaxWidth()) {
        listOf(0f to "0%", 0.05f to "5%", 0.10f to "10%", 0.15f to "15%").forEachIndexed { i, (value, label) ->
            if (i > 0) Spacer(Modifier.weight(1f))
            Text(label, style = MaterialTheme.typography.labelMedium.merge(Mono),
                color = if (kotlin.math.abs(crop - value) < 0.0025f) c.primary else c.onSurfaceVariant,
                modifier = Modifier.minimumInteractiveComponentSize().clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, onClickLabel = "Set crop to $label") { onChange(value) }
                    .padding(horizontal = 6.dp, vertical = 4.dp))
        }
    }
}

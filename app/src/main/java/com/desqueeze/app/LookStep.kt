package com.desqueeze.app

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The five colour sliders; tap a value to reset it (shared by clips and photos). */
@Composable
fun ColorSliders(a: ColorAdjust, enabled: Boolean, onChange: (ColorAdjust) -> Unit) {
    val c = MaterialTheme.colorScheme
    @Composable fun row(label: String, value: Float, range: ClosedFloatingPointRange<Float>, text: String, set: (Float) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(text, style = MaterialTheme.typography.titleSmall.merge(Mono),
                color = if (kotlin.math.abs(value) < 0.005f) c.onSurfaceVariant else c.primary,
                modifier = Modifier.minimumInteractiveComponentSize().clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = enabled, onClickLabel = "Reset $label") { set(0f) }.padding(horizontal = 6.dp, vertical = 2.dp))
        }
        Slider(value, set, valueRange = range, enabled = enabled)
    }
    fun pct(v: Float) = if (kotlin.math.abs(v) < 0.005f) "0" else "%+d".format(Math.round(v * 100))
    row("Exposure", a.exposure, -2f..2f, if (kotlin.math.abs(a.exposure) < 0.05f) "0 EV" else "%+.1f EV".format(a.exposure)) {
        onChange(a.copy(exposure = Math.round(it * 10f) / 10f)) }
    row("Contrast", a.contrast, -1f..1f, pct(a.contrast)) { onChange(a.copy(contrast = Math.round(it * 100f) / 100f)) }
    row("Saturation", a.saturation, -1f..1f, pct(a.saturation)) { onChange(a.copy(saturation = Math.round(it * 100f) / 100f)) }
    row("Temperature", a.temperature, -1f..1f, if (kotlin.math.abs(a.temperature) < 0.005f) "0" else pct(a.temperature) + if (a.temperature > 0) " warm" else " cool") {
        onChange(a.copy(temperature = Math.round(it * 100f) / 100f)) }
    row("Tint", a.tint, -1f..1f, if (kotlin.math.abs(a.tint) < 0.005f) "0" else pct(a.tint) + if (a.tint > 0) " magenta" else " green") {
        onChange(a.copy(tint = Math.round(it * 100f) / 100f)) }
}

/** Exposure, contrast, saturation and white balance, applied after the LUT. */
@Composable
fun ColorSection(st: AppState) {
    val c = MaterialTheme.colorScheme
    val a = st.color
    Section(if (st.videos.size > 1) "Colour for clip ${st.selected + 1}" else "Colour") {
        ColorSliders(a, enabled = !st.busy) { st.color = it }
        Row {
            TextButton(onClick = { st.color = ColorAdjust() }, enabled = !st.busy && !a.isNeutral) { Text("Reset all") }
            if (st.videos.size > 1) TextButton(onClick = {
                st.videos.forEach { o -> if (a.isNeutral) st.clipColor.remove(st.keyOf(o)) else st.clipColor[st.keyOf(o)] = a }
            }, enabled = !st.busy) { Text("Apply to all clips") }
        }
        Text("Applied after the LUT, on the picture as you see it. Tap a value to reset it. Colour changes need new pixels: " +
            "they're baked in by Re-encode, and Lossless becomes Tagged + colour.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
    }
}

/* ------------------------------------------------------------------ 3. Look */

@Composable
fun LookStep(st: AppState, luts: LutManager, memory: PlayheadMemory, panes: Panes, previewMax: androidx.compose.ui.unit.Dp?) {
    val v = st.videos.getOrNull(st.selected) ?: return
    val g = st.geoOf(v)
    // The selected LUT, read for the preview; a file that can't be read is reported instead of spinning forever.
    val lutLoad by produceState(LutLoad(null, null, null), st.lutId) {
        val id = st.lutId
        value = LutLoad(id, null, null)
        if (id != null) value = withContext(Dispatchers.IO) {
            try { LutLoad(id, luts.load(id), null) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Throwable) { LutLoad(id, null, e.message?.take(160) ?: e.javaClass.simpleName) }
        }
    }
    // Only what belongs to the LUT selected now (the state keeps the previous LUT's result until the new one is read).
    val cube = lutLoad.cube?.takeIf { lutLoad.id == st.lutId }
    val lutError = lutLoad.error?.takeIf { lutLoad.id == st.lutId }
    // What the preview and Before / After show: LUT at its strength + colour controls, as one cube (same as the export).
    val strength = st.strength; val adj = st.color
    // Kept across changes (produceState would drop to "no look" for a moment and rebuild the player twice).
    var look by remember(v.uri) { mutableStateOf<LutManager.CubeLut?>(null) }
    // Keyed on the clip too: the next clip with the same LUT and settings used to get no look at all.
    val lutPending = st.lutId != null && cube == null && lutError == null
    LaunchedEffect(v.uri, cube, strength, adj, lutPending) {
        if (lutPending) return@LaunchedEffect   // keep the current look until the newly picked LUT is read
        if (cube == null && adj.isNeutral) { look = null; return@LaunchedEffect }
        if (look != null) delay(70)    // sliders move continuously; the preview shader takes each new look at once
        look = withContext(Dispatchers.Default) { LookBuilder.build(cube, strength, adj) }
    }
    val lookLabel = listOfNotNull(if (st.hasLut(v)) "LUT ${(strength * 100).toInt()}%" else null, if (!adj.isNeutral) "Colour" else null)
        .joinToString(" · ").ifEmpty { null }
    var importMsg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }   // text, isError
    val importLuts = rememberLutImporter(st, luts) { r ->
        if (r.added.size == 1) st.lutId = r.added[0].id
        importMsg = r.summary to (r.added.isEmpty() && r.failed.isNotEmpty())
    }
    // Reading the selected LUT for the live preview.
    val cubeLoading = lutPending

    val lutName = st.lutList.firstOrNull { it.id == st.lutId }?.name
    val tools = listOf(
        Tool("LUT", AppIcons.Gamut, lutName?.let { if (st.lutPreview) "${(st.strength * 100).toInt()}%" else "Off" } ?: "None", active = st.lutId != null) {
    Section(if (st.videos.size > 1) "LUT for clip ${st.selected + 1}" else "LUT") {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
            Text(lutName ?: "No LUT", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (st.lutList.isNotEmpty()) Text("Manage", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !st.busy) { st.lutsBack = Screen.Main; st.screen = Screen.Luts }.padding(horizontal = 8.dp, vertical = 4.dp))
        }
        LutPicker(st, luts, v, g, enabled = !st.busy) { importMsg = null; importLuts() }
        // One status line under the picker, always present, so the layout doesn't jump as states change.
        Box(Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 20.dp)) {
            val msg = importMsg
            when {
                st.lutLoading -> LoadingRow("Importing LUTs…")
                cubeLoading -> LoadingRow("Preparing the LUT for the preview…")
                lutError != null -> Text("This LUT couldn't be loaded: $lutError", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
                msg != null -> Text(msg.first, style = MaterialTheme.typography.bodySmall,
                    color = if (msg.second) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (st.videos.size > 1) {
            // Each clip keeps its own LUT and strength; this copies the current clip's to the rest of the batch.
            val allSame = st.videos.all { o -> st.lutFor(o) == st.lutId && (st.lutId == null || kotlin.math.abs(st.strengthFor(o) - st.strength) < 0.005f) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                Text(when {
                        !allSame -> "Each clip has its own LUT. Switch clips above to change another one."
                        st.lutId == null -> "No clip has a LUT."
                        else -> "All ${st.videos.size} clips use this LUT at ${(st.strength * 100).toInt()}%."
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (!allSame) TextButton(onClick = { st.applyLutToAll() }, enabled = !st.busy) {
                    Text(if (st.lutId == null) "Remove from all" else "Apply to all")
                }
            }
        }
        AnimatedVisibility(st.lutId != null) {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Segmented(listOf("Look off", "Look on"), if (st.lutPreview) 1 else 0) { st.lutPreview = it == 1 }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Strength", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text("${(st.strength * 100).toInt()}%", style = MaterialTheme.typography.titleMedium.merge(Mono), color = MaterialTheme.colorScheme.primary)
                }
                Slider(st.strength, { st.strength = it }, enabled = !st.busy)
                Row(Modifier.fillMaxWidth()) {
                    listOf(0f to "0%", 0.5f to "50%", 1f to "100%").forEachIndexed { i, (value, label) ->
                        if (i > 0) Spacer(Modifier.weight(1f))
                        Text(label, style = MaterialTheme.typography.labelMedium.merge(Mono),
                            color = if (kotlin.math.abs(st.strength - value) < 0.005f) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.minimumInteractiveComponentSize().clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = !st.busy, onClickLabel = "Set strength to $label") { st.strength = value }
                                .padding(horizontal = 6.dp, vertical = 4.dp))
                    }
                }
                OutlinedButton(onClick = { st.compareRequest++ }, enabled = !st.busy && look != null,
                    modifier = Modifier.fillMaxWidth().height(48.dp), shape = androidx.compose.foundation.shape.CircleShape) {
                    Text("Before / After at full quality")
                }
                Text("What you see is what you export. Press and hold the video to see it without the look; let go to see it again. " +
                    "A LUT needs new pixels: it's baked in by Re-encode, and Lossless becomes Tagged + colour.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // An HDR clip that stays HDR: LUTs work on its HDR signal, and most are made for normal video.
        if (v.isHdr && st.keepHdrSetting) Text("This clip stays ${v.footage.hdr}, so the LUT works on its HDR picture. LUTs made for normal video " +
                "can look too strong or flat on it: turn off Keep HDR in Settings to export normal video with them.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        if (st.lutId == null) Text(when {
                v.footage.gamma.isConfirmedLog -> "This clip is ${v.footage.gamma.title} (confirmed by camera metadata). For a normal look, import your camera maker's official ${v.footage.gamma.title}-to-Rec.709 LUT."
                v.footage.gamma.isLog -> "Optional. ${v.footage.gamma.title}: the camera didn't confirm a log profile, so check the footage before using a log LUT. Creative 3D .cube LUTs work on anything."
                else -> "Optional. Any creative 3D .cube LUT."
            },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
        },
        Tool("Colour", AppIcons.Sliders, adj.summary() ?: "None", active = !adj.isNeutral) {
            // Before / After of the whole look (LUT + colour) lives here; in the LUT tool, press-and-hold only squeezes.
            Section("Before / After") {
                Segmented(listOf("Look off", "Look on"), if (st.lutPreview || look == null) 1 else 0) { st.lutPreview = it == 1 }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { st.compareRequest++ }, enabled = !st.busy && look != null,
                    modifier = Modifier.fillMaxWidth().height(48.dp), shape = androidx.compose.foundation.shape.CircleShape) {
                    Text("Before / After at full quality")
                }
                Text(if (look == null) "Add a LUT or change a colour setting to compare." else
                    "Press and hold the video to see it without the LUT and colour changes. The full-quality view is a still frame with a slider.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            ColorSection(st)
        },
        Tool("Exposure", AppIcons.Histogram, st.scope.label, active = st.scope != Scope.OFF) { ExposureSection(st) },
    )
    PreviewWithTools(st, panes, tools, st.lookTool, { st.lookTool = it }) { videoMod ->
        ClipSwitcher(st) { clip -> st.lutFor(clip)?.let { id -> st.lutList.firstOrNull { it.id == id }?.name } ?: "No LUT" }
        key(v.uri) {
            if (st.busy) ExportingPlaceholder(g.outRatio, videoMod)
            else PreviewPlayer(v, g, st.desqueezed, memory, lut = look, lutStrength = 1f, lutOn = st.lutPreview, crop = st.cropFor(v), lookLabel = lookLabel,
                guides = st.guides, compareRequest = st.compareRequest, trim = st.trimFor(v), exposure = st.scope, scopeLarge = st.scopeLarge,
                onScopeLarge = { st.scopeLarge = it }, scopePos = st.scopePos, onScopePos = { st.scopePos = it }, onScopeClose = { st.scope = Scope.OFF }, onStats = { st.scopeStats = it }, maxHeight = if (panes.wide) previewMax else null,
                // In Look, press-and-hold compares with and without the look (the Frame step's hold shows it squeezed).
                showCompare = true, holdForBefore = true, keepsHdr = st.keepHdrSetting, modifier = videoMod)
        }
    }
}

/** The LUT read for the Look preview: [cube] once read, or why it couldn't be ([error]). */
private class LutLoad(val id: String?, val cube: LutManager.CubeLut?, val error: String?)

package com.desqueeze.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MainScreen(st: AppState, settings: Settings, luts: LutManager) {
    val ctx = LocalContext.current
    val exporter = remember { ExportController.exporter ?: Exporter(ctx.applicationContext, settings, luts).also { ExportController.exporter = it } }
    val memory = st.memory

    // Picked documents keep their read permission, so the batch can be restored after Android closes the app.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        SessionStore.persist(ctx, it); importClips(ctx, st, settings, it, append = false) }
    val adder = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        SessionStore.persist(ctx, it); importClips(ctx, st, settings, it, append = true) }

    // Background export shows a progress notification; ask once (Android 13+), then export either way.
    var pendingExport by remember { mutableStateOf(false) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        settings.notifAsked = true
        if (pendingExport) { pendingExport = false; startExport(ctx, st, exporter, st.preflightOnly) }
    }
    /** Exports [only] those clips (null = all), asking for the notification permission first if needed. */
    val begin: (Set<android.net.Uri>?) -> Unit = { only ->
        st.preflightOnly = only
        val needs = android.os.Build.VERSION.SDK_INT >= 33 && !settings.notifAsked &&
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needs) { pendingExport = true; notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
        else startExport(ctx, st, exporter, only)
    }
    /** Checks the clips first: any warnings open the preflight dialog, which exports only after "Export anyway". */
    val requestExport: (Set<android.net.Uri>?) -> Unit = { only ->
        ExportController.scope.launch {
            val list = if (only == null) st.videos else st.videos.filter { it.uri in only }
            val issues = withContext(Dispatchers.Default) {
                list.map { it.name to compatFor(st, exporter, it, modeFor(st, exporter, it)) }.filter { it.second.worst != Status.OK }
            }
            st.preflightOnly = only
            if (issues.isEmpty()) begin(only) else st.preflight = issues
        }
    }

    PreflightDialog(st) { begin(st.preflightOnly) }
    Scaffold(
        containerColor = Color.Transparent,   // the glass backdrop shows through
        bottomBar = { StepBar(st, requestExport) },
    ) { pad ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(pad)) {
            // Two panes on tablets, foldables and phones in landscape.
            val wide = maxWidth >= 700.dp || (maxWidth > maxHeight && maxWidth >= 560.dp)
            val previewMax = if (wide) (maxHeight - 150.dp).coerceAtLeast(160.dp) else (maxHeight * 0.34f).coerceAtLeast(150.dp)
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.padding(horizontal = 20.dp).padding(top = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BrandMark(Modifier.size(36.dp))
                        Spacer(Modifier.width(12.dp))
                        Text("Anamorphic De-Squeeze", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                        if (wide) Box(Modifier.widthIn(max = 520.dp).weight(1.4f)) { StepHeader(st) }
                        Spacer(Modifier.width(8.dp))
                        RoundIconButton(Icons.Default.Settings, "Settings") { st.screen = Screen.Settings }
                    }
                    if (!wide) { Spacer(Modifier.height(10.dp)); StepHeader(st) }
                    Spacer(Modifier.height(4.dp))
                }
                AnimatedContent(st.step, label = "step", transitionSpec = {
                    val fwd = targetState.ordinal > initialState.ordinal
                    smoothSlide(fwd, 12)
                }) { step ->
                    val panes = Panes(wide)
                    when (step) {
                        Step.Clips -> ClipsStep(st, panes, onPick = { picker.launch(arrayOf("video/*")) }, onAdd = { adder.launch(arrayOf("video/*")) })
                        Step.Frame -> FrameStep(st, memory, settings, panes, previewMax)
                        Step.Look -> LookStep(st, luts, memory, panes, previewMax)
                        Step.Export -> ExportStep(st, settings, exporter, panes)
                    }
                }
            }
        }
    }
}

/** Darkroom-style round, outlined icon button. */
@Composable
fun RoundIconButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.size(44.dp).clip(CircleShape).background(c.surfaceContainer).border(1.dp, c.outlineVariant, CircleShape)
        .clickable(onClickLabel = label, onClick = onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = c.onSurfaceVariant)
    }
}

/** Lays a step out as one scrolling column (phones) or two independently scrolling panes (tablets, landscape). */
class Panes(val wide: Boolean)

@Composable
fun TwoPane(panes: Panes, left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit) {
    val spacing = Arrangement.spacedBy(20.dp)
    if (panes.wide) Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.weight(1.15f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 16.dp), verticalArrangement = spacing, content = left)
        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 16.dp), verticalArrangement = spacing, content = right)
    } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = spacing) {
        left(); right(); Spacer(Modifier.height(4.dp))
    }
}

/** One tool tab: an icon, a label, its current value (shown on the tab), and its controls. */
class Tool(val label: String, val icon: ImageVector, val value: String?, val active: Boolean = false,
           val content: @Composable ColumnScope.() -> Unit)

/**
 * Preview pinned in place with the tools as tabs. Changing a setting never scrolls the preview
 * away: on phones the preview stays on top and only the selected tool's controls scroll; on wide
 * screens the preview sits on the left and the tools on the right.
 */
@Composable
fun PreviewWithTools(st: AppState, panes: Panes, tools: List<Tool>, selected: Int, onSelect: (Int) -> Unit,
                     preview: @Composable ColumnScope.(videoModifier: Modifier) -> Unit) {
    val sel = selected.coerceIn(0, tools.size - 1)
    if (panes.wide) Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.weight(1.15f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) { preview(Modifier) }
        Column(Modifier.weight(1f).fillMaxHeight().padding(top = 16.dp)) {
            ToolTabs(tools, sel, onSelect)
            ToolPanel(sel, Modifier.fillMaxSize()) { i ->
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp), content = tools[i].content)
            }
        }
    } else {
        // Phones: preview on top, tools below, split by a handle you can drag (double-tap resets).
        // The preview scales to whatever height the top part has. Weights, not BoxWithConstraints, size the parts.
        var totalPx by remember { mutableIntStateOf(0) }
        val split = st.editorSplit
        Column(Modifier.fillMaxSize().onSizeChanged { totalPx = it.height }) {
            Column(Modifier.weight(split).fillMaxWidth().clipToBounds().padding(horizontal = 20.dp).padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) { preview(Modifier.weight(1f)) }
            SplitHandle(
                onDrag = { dy -> if (totalPx > 0) st.editorSplit = (st.editorSplit + dy / totalPx).coerceIn(EDITOR_SPLIT_MIN, EDITOR_SPLIT_MAX) },
                onStop = { st.saveEditorSplit() },
                onReset = { st.editorSplit = EDITOR_SPLIT_DEFAULT; st.saveEditorSplit() },
            )
            Column(Modifier.weight(1f - split).fillMaxWidth().padding(horizontal = 10.dp)
                .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                .padding(top = 12.dp)) {
                Box(Modifier.padding(horizontal = 12.dp)) { ToolTabs(tools, sel, onSelect) }
                ToolPanel(sel, Modifier.weight(1f).fillMaxWidth()) { i ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp), content = tools[i].content)
                }
            }
        }
    }
}

/** Switches tool panels with a short crossfade and a slight slide in the direction of the tab. */
@Composable
private fun ToolPanel(sel: Int, modifier: Modifier, content: @Composable (Int) -> Unit) {
    AnimatedContent(sel, modifier, label = "tool", transitionSpec = {
        val dir = if (targetState > initialState) 1 else -1
        (fadeIn(tween(220, delayMillis = 40)) + slideInHorizontally(tween(260, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { dir * it / 14 })
            .togetherWith(fadeOut(tween(120)))
            .using(androidx.compose.animation.SizeTransform(clip = false))
    }) { content(it) }
}

/** Grip between the preview and the tools: drag to give either more room; double-tap for the default split. */
@Composable
private fun SplitHandle(onDrag: (Float) -> Unit, onStop: () -> Unit, onReset: () -> Unit) {
    val c = MaterialTheme.colorScheme
    var active by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().height(24.dp)
        .draggable(rememberDraggableState { onDrag(it) }, androidx.compose.foundation.gestures.Orientation.Vertical,
            onDragStarted = { active = true }, onDragStopped = { active = false; onStop() })
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onReset() }) }
        .semantics { contentDescription = "Resize the preview. Drag up or down; double-tap to reset." },
        contentAlignment = Alignment.Center) {
        val w by androidx.compose.animation.core.animateDpAsState(if (active) 56.dp else 40.dp, tween(180), label = "grip")
        val col by androidx.compose.animation.animateColorAsState(if (active) c.primary else c.onSurfaceVariant.copy(alpha = 0.45f), tween(180), label = "gripC")
        Box(Modifier.width(w).height(5.dp).clip(CircleShape).background(col))
    }
}

/**
 * Tool bar of pills: the selected tool is a filled pill with its name; the others are round icon buttons.
 * A dot marks a tool that's changed from its default; long-press shows the name and value.
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolTabs(tools: List<Tool>, selected: Int, onSelect: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        tools.forEachIndexed { i, t ->
            val on = i == selected
            val bg by androidx.compose.animation.animateColorAsState(if (on) c.primary else c.surfaceContainer, tween(240), label = "tabBg")
            val bd by androidx.compose.animation.animateColorAsState(if (on) c.primary else c.outlineVariant, tween(240), label = "tabBd")
            val fg by androidx.compose.animation.animateColorAsState(if (on) c.onPrimary else c.onSurfaceVariant, tween(240), label = "tabFg")
            TooltipBox(
                positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                tooltip = { PlainTooltip { Text(t.label + (t.value?.let { ": $it" } ?: "")) } },
                state = rememberTooltipState(),
            ) {
                Row(
                    Modifier.height(46.dp).widthIn(min = 46.dp).clip(CircleShape).background(bg).border(1.dp, bd, CircleShape)
                        .clickable(onClickLabel = t.label) { onSelect(i) }
                        .semantics { contentDescription = t.label + (t.value?.let { ", $it" } ?: ""); this.selected = on }
                        .animateContentSize(androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 500f))
                        .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
                ) {
                    Box {
                        Icon(t.icon, null, Modifier.size(22.dp), tint = fg)
                        if (t.active && !on) Box(Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-3).dp).size(7.dp).clip(CircleShape).background(c.primary))
                    }
                    if (on) {
                        Spacer(Modifier.width(8.dp))
                        Text(t.label, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
                        if (t.active) { Spacer(Modifier.width(6.dp)); Box(Modifier.size(6.dp).clip(CircleShape).background(fg)) }
                        Spacer(Modifier.width(4.dp))
                    }
                }
            }
        }
    }
}

/* ------------------------------------------------------------------ step header + bottom bar */

@Composable
fun StepHeader(st: AppState) = PillSteps(Step.entries.map { it.label }, st.step.ordinal,
    enabled = { i -> !st.busy && (i == 0 || st.videos.isNotEmpty()) }, onSelect = { st.step = Step.entries[it] })

/** Segmented pill of steps: the current one is a filled pill that glides between steps; done steps get a tick. */
@Composable
fun PillSteps(labels: List<String>, current: Int, enabled: (Int) -> Boolean, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val n = labels.size
    BoxWithConstraints(modifier.fillMaxWidth().clip(CircleShape).background(c.surfaceContainer)
        .border(1.dp, c.outlineVariant, CircleShape).padding(4.dp)) {
        val seg = maxWidth / n
        val x by androidx.compose.animation.core.animateDpAsState(seg * current,
            androidx.compose.animation.core.spring(dampingRatio = 0.82f, stiffness = 420f), label = "stepPill")
        Box(Modifier.offset(x = x).width(seg).height(36.dp).clip(CircleShape).background(c.primary))
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { i, label ->
                val on = i == current; val done = i < current; val en = enabled(i)
                val fg by androidx.compose.animation.animateColorAsState(when {
                    on -> c.onPrimary; done || en -> c.onSurfaceVariant; else -> c.onSurfaceVariant.copy(alpha = 0.5f)
                }, tween(260), label = "stepFg")
                Row(Modifier.weight(1f).height(36.dp).clip(CircleShape).clickable(enabled = en && !on) { onSelect(i) }
                    .semantics { this.selected = on },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    if (done) { Icon(AppIcons.Check, null, Modifier.size(13.dp), tint = fg); Spacer(Modifier.width(4.dp)) }
                    Text(label, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1,
                        fontWeight = if (on) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
fun StepBar(st: AppState, requestExport: (Set<android.net.Uri>?) -> Unit) {
    val hasClips = st.videos.isNotEmpty()
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 14.dp)) {
            if (st.status.isNotEmpty() && !st.busy) {
                Text(st.status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 3)
                Spacer(Modifier.height(8.dp))
            }
            val done = st.exportDone
            // One branch per state (no early returns out of the inline Column, which can confuse Compose's bookkeeping).
            if (st.busy) ExportProgressPanel(st)
            else if (done != null) ExportDonePanel(st, done) { requestExport(it) }
            else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (st.step != Step.Clips) OutlinedButton(onClick = { st.step = Step.entries[st.step.ordinal - 1] },
                    Modifier.height(56.dp), shape = androidx.compose.foundation.shape.CircleShape) { Text("Back") }
                val last = st.step == Step.Export
                Button(
                    onClick = {
                        if (!last) st.step = Step.entries[st.step.ordinal + 1]
                        else requestExport(null)
                    },
                    enabled = hasClips, modifier = Modifier.weight(1f).height(56.dp), shape = androidx.compose.foundation.shape.CircleShape,
                ) {
                    Text(when {
                        !last -> "Next: ${Step.entries[st.step.ordinal + 1].label}"
                        st.videos.size > 1 -> "Export ${st.videos.size} videos"
                        else -> "Export de-squeezed video"
                    }, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Segmented(options: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    val many = options.size > 3
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, label ->
            SegmentedButton(selected = i == selected, onClick = { onSelect(i) }, enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
                icon = { if (!many) SegmentedButtonDefaults.Icon(i == selected) }) {
                Text(label, maxLines = 1, style = if (many) MaterialTheme.typography.labelMedium else LocalTextStyle.current)
            }
        }
    }
}

/** Coloured notice with an icon, explanation and one or two actions. Amber = we changed something; red = conflict. */
@Composable
fun Notice(color: Color, icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, action: String,
           secondary: String? = null, onSecondary: () -> Unit = {}, onAction: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp).clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.12f))
        .border(1.dp, color.copy(alpha = 0.7f), RoundedCornerShape(14.dp)).padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(icon, null, Modifier.size(18.dp).padding(top = 1.dp), tint = color)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = color)
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (secondary != null) TextButton(onClick = onSecondary) { Text(secondary, color = color) }
            TextButton(onClick = onAction) { Text(action, color = color) }
        }
    }
}

enum class Status { OK, WARN, NO }

@Composable
fun StatusIcon(s: Status, size: Int = 18) {
    val (icon, color) = when (s) {
        Status.OK -> AppIcons.Check to Color(0xFF5BD68A)
        Status.WARN -> AppIcons.Warn to Warm
        Status.NO -> AppIcons.Cross to MaterialTheme.colorScheme.error
    }
    Icon(icon, when (s) { Status.OK -> "OK"; Status.WARN -> "Warning"; Status.NO -> "Not supported" }, Modifier.size(size.dp), tint = color)
}

/** A small spinner with a short explanation, for anything that takes a moment. */
@Composable
fun LoadingRow(text: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

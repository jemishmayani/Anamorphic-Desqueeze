package com.desqueeze.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Gap between two lines of the clip list. */
private const val RUN_GAP_DP = 6f

/**
 * The top of an export / photo-save panel and its clip list. When there are more clips than fit in the small
 * list, a grip appears above [top]: drag the grip or the title row up to make the list taller (up to every clip,
 * or as much as the screen allows) and down to make it smaller; tap to switch between small and full.
 * The height is kept between exports. While exporting, the list follows the clip being worked on.
 */
@Composable
fun RunPanel(st: AppState, runs: List<ClipRun>, top: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    // One line of the list: the 18 dp status icon or a line of text (whichever is taller at this font size), plus the gap.
    val lineDp = with(density) { MaterialTheme.typography.bodySmall.lineHeight.toDp().value }.coerceAtLeast(18f)
    val contentDp = runs.size * (lineDp + RUN_GAP_DP) - RUN_GAP_DP
    val collapsedDp = RUN_LIST_COLLAPSED_DP
    // Leave the app's title, the step pill and a strip of the step itself in view above the panel.
    val screenDp = LocalConfiguration.current.screenHeightDp.toFloat()
    val roomDp = maxOf(screenDp - 420f, screenDp * 0.35f, collapsedDp)
    val fullDp = minOf(roomDp, contentDp).coerceAtLeast(collapsedDp)
    val resizable = contentDp > collapsedDp + 1f
    val shownDp = if (resizable) st.runListDp.coerceIn(collapsedDp, fullDp) else collapsedDp
    val expanded = resizable && shownDp > collapsedDp + 1f

    var dragging by remember { mutableStateOf(false) }
    val dragState = rememberDraggableState { dy ->
        // Up (negative dy) makes the list taller.
        st.runListDp = (st.runListDp - dy / density.density).coerceIn(collapsedDp, fullDp)
    }
    fun toggle() {
        val from = shownDp; val to = if (expanded) collapsedDp else fullDp
        scope.launch {
            animate(from, to, animationSpec = spring(dampingRatio = 0.9f, stiffness = 500f)) { v, _ -> st.runListDp = v }
            st.saveRunListDp()
        }
    }

    val onToggle by rememberUpdatedState<() -> Unit> { toggle() }
    // Dragging or tapping anywhere on the grip and title resizes; for TalkBack only the grip is a control (with its own
    // label and action), so the title row is still read as the title.
    val handle = if (!resizable) Modifier else Modifier
        .draggable(dragState, Orientation.Vertical,
            onDragStarted = { dragging = true; st.runListDp = shownDp },   // start from what's on screen, not a taller saved size
            onDragStopped = { dragging = false; st.saveRunListDp() })
        .pointerInput(Unit) { detectTapGestures { onToggle() } }

    Column(handle) {
        if (resizable) Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)
            .clearAndSetSemantics {
                contentDescription = "Clip list size"
                stateDescription = if (expanded) "Showing every clip" else "Showing a few clips"
                onClick(label = if (expanded) "Show fewer clips" else "Show every clip") { toggle(); true }
            }, contentAlignment = Alignment.Center) {
            val w by animateDpAsState(if (dragging) 56.dp else 40.dp, tween(180), label = "runGrip")
            val col by animateColorAsState(if (dragging) c.primary else c.onSurfaceVariant.copy(alpha = 0.45f), tween(180), label = "runGripC")
            Box(Modifier.width(w).height(5.dp).clip(CircleShape).background(col))
        }
        top()
    }
    RunList(runs, shownDp, lineDp)
}

/** One line per clip: state icon, number, name, and percent / size / reason. Only the lines in view are drawn. */
@Composable
fun RunList(runs: List<ClipRun>, heightDp: Float, lineDp: Float) {
    val c = MaterialTheme.colorScheme
    val list = rememberLazyListState()
    // Keep the clip being exported in view (with the one before it), unless you're scrolling the list yourself.
    val running = runs.indexOfFirst { it.state == RunState.RUNNING }
    LaunchedEffect(running, heightDp.toInt() / 24) {
        if (running < 0 || list.isScrollInProgress) return@LaunchedEffect
        val info = list.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == running }
        val inView = item != null && item.offset >= info.viewportStartOffset && item.offset + item.size <= info.viewportEndOffset
        if (!inView) list.animateScrollToItem((running - 1).coerceAtLeast(0))
    }
    val ok = Color(0xFF5BD68A)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = heightDp.dp), state = list,
        verticalArrangement = Arrangement.spacedBy(RUN_GAP_DP.dp)) {
        items(runs.size, contentType = { 0 }) { i ->
            val r = runs[i]
            Row(Modifier.heightIn(min = lineDp.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                    when (r.state) {
                        RunState.WAITING -> Box(Modifier.size(6.dp).clip(CircleShape).background(c.outline))
                        RunState.RUNNING -> CircularProgressIndicator(progress = { r.pct / 100f }, Modifier.size(16.dp), strokeWidth = 2.dp)
                        RunState.DONE -> Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = ok)
                        RunState.FAILED -> Icon(AppIcons.Cross, null, Modifier.size(14.dp), tint = c.error)
                    }
                }
                Spacer(Modifier.width(8.dp))
                if (r.num > 0) {
                    Text("#${r.num}", style = MaterialTheme.typography.labelSmall.merge(Mono), color = c.primary, modifier = Modifier.widthIn(min = 26.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Text(r.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (r.state == RunState.WAITING) c.onSurfaceVariant else c.onSurface)
                Spacer(Modifier.width(8.dp))
                Text(when (r.state) {
                    RunState.WAITING -> r.waitLabel ?: r.method.label
                    RunState.RUNNING -> if (r.note == "Retrying" && r.pct == 0) "Retrying" else "${r.pct}%"
                    RunState.DONE -> r.note ?: "Done"
                    RunState.FAILED -> if (r.note == "Cancelled") "Cancelled" else "Failed"
                }, style = MaterialTheme.typography.labelSmall.merge(Mono), color = if (r.state == RunState.FAILED) c.error else c.onSurfaceVariant)
            }
        }
    }
}

package com.desqueeze.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-wide home for the app state and running exports, so an export keeps going when the
 * screen is off or you switch apps, and the UI finds it again when you come back.
 */
object ExportController {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var state: AppState? = null
    var exporter: Exporter? = null

    /** [only]: export just these clips (e.g. the ones that failed last time); null exports every clip. */
    fun start(ctx: Context, st: AppState, exporter: Exporter, only: Set<android.net.Uri>? = null) {
        if (st.busy) return                                   // a second tap while exporting (or cancelling) does nothing
        val app = ctx.applicationContext
        val list = if (only == null) st.videos else st.videos.filter { it.uri in only }
        if (list.isEmpty()) return
        val n = list.size.coerceAtLeast(1)
        val rid = st.runId + 1; st.runId = rid
        val numOf = list.associate { it.uri to (st.videos.indexOfFirst { v -> v.uri == it.uri } + 1) }
        // Everything a clip will be exported with is read now, on the tap: changing Settings, another clip's options or
        // the LUT library mid-batch can't change clips still waiting.
        val cfg = ExportConfig.of(Settings(app))
        val jobs = list.map { st.jobFor(it).copy(cfg = cfg) }
        val lutIds = list.mapNotNull { v -> st.lutFor(v)?.takeIf { st.hasLut(v) } }.distinct()
        // Placeholder methods (cheap); the real ones (encoder-fit checks, recommendations) are worked out off the main thread below.
        st.runs.clear(); list.forEach { st.runs += ClipRun(it.name, st.resolveMode(it, st.clipModes[st.keyOf(it)] ?: st.mode), num = numOf[it.uri] ?: 0) }
        val failedUris = mutableListOf<android.net.Uri>()
        st.busy = true; st.progress = 0f; st.results = emptyList(); st.status = "Preparing…"; st.exportDone = null
        exporter.lastSaved = null
        Diag.start()
        val job = scope.launch {
            val log = mutableListOf<String>()
            var ok = 0; var failed = 0
            try {
                val modes = withContext(Dispatchers.Default) { list.map { modeFor(st, exporter, it) } }
                modes.forEachIndexed { i, m -> if (i < st.runs.size) st.runs[i] = st.runs[i].copy(method = m) }
                // Each LUT once, held for the whole batch; one that can't be read fails only the clips that use it.
                val loaded = withContext(Dispatchers.IO) { lutIds.associateWith { id -> runCatching { exporter.loadLut(id) } } }
                list.forEachIndexed { i, vid ->
                    ensureActive()
                    val m = modes[i]
                    val num = numOf[vid.uri] ?: (i + 1)
                    st.status = (if (m == ExportMode.LOSSLESS) "Copying" else "Exporting") + (if (list.size > 1) " ${i + 1} of ${list.size}" else "") + (if (num != i + 1 || list.size > 1) " · clip $num" else "")
                    if (i < st.runs.size) st.runs[i] = st.runs[i].copy(state = RunState.RUNNING, pct = 0)
                    try {
                        val j0 = jobs[i]
                        val lutId = j0.lutId?.takeIf { j0.lutStrength > 0f && m != ExportMode.LOSSLESS }
                        val j = if (lutId == null) j0 else j0.copy(lut = loaded[lutId]?.getOrThrow() ?: exporter.loadLut(lutId))
                        val main = android.os.Handler(android.os.Looper.getMainLooper())
                        // Progress only moves forward, and updates from an earlier run (or an earlier clip) are dropped.
                        // Only a new whole percent reaches the main thread: a Lossless trim reports every video frame,
                        // which used to queue thousands of updates per second on the UI thread.
                        val lastSent = java.util.concurrent.atomic.AtomicInteger(-1)
                        val prog: (Int) -> Unit = { p0 -> val p = p0.coerceIn(0, 100); if (lastSent.getAndSet(p) != p) main.post {
                            if (st.runId == rid && st.busy) {
                                if (i < st.runs.size && st.runs[i].state == RunState.RUNNING && p > st.runs[i].pct)
                                    st.runs[i] = st.runs[i].copy(pct = p.coerceIn(0, 100))
                                st.progress = maxOf(st.progress, ((i + p.coerceIn(0, 100) / 100f) / n).coerceAtMost(1f))
                            }
                        } }
                        Diag.step("Clip #$num (${i + 1}/${list.size}): ${specLine(vid)}, ${vid.sizeBytes / 1_048_576} MB, mode=$m, squeeze=${j.squeeze}, " +
                            "trim=${j.trim}, format=${j.format}${if (j.fill) " fill" else ""}, lut=${j.lutId != null}, color=${!j.color.isNeutral}, crop=${j.crop}")
                        // Another app can take the video hardware mid-export (a video in a floating window, the camera).
                        // Then wait for it and run the clip again with the same settings; the last try may fall back.
                        val tries = 3
                        var r: ExportResult? = null
                        for (t in 1..tries) {
                            try {
                                r = when (m) {
                                    ExportMode.LOSSLESS -> exporter.exportLossless(j, prog)
                                    ExportMode.REENCODE -> exporter.export(j, prog, interruptible = t < tries)
                                    ExportMode.TAGGED -> exporter.export(j, prog, tagged = true, interruptible = t < tries)
                                }
                                break
                            } catch (e: Interrupted) {
                                ensureActive()   // cancelled meanwhile: stop, and keep "Cancelling…" on screen
                                val wait = if (t == 1) 3000L else 8000L
                                Diag.step("Clip #$num interrupted (${e.cause?.message?.take(120)}); trying again in ${wait / 1000} s")
                                val before = st.status
                                st.status = "Clip $num was interrupted by another app; retrying"
                                if (i < st.runs.size) st.runs[i] = st.runs[i].copy(pct = 0, note = "Retrying")
                                lastSent.set(-1)
                                delay(wait)
                                st.status = before
                                if (t == tries - 1) Diag.step("Clip #$num: last try, fallbacks allowed")
                            }
                        }
                        val res = r!!
                        log += "✓  #$num  ${res.name}\n    ${res.width} × ${res.height}" + (res.note?.let { "\n    $it" } ?: "")
                        ok++
                        if (i < st.runs.size) st.runs[i] = st.runs[i].copy(state = RunState.DONE, pct = 100, note = "${res.width} × ${res.height}")
                    } catch (e: CancellationException) { throw e
                    } catch (e: Throwable) {
                        ensureActive()   // a failure caused by cancelling is a cancel, not a failed clip
                        Diag.step("FAILED: ${e.javaClass.simpleName}: ${e.message}")
                        val why = if (MediaSave.isFull(app, e)) MediaSave.FULL else e.message ?: e.javaClass.simpleName
                        log += "✗  #$num  ${vid.name}\n    $why"
                        failed++; failedUris += vid.uri
                        if (i < st.runs.size) st.runs[i] = st.runs[i].copy(state = RunState.FAILED, note = why)
                    }
                    st.progress = maxOf(st.progress, (i + 1f) / n)
                }
                st.results = log; st.status = ""
                st.exportDone = ExportSummary(ok, failed, "Movies/" + cfg.folder, exporter.lastSaved, failedUris.toList())
            } catch (e: CancellationException) {
                Diag.step("Export cancelled")
                st.status = cancelNote
                throw e
            } finally {
                // Only now is the work really over (copy loops stopped, partial files deleted): a new export may start,
                // and the background service may stop.
                st.busy = false
            }
        }
        st.job = job
        // A job cancelled before it ever ran skips its own finally; this still ends the export.
        job.invokeOnCompletion {
            android.os.Handler(android.os.Looper.getMainLooper()).post { if (st.job === job && st.busy) { st.busy = false; st.status = cancelNote } }
        }
        keepAlive(app)
    }

    /** Keeps the process alive with a progress notification while video or photo saving runs. */
    fun keepAlive(ctx: Context) {
        try {
            val i = Intent(ctx.applicationContext, ExportService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.applicationContext.startForegroundService(i) else ctx.applicationContext.startService(i)
        } catch (e: Exception) {
            Diag.step("Background service not started: $e") // export still runs while the app is open
        }
    }

    /**
     * Asks the running export to stop. [AppState.busy] stays true until it really has (the job's own finally clears
     * it), so a new export can't start alongside a copy that is still unwinding.
     */
    fun cancel(st: AppState, note: String = "Export cancelled.") {
        val j = st.job
        cancelNote = note
        st.runId++                                            // ignore any progress still in flight
        for (i in st.runs.indices) if (st.runs[i].state != RunState.DONE) st.runs[i] = st.runs[i].copy(state = RunState.FAILED, note = "Cancelled")
        // isCompleted, not isActive: a job already cancelling (a second tap, or the notification's Cancel) is still running.
        if (j == null || j.isCompleted) { st.busy = false; st.status = note; return }
        st.status = "Cancelling…"
        j.cancel()
    }

    /** What the status says once a cancelled export has stopped (the user's cancel, or Android's time limit). */
    @Volatile private var cancelNote = "Export cancelled."
}

class ExportService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var watcher: Job? = null
    /** What this service kept alive, so the "finished" notification is about the right thing. */
    private var ranVideos = false
    private var ranPhotos = false
    /** Cancel was tapped in the notification: stop (without a "finished" notification) once the work has wound down. */
    private var cancelRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val st = ExportController.state
        if (intent?.action == ACTION_CANCEL) {
            st?.let { if (it.busy) ExportController.cancel(it); if (it.photoBusy) it.photoCancel = true }
            // Stopping now would drop the foreground state and the wake lock while a copy or a photo is still finishing
            // (the process could be frozen with a half-written temp file). The watcher stops the service once
            // busy / photoBusy really go false; stop here only when nothing is running or watching.
            cancelRequested = true
            if (st == null || (!st.busy && !st.photoBusy) || watcher?.isActive != true) finish(cancelled = true)
            return START_NOT_STICKY
        }
        channel()
        cancelRequested = false                               // new work: an earlier Cancel was about the earlier work
        val type = when {
            Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, progress(st), type) else startForeground(ID, progress(st))
        } catch (e: Exception) { Diag.step("startForeground failed: $e"); stopSelf(); return START_NOT_STICKY }
        if (wake == null) wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "desqueeze:export").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        watcher?.cancel()
        watcher = ExportController.scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            var shown: String? = null
            while (st != null && (st.busy || st.photoBusy)) {
                if (st.busy) ranVideos = true
                if (st.photoBusy) ranPhotos = true
                // Re-post only when the title or percent changed (it was rebuilt and re-sent every second).
                val key = progressKey(st)
                if (key != shown) { shown = key; nm.notify(ID, progress(st)) }
                delay(1000)
            }
            finish(cancelled = cancelRequested)
        }
        return START_NOT_STICKY
    }

    /** Android 15+: the system stops long media-processing jobs after several hours, and the service must stop at once. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        ExportController.state?.let {
            if (it.busy) ExportController.cancel(it, "Android stopped the export after its time limit.")
            if (it.photoBusy) it.photoCancel = true
        }
        finish(cancelled = true)
    }

    private fun finish(cancelled: Boolean) {
        watcher?.cancel()
        val st = ExportController.state
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        // A cancelled video export used to end with a "Photos saved" notification when photos had been saved earlier.
        val photos = ranPhotos && st != null && !st.busy && st.photoRuns.isNotEmpty() && st.photoRuns.none { it.state == RunState.RUNNING || it.state == RunState.WAITING } && st.results.isEmpty()
        if (!cancelled && photos && st != null) {
            val ok = st.photoRuns.count { it.state == RunState.DONE }; val bad = st.photoRuns.size - ok
            nm.notify(ID_DONE, base().setContentTitle(if (bad == 0) "Photos saved" else "Photos saved with problems")
                .setContentText(if (bad == 0) "$ok saved to Pictures" else "$ok saved, $bad failed. Tap for details.")
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true).build())
        } else if (!cancelled && ranVideos && st != null && st.results.isNotEmpty()) {
            val ok = st.results.count { it.startsWith("✓") }; val bad = st.results.size - ok
            nm.notify(ID_DONE, base().setContentTitle(if (bad == 0) "Export finished" else "Export finished with problems")
                .setContentText(if (bad == 0) "$ok saved to Movies" else "$ok saved, $bad failed. Tap for details.")
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true).build())
        }
        wake?.let { if (it.isHeld) it.release() }; wake = null
        ranVideos = false; ranPhotos = false; cancelRequested = false
        stopSelf()
    }

    override fun onDestroy() { watcher?.cancel(); wake?.let { if (it.isHeld) it.release() }; super.onDestroy() }

    private fun channel() {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Exports", NotificationManager.IMPORTANCE_LOW).apply { description = "Progress of de-squeeze exports" })
    }

    private fun base(): Notification.Builder {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setContentIntent(open)
    }

    private fun progressKey(st: AppState): String {
        val photo = !st.busy && st.photoBusy
        return "$photo ${((if (photo) st.photoProgress else st.progress) * 100).toInt()} ${st.status}"
    }

    private fun progress(st: AppState?): Notification {
        val cancel = PendingIntent.getService(this, 1, Intent(this, ExportService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val photo = st != null && !st.busy && st.photoBusy
        val pct = (((if (photo) st?.photoProgress else st?.progress) ?: 0f) * 100).toInt()
        return base().setContentTitle(if (photo) "Saving photos" else st?.status?.ifBlank { null } ?: "Exporting")
            .setContentText("$pct%  ·  you can keep using your phone")
            .setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, pct, false)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Cancel", cancel).build())
            .build()
    }

    companion object {
        const val CHANNEL = "exports"; const val ID = 42; const val ID_DONE = 43
        const val ACTION_CANCEL = "com.desqueeze.app.CANCEL_EXPORT"
    }
}

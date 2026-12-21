package com.desqueeze.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job

enum class Screen { Main, Settings, Limits, Luts, Photos }

/** Double Desqueeze Protection: what to do with a clip that is already tagged as anamorphic. */
enum class TagPolicy(val label: String, val detail: String) {
    KEEP("Keep existing", "Use the file's own factor and ignore the one picked here."),
    REPLACE("Replace tag", "Use the factor picked here instead of the file's."),
    FORCE("Force anyway", "Apply the factor picked here on top of the existing one."),
}

/** Existing non-square pixel-aspect tag of a clip, as a squeeze factor (e.g. 1.33), or null. */
fun existingTag(v: VideoInfo): Float? = v.footage.pixelAspect?.let { (h, w) ->
    if (h <= 0 || w <= 0 || h == w) null else maxOf(h, w).toFloat() / minOf(h, w)
}

/** The sequential flow on the main screen. */
enum class Step(val label: String) { Clips("Clips"), Frame("Frame"), Look("Look"), Export("Export") }

/** Lives above the screens so navigating never loses clips or settings. */
class AppState(settings: Settings, luts: LutManager) {
    private val prefs = settings

    /* Anamorphic photos: each photo has its own settings (squeeze, direction, crop, LUT, colour). */
    var photos by mutableStateOf(listOf<PhotoItem>())
    var photoSel by mutableIntStateOf(0)
    var photoStep by mutableStateOf(PhotoStep.Photos)
    var photoTool by mutableIntStateOf(0)
    /** Settings new photos start with: the last ones edited. */
    var photoDefault by mutableStateOf(PhotoLook(settings.defaultSqueeze, false, null, 1f, ColorAdjust(), 0f))
    val photoLooks = mutableStateMapOf<String, PhotoLook>()
    fun lookOf(p: PhotoItem) = photoLooks[p.uri.toString()] ?: photoDefault
    /** Settings of the selected photo. Setting them changes only that photo. */
    var photoLook: PhotoLook
        get() = photos.getOrNull(photoSel)?.let { lookOf(it) } ?: photoDefault
        set(value) { photos.getOrNull(photoSel)?.let { photoLooks[it.uri.toString()] = value }; photoDefault = value }
    /** Copies part of the selected photo's settings to every photo, e.g. { it.copy(squeeze = …, vertical = …) }. */
    fun applyPhotoToAll(change: (PhotoLook) -> PhotoLook) { photos.forEach { p -> photoLooks[p.uri.toString()] = change(lookOf(p)) } }
    var photoFormat by mutableStateOf(PhotoFormat.JPEG)
    /** Reading photos: (done, total), or null. */
    var photoImporting by mutableStateOf<Pair<Int, Int>?>(null)
    var photoBusy by mutableStateOf(false)
    var photoCancel by mutableStateOf(false)
    var photoProgress by mutableFloatStateOf(0f)
    var photoRunId by mutableIntStateOf(0)
    val photoRuns = mutableStateListOf<ClipRun>()
    /** Notes from the last save, per photo (e.g. what happened to a DNG's preview). */
    var photoResults by mutableStateOf(listOf<String>())
    /** Preview / tool panel split in the Frame and Look steps on phones (dragged by the handle between them). */
    var editorSplit by mutableFloatStateOf(settings.editorSplit.coerceIn(EDITOR_SPLIT_MIN, EDITOR_SPLIT_MAX))
    fun saveEditorSplit() { prefs.editorSplit = editorSplit }
    /** Height of the clip list in the export and photo-save panels (dp), dragged by its grip; kept between exports. */
    var runListDp by mutableFloatStateOf(settings.runListDp.coerceAtLeast(RUN_LIST_COLLAPSED_DP))
    fun saveRunListDp() { prefs.runListDp = runListDp }
    /** Re-encode will try the 10-bit pipeline for this clip (10-bit standard/log, HEVC, setting on, encoder present). */
    fun tenBitReencode(v: VideoInfo) = TenBitPipeline.appliesTo(v, prefs)
    /** 10-bit Re-encode is possible at all with the current settings. */
    val tenBitOn get() = prefs.tenBit && codec == Codec.HEVC && TenBitPipeline.main10Available
    var screen by mutableStateOf(Screen.Main)
    var videos by mutableStateOf(listOf<VideoInfo>())
    var selected by mutableIntStateOf(0)
    /** Squeeze given to clips added from now on (the default, or the last factor picked). */
    var newClipSqueeze by mutableFloatStateOf(settings.defaultSqueeze)
    /** Each clip's own squeeze factor, keyed by uri: different adapters can be mixed in one batch. */
    val clipSqueeze = mutableStateMapOf<String, Float>()
    /** What to do when a clip already carries a pixel-aspect tag (keyed by uri). Missing = not decided yet. */
    val tagPolicy = mutableStateMapOf<String, TagPolicy>()
    var guides by mutableStateOf(settings.guides)
    var keepHdrSetting by mutableStateOf(settings.keepHdr)
    /** Asks the preview to open the full-quality before/after still. */
    var compareRequest by mutableIntStateOf(0)
    /** Issues found right before export, awaiting "Export anyway" / "Review". */
    var preflight by mutableStateOf<List<Pair<String, CompatReport>>?>(null)
    /** Clips the pending preflight / permission request is for (null = all clips). */
    var preflightOnly: Set<android.net.Uri>? = null

    fun keyOf(v: VideoInfo) = v.uri.toString()
    fun squeezeFor(v: VideoInfo) = clipSqueeze[keyOf(v)] ?: newClipSqueeze

    /** Squeeze for the selected clip. Setting it changes only that clip. */
    var squeeze: Float
        get() = videos.getOrNull(selected)?.let { squeezeFor(it) } ?: newClipSqueeze
        set(value) {
            videos.getOrNull(selected)?.let { clipSqueeze[keyOf(it)] = value }
            newClipSqueeze = value
        }

    /** The factor actually applied, after deciding what to do with an existing tag. */
    fun effectiveSqueeze(v: VideoInfo): Float {
        val chosen = squeezeFor(v)
        val existing = existingTag(v) ?: return chosen
        return when (tagPolicy[keyOf(v)]) {
            TagPolicy.KEEP -> existing
            TagPolicy.FORCE -> existing * chosen
            else -> chosen // REPLACE, or not decided yet (warned about before export)
        }
    }
    /** True once the user picks a factor; imports then keep it instead of applying the default. */
    var squeezeChosen by mutableStateOf(false)
    var customSqueeze by mutableStateOf(false)
    var desqueezed by mutableStateOf(true)
    var lutList by mutableStateOf(luts.list())
    /** Each clip's own LUT and strength, keyed by uri: one clip can be graded differently from the next. Missing = no LUT, 100%. */
    val clipLut = mutableStateMapOf<String, String>()
    val clipStrength = mutableStateMapOf<String, Float>()
    fun lutFor(v: VideoInfo): String? = clipLut[keyOf(v)]
    fun strengthFor(v: VideoInfo): Float = clipStrength[keyOf(v)] ?: 1f
    /** LUT of the selected clip. Setting it changes only that clip. */
    var lutId: String?
        get() = videos.getOrNull(selected)?.let { lutFor(it) }
        set(value) { videos.getOrNull(selected)?.let { v -> if (value == null) clipLut.remove(keyOf(v)) else clipLut[keyOf(v)] = value } }
    /** LUT strength of the selected clip. */
    var strength: Float
        get() = videos.getOrNull(selected)?.let { strengthFor(it) } ?: 1f
        set(value) { videos.getOrNull(selected)?.let { clipStrength[keyOf(it)] = value } }
    /** A LUT that actually changes the picture (strength above 0%). */
    fun hasLut(v: VideoInfo) = lutFor(v) != null && strengthFor(v) > 0f

    /** Per-clip colour controls (applied after the LUT) and edge crop (fraction cut from each edge, 0..0.2). */
    val clipColor = mutableStateMapOf<String, ColorAdjust>()
    val clipCrop = mutableStateMapOf<String, Float>()
    fun colorFor(v: VideoInfo) = clipColor[keyOf(v)] ?: ColorAdjust()
    fun cropFor(v: VideoInfo) = clipCrop[keyOf(v)] ?: 0f
    /** Colour controls of the selected clip. */
    var color: ColorAdjust
        get() = videos.getOrNull(selected)?.let { colorFor(it) } ?: ColorAdjust()
        set(value) { videos.getOrNull(selected)?.let { v -> if (value.isNeutral) clipColor.remove(keyOf(v)) else clipColor[keyOf(v)] = value } }
    /** Edge crop of the selected clip. */
    var crop: Float
        get() = videos.getOrNull(selected)?.let { cropFor(it) } ?: 0f
        set(value) { videos.getOrNull(selected)?.let { v -> if (value < 0.0005f) clipCrop.remove(keyOf(v)) else clipCrop[keyOf(v)] = value } }

    /** What needs new pixels on this clip: "LUT", "colour", "crop". Empty = Lossless can copy it. */
    fun editsOf(v: VideoInfo) = listOfNotNull(if (hasLut(v)) "LUT" else null, if (!colorFor(v).isNeutral) "colour" else null,
        if (cropFor(v) > 0f) "crop" else null)
    fun hasEdits(v: VideoInfo) = editsOf(v).isNotEmpty()
    /** "LUT", "colour", "crop", or "edits" when there are several (for "Tagged + …"). */
    fun editsShort(v: VideoInfo) = editsOf(v).let { if (it.size == 1) it[0] else "edits" }
    /** For sentences: "your LUT", "your colour changes", "the edge crop", "your edits (LUT, crop)". */
    fun editsPhrase(v: VideoInfo) = editsOf(v).let { e -> when (e) {
        listOf("LUT") -> "your LUT"; listOf("colour") -> "your colour changes"; listOf("crop") -> "the edge crop"
        else -> "your edits (${e.joinToString(", ")})" } }
    /** Method name as shown for this clip: "Tagged + LUT", "Tagged + crop", "Tagged + edits"… */
    fun methodLabel(v: VideoInfo, m: ExportMode) = if (m == ExportMode.TAGGED) "Tagged + ${editsShort(v)}" else m.label

    /** The tag method becomes Lossless, or Tagged when the clip has edits that need new pixels; Re-encode stays Re-encode. */
    fun resolveMode(v: VideoInfo, m: ExportMode) =
        if (m == ExportMode.REENCODE) ExportMode.REENCODE else if (hasEdits(v)) ExportMode.TAGGED else ExportMode.LOSSLESS
    /** Gives every clip the selected clip's LUT and strength. */
    fun applyLutToAll() {
        val id = lutId; val s = strength
        videos.forEach { v -> val k = keyOf(v); if (id == null) clipLut.remove(k) else clipLut[k] = id; clipStrength[k] = s }
    }
    /** A LUT was deleted from the library: clips that used it go back to no LUT. */
    fun forgetLut(id: String) {
        clipLut.entries.filter { it.value == id }.map { it.key }.forEach { clipLut.remove(it) }
        photoLooks.entries.filter { it.value.lutId == id }.map { it.key }.forEach { k -> photoLooks[k]?.let { photoLooks[k] = it.copy(lutId = null) } }
        if (photoDefault.lutId == id) photoDefault = photoDefault.copy(lutId = null)
    }
    var status by mutableStateOf("")
    var results by mutableStateOf(listOf<String>())
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var job: Job? = null
    var theme by mutableStateOf(settings.theme)
    var accent by mutableStateOf(settings.accent)
    var mode by mutableStateOf(settings.mode)
    var step by mutableStateOf(Step.Clips)
    /** Orientation and desqueeze direction per clip (key = clip uri); a clip without an entry uses Auto. */
    val clipOrientation = mutableStateMapOf<String, Orientation>()
    val clipDirection = mutableStateMapOf<String, Direction>()
    fun orientationOf(v: VideoInfo): Orientation = clipOrientation[keyOf(v)] ?: Orientation.AUTO
    fun directionOf(v: VideoInfo): Direction = clipDirection[keyOf(v)] ?: Direction.AUTO
    /** The clip's full geometry: its own squeeze, orientation and direction. */
    fun geoOf(v: VideoInfo): Geometry = geometry(v, effectiveSqueeze(v), orientationOf(v), directionOf(v))
    /** LUT applied in the live preview (proxy) when a LUT is selected. */
    var lutPreview by mutableStateOf(true)
    /** Per-clip export method chosen by the user (keyed by uri). Missing = follow the default. */
    val clipModes = mutableStateMapOf<String, ExportMode>()
    var followRecommendation by mutableStateOf(settings.followRecommendation)
    var quality by mutableStateOf(settings.quality)
    var codec by mutableStateOf(settings.codec)
    var crashLog by mutableStateOf<String?>(null)
    /** Playback position shared by the Frame and Look previews. */
    val memory = PlayheadMemory()
    /** Per-clip trim (start ms to end ms), keyed by uri. Missing = whole clip. */
    val clipTrim = mutableStateMapOf<String, Pair<Long, Long>>()
    fun trimFor(v: VideoInfo): Pair<Long, Long>? = clipTrim[keyOf(v)]?.takeIf { (a, b) -> a > 0 || b < v.durationMs }
    /** Length that will actually be exported. */
    fun lengthMs(v: VideoInfo): Long = trimFor(v)?.let { (a, b) -> b - a } ?: v.durationMs
    /** Social-ready output frame for Re-encode, and whether to crop to fill it (else black bars). */
    /** Default Fit/Fill for clips that haven't chosen one. */
    var formatFill by mutableStateOf(settings.formatFill)
    /** Output format per clip (key = clip uri). A clip without an entry keeps its original wide frame. */
    val clipFormat = mutableStateMapOf<String, OutFormat>()
    val clipFill = mutableStateMapOf<String, Boolean>()
    fun formatOf(v: VideoInfo): OutFormat = clipFormat[keyOf(v)] ?: OutFormat.ORIGINAL
    fun fillOf(v: VideoInfo): Boolean = clipFill[keyOf(v)] ?: formatFill
    /** Output resolution per clip for formats (Auto = the format's default). */
    val clipRes = mutableStateMapOf<String, OutRes>()
    fun resOf(v: VideoInfo): OutRes = clipRes[keyOf(v)] ?: OutRes.AUTO
    /** Shown after picking a format moved Lossless clips to Re-encode; holds what Undo restores. */
    var formatSwitch by mutableStateOf<FormatSwitch?>(null)
    /** Exposure tool shown with the preview. */
    var scope by mutableStateOf(Scope.OFF)
    /** Scope overlay drawn large (tap it to toggle), and its latest readings for the Exposure panel. */
    var scopeLarge by mutableStateOf(false)
    /** Export progress, per clip; [runId] changes each export so late updates from an earlier run are ignored. */
    val runs = mutableStateListOf<ClipRun>()
    var runId by mutableIntStateOf(0)
    var exportDone by mutableStateOf<ExportSummary?>(null)
    /** Clip import in progress: (done, total), or null when idle. */
    var importing by mutableStateOf<Pair<Int, Int>?>(null)
    /** A LUT file is being read and checked. */
    var lutLoading by mutableStateOf(false)
    /** Screen the LUT library returns to (Settings, or Main when opened from the Look step). */
    var lutsBack by mutableStateOf(Screen.Settings)
    /** Where the scope overlay sits inside the video: x, y as 0..1 of the free space (1, 0 = top-right). */
    var scopePos by mutableStateOf(androidx.compose.ui.geometry.Offset(1f, 0f))
    var scopeStats by mutableStateOf<ScopeMath.Stats?>(null)
    /** Selected tool tab in the Frame / Look steps (preview stays pinned above). */
    var frameTool by mutableIntStateOf(0)
    var lookTool by mutableIntStateOf(0)

    /** Every per-clip map (keyed by clip uri), so a removed clip forgets all of its edits in one place. */
    private val clipMaps: List<MutableMap<String, *>>
        get() = listOf(clipSqueeze, tagPolicy, clipLut, clipStrength, clipColor, clipCrop, clipOrientation, clipDirection,
            clipModes, clipTrim, clipFormat, clipFill, clipRes)
    /** Forgets every edit of the clip with [key], so adding it again starts fresh. */
    fun forgetClip(key: String) {
        clipMaps.forEach { it.remove(key) }
        if (formatSwitch?.previous?.containsKey(key) == true) formatSwitch = null
    }
    /** Any edit beyond the squeeze factor (which new clips keep anyway) on any clip. */
    val hasClipEdits get() = clipMaps.any { it !== clipSqueeze && it.isNotEmpty() }

    /** Removes clip [i]; the selection stays on the same clip (it used to jump to the next one down). */
    fun removeVideo(i: Int) {
        if (i !in videos.indices) return
        val gone = videos[i]
        videos = videos.filterIndexed { j, _ -> j != i }
        forgetClip(keyOf(gone))
        if (photos.none { it.uri == gone.uri }) SessionStore.release(gone.uri)
        selected = (if (i < selected) selected - 1 else selected).coerceIn(0, (videos.size - 1).coerceAtLeast(0))
    }
    /** Removes photo [i], keeping the same photo selected. */
    fun removePhoto(i: Int) {
        if (i !in photos.indices) return
        val gone = photos[i]
        photos = photos.filterIndexed { j, _ -> j != i }
        photoLooks.remove(gone.uri.toString())
        if (videos.none { it.uri == gone.uri }) SessionStore.release(gone.uri)
        photoSel = (if (i < photoSel) photoSel - 1 else photoSel).coerceIn(0, (photos.size - 1).coerceAtLeast(0))
        normalizePhotoFormat()
    }
    /** Removes every photo and its settings. */
    fun clearPhotos() {
        val gone = photos
        photos = emptyList(); photoLooks.clear(); photoResults = emptyList(); photoRuns.clear(); photoSel = 0
        gone.forEach { p -> if (videos.none { it.uri == p.uri }) SessionStore.release(p.uri) }
        normalizePhotoFormat()
    }
    /** DNG output only makes sense while a DNG is in the batch. */
    fun normalizePhotoFormat() { if (photoFormat == PhotoFormat.DNG && photos.none { it.isDng }) photoFormat = PhotoFormat.JPEG }

    fun jobFor(v: VideoInfo) = ExportJob(v, effectiveSqueeze(v), lutFor(v), strengthFor(v), colorFor(v), cropFor(v), orientationOf(v), directionOf(v),
        trim = trimFor(v), format = formatOf(v), fill = fillOf(v), res = resOf(v))
}

/** Clips that were switched to Re-encode because a format was picked: key to (previous mode, previous format). */
data class FormatSwitch(val format: OutFormat, val previous: Map<String, Pair<ExportMode?, OutFormat>>)

/** One clip's line in the export progress panel. */
enum class RunState { WAITING, RUNNING, DONE, FAILED }
data class ClipRun(val name: String, val method: ExportMode, val state: RunState = RunState.WAITING, val pct: Int = 0, val note: String? = null,
    /** Shown while waiting, instead of the export method (e.g. "DNG" for photos). */
    val waitLabel: String? = null,
    /** The clip's number in the list (1-based), shown in front of its name; 0 hides it. */
    val num: Int = 0,
    /** Identifies the item (its uri) when names can repeat, e.g. photos with the same file name. */
    val key: String? = null)
/** Shown after an export finishes, until the user taps Done, so a fast export is never missed. */
data class ExportSummary(val ok: Int, val failed: Int, val folder: String, val lastUri: android.net.Uri?,
    /** Clips that failed, for "Export failed clips again". */
    val failedUris: List<android.net.Uri> = emptyList())

package com.desqueeze.app

/** One clip's pre-export check: what goes in, what comes out, and anything worth knowing first. */
data class CompatReport(
    val rows: List<Pair<String, String>>,
    val issues: List<Pair<Status, String>>,
) {
    val worst: Status get() = when {
        issues.any { it.first == Status.NO } -> Status.NO
        issues.any { it.first == Status.WARN } -> Status.WARN
        else -> Status.OK
    }
    val result: String get() = issues.firstOrNull { it.first == worst }?.second ?: "Ready. No problems found."
}

/** Builds the check from the same data export uses (geometry, encoder fit, decoder support). */
fun compatFor(st: AppState, exporter: Exporter, v: VideoInfo, mode0: ExportMode): CompatReport {
    val mode = st.resolveMode(v, mode0)
    val g = st.geoOf(v)
    val f = v.footage
    val look = lookLabel(f.gamma)
    val input = listOfNotNull(resolutionName(v.displayW, v.displayH), "${v.bitDepth}-bit", look, v.codec).joinToString(" ")
    val tag = existingTag(v); val policy = st.tagPolicy[st.keyOf(v)]
    val picked = st.squeezeFor(v)
    val desq = buildString {
        append(fmtSqueeze(st.effectiveSqueeze(v))); append(if (g.vertical) " vertical" else " horizontal")
        if (tag != null) append(when (policy) {
            TagPolicy.KEEP -> " (file's own tag kept)"
            TagPolicy.FORCE -> " (${fmtSqueeze(tag)} tag × ${fmtSqueeze(picked)})"
            TagPolicy.REPLACE -> " (replaces ${fmtSqueeze(tag)} tag)"
            null -> " (file already tagged ${fmtSqueeze(tag)})"
        })
    }
    val rows = mutableListOf("Input" to input, "Desqueeze" to desq)
    if (st.hasEdits(v)) rows += "Edits" to listOfNotNull(
        if (st.hasLut(v)) "LUT ${(st.strengthFor(v) * 100).toInt()}%" else null,
        st.colorFor(v).summary()?.let { "colour ($it)" },
        if (st.cropFor(v) > 0f) "edge crop %.1f%%".format(st.cropFor(v) * 100) else null).joinToString(", ")
    val issues = mutableListOf<Pair<Status, String>>()

    if (tag != null && policy == null)
        issues += Status.WARN to "This video already contains a ${fmtSqueeze(tag)} desqueeze tag. Choose Keep, Replace or Force in the Frame step."
    // A FORCE choice can outlive the tag (e.g. a policy kept for a clip whose tag reads differently now): only warn with one.
    if (policy == TagPolicy.FORCE && tag != null)
        issues += Status.WARN to "Double desqueeze: ${fmtSqueeze(tag)} × ${fmtSqueeze(picked)} = ${fmtSqueeze(tag * picked)}. Only right if the footage really was squeezed twice."

    st.trimFor(v)?.let { (a, b) ->
        rows += "Length" to "${fmtDuration(b - a)} of ${fmtDuration(v.durationMs)} (${fmtDuration(a)}–${fmtDuration(b)})"
        if (mode == ExportMode.LOSSLESS)
            issues += Status.OK to "Lossless trim starts on the nearest keyframe at or before ${fmtDuration(a)}, usually under a second earlier."
    }
    if (mode == ExportMode.LOSSLESS) {
        if (rotatedStretch(g))
            issues += Status.WARN to "Turned 90° and stretched: players apply Lossless's rotation and stretch tags in different orders, so phone " +
                "galleries may show ${g.ratioLabel(misreadRatio(g))} instead of ${g.ratioLabel()}. Re-encode bakes the right shape into the pixels."
        rows += "Output" to "${g.outW} × ${g.outH} on screen (pixels unchanged)"
        val f = st.formatOf(v)
        // A real conflict (not just advice): the chosen format can't be made without re-encoding.
        if (f != OutFormat.ORIGINAL)
            issues += Status.NO to "${f.short} can't be made in Lossless: this clip would export in its original wide frame. Switch it to Re-encode, or pick Wide."
        rows += "Encoder" to "Not used (Lossless)"
    } else {
        val mime = if (st.codec == Codec.HEVC && Exporter.hasEncoder("video/hevc")) "video/hevc" else "video/avc"
        val tagged = mode == ExportMode.TAGGED
        val fmt = st.formatOf(v)
        val (w, h, _) = if (tagged) exporter.taggedSize(g, v.fps, mime) else exporter.targetSize(g, v.fps, mime, fmt, st.resOf(v))
        val (tw, th) = if (tagged) g.dispW to g.dispH else reencodeTarget(g, fmt, st.resOf(v))
        val maxW = DeviceCaps.maxWidthAt(mime, th)
        rows += "Output" to if (tagged) "$tw × $th pixels, tagged to show ${g.ratioLabel()} (${g.outW} × ${g.outH} shape)"
            else if (fmt == OutFormat.ORIGINAL) "$tw × $th"
            else "$tw × $th, ${st.formatOf(v).short} for ${st.formatOf(v).where} (" +
                (if (st.fillOf(v)) "cropped to fill, ${fillKeepsPercent(g, st.formatOf(v))}% of the picture kept" else "fitted with black bars") + ")"
        rows += "Your encoder" to (maxW?.let { "Max width $it at $th tall (${if (mime == "video/hevc") "HEVC" else "H.264"})" } ?: "Can't encode $th px tall")
        if (!DeviceCaps.canDecode(v.codec, v.bitDepth))
            issues += Status.NO to "This phone can't decode ${v.bitDepth}-bit ${v.codec}, so Re-encode will fail. Use Lossless."
        if (tagged && fmt != OutFormat.ORIGINAL)
            issues += Status.NO to "${fmt.short} can't be made in ${st.methodLabel(v, ExportMode.TAGGED)}: it keeps the clip's own frame and only tags it wide. Switch to Re-encode for ${fmt.short}, or pick Wide."
        if (w < tw || h < th)
            issues += (if (w.toFloat() / tw >= 0.75f) Status.WARN else Status.NO) to
                "Output will be scaled to $w × $h (${w * 100 / tw}% size)." + when {
                    tagged -> " Lossless keeps full resolution."
                    fmt == OutFormat.ORIGINAL -> if (st.hasEdits(v)) " ${st.methodLabel(v, ExportMode.TAGGED)} keeps all ${g.dispW} × ${g.dispH} pixels with ${st.editsPhrase(v)}." else " Lossless keeps full resolution."
                    else -> ""
                }
        if (tagged)
            issues += Status.WARN to "Tagged files rely on a pixel-aspect tag: editors (Resolve, Premiere, Final Cut) and VLC show them ${g.ratioLabel()}, " +
                "but phone galleries, WhatsApp, Instagram, YouTube and other social apps may ignore the tag and show the picture squeezed. Use Re-encode for files you'll share."
        if (!tagged && fmt != OutFormat.ORIGINAL && st.fillOf(v) && fillKeepsPercent(g, fmt) < 60)
            issues += Status.WARN to "Filling ${st.formatOf(v).short} crops away ${100 - fillKeepsPercent(g, st.formatOf(v))}% of the wide picture. Fit keeps it all with black bars."
        if (v.bitDepth >= 10 && v.footage.hdr == null) {
            if (st.tenBitReencode(v)) rows += "Bit depth" to "10-bit HEVC (Main 10); falls back to 8-bit if this phone refuses"
            else issues += Status.WARN to "10-bit becomes 8-bit: " + when {
                !TenBitPipeline.main10Available -> "this phone has no 10-bit HEVC encoder."
                st.codec != Codec.HEVC -> "10-bit needs HEVC (Codec in Settings)."
                else -> "\"Keep 10-bit clips 10-bit\" is off in Settings."
            } + " Lossless keeps 10-bit."
        }
        if (v.footage.hdr != null && st.keepHdrSetting && st.tenBitReencode(v))
            rows += "Bit depth" to "10-bit HEVC (Main 10), kept as ${v.footage.hdr}"
        if (v.footage.hdr != null && !st.keepHdrSetting)
            issues += Status.WARN to "HDR will be converted to SDR (Keep HDR is off in Settings)."
    }
    // An MP4 can't hold PCM; only an untrimmed Lossless copy keeps it.
    if (v.audio?.contains("PCM") == true && (mode != ExportMode.LOSSLESS || st.trimFor(v) != null)) rows += "Sound" to "${v.audio}, converted to AAC"
    rows += "Result" to (when (issues.maxOfOrNull { it.first.ordinal } ?: 0) { 0 -> "✓ Ready"; 1 -> "⚠ Check before export"; else -> "✗ Won't work as set" })
    return CompatReport(rows, issues)
}

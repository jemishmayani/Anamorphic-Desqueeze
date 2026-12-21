package com.desqueeze.app

import android.content.Context

enum class Quality(val label: String, val bitsPerPixel: Float) {
    MAX("Maximum Quality", 0.30f), HIGH("High Quality", 0.18f), BALANCED("Balanced", 0.10f), SMALL("Smaller File", 0.05f)
}
enum class Codec(val label: String) { HEVC("HEVC / H.265 (preferred)"), H264("H.264 (compatibility)") }
/**
 * Two choices for the user: the tag method, or REENCODE (de-squeezed pixels every app shows wide).
 * The tag method resolves per clip (see AppState.resolveMode): without a LUT it is LOSSLESS (the file is copied and
 * tagged); with a LUT it is TAGGED (re-encoded in the clip's own pixel grid with the LUT baked in, then tagged).
 */
enum class ExportMode(val label: String) { LOSSLESS("Lossless"), REENCODE("Re-encode"), TAGGED("Tagged") }
enum class ThemeMode(val label: String) { SYSTEM("System"), DARK("Dark"), LIGHT("Light") }

val PRESETS = listOf(1.0f, 1.2f, 1.33f, 1.5f, 1.55f, 1.6f, 1.8f, 2.0f)

class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** A saved choice, or [def] when it's missing or names a value that no longer exists (never crashes the launch). */
    private inline fun <reified E : Enum<E>> enumPref(key: String, def: E): E =
        runCatching { p.getString(key, null) }.getOrNull()?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: def
    var guides: Guides get() = Guides.decode(p.getString("guides", null)); set(v) = p.edit().putString("guides", v.encode()).apply()
    var defaultSqueeze: Float get() = p.getFloat("squeeze", 1.33f); set(v) = p.edit().putFloat("squeeze", v).apply()
    var quality: Quality get() = enumPref("quality", Quality.HIGH); set(v) = p.edit().putString("quality", v.name).apply()
    var codec: Codec get() = enumPref("codec", Codec.HEVC); set(v) = p.edit().putString("codec", v.name).apply()
    var keepHdr: Boolean get() = p.getBoolean("hdr", true); set(v) = p.edit().putBoolean("hdr", v).apply()
    /** Re-encode 10-bit standard/log clips with the app's own 10-bit pipeline (falls back to 8-bit if the phone refuses). */
    var tenBit: Boolean get() = p.getBoolean("tenBit", true); set(v) = p.edit().putBoolean("tenBit", v).apply()
    /** Copy the source's recording date and GPS location into re-encoded / trimmed exports. */
    var preserveMeta: Boolean get() = p.getBoolean("meta", true); set(v) = p.edit().putBoolean("meta", v).apply()
    var folder: String get() = (p.getString("folder", null)?.takeIf { it.isNotBlank() } ?: "AnamorphicDesqueeze"); set(v) = p.edit().putString("folder", v).apply()
    var mode: ExportMode get() = enumPref("mode", ExportMode.LOSSLESS); set(v) = p.edit().putString("mode", v.name).apply()
    /** New clips use their own recommendation unless the user picks a fixed default method. */
    var followRecommendation: Boolean get() = p.getBoolean("followRec", true); set(v) = p.edit().putBoolean("followRec", v).apply()
    var accent: Accent get() = enumPref("accent", Accent.ICE)
        set(v) = p.edit().putString("accent", v.name).apply()
    var theme: ThemeMode get() = enumPref("theme", ThemeMode.SYSTEM); set(v) = p.edit().putString("theme", v.name).apply()
    var format: OutFormat get() = enumPref("format", OutFormat.ORIGINAL)
        set(v) = p.edit().putString("format", v.name).apply()
    var formatFill: Boolean get() = p.getBoolean("formatFill", false); set(v) = p.edit().putBoolean("formatFill", v).apply()
    var notifAsked: Boolean get() = p.getBoolean("notifAsked", false); set(v) = p.edit().putBoolean("notifAsked", v).apply()
    /** Share of the editor's height given to the preview on phones (the rest is the tool panel). */
    var editorSplit: Float get() = p.getFloat("editorSplit", EDITOR_SPLIT_DEFAULT); set(v) = p.edit().putFloat("editorSplit", v).apply()
    /** Height (dp) of the clip list in the export / photo-save panel, as last dragged. */
    var runListDp: Float get() = p.getFloat("runListDp", RUN_LIST_COLLAPSED_DP); set(v) = p.edit().putFloat("runListDp", v).apply()
}

const val EDITOR_SPLIT_DEFAULT = 0.5f
const val EDITOR_SPLIT_MIN = 0.28f
const val EDITOR_SPLIT_MAX = 0.78f
/** The export panel's clip list when it's small: about 3¾ lines, as it has always been. */
const val RUN_LIST_COLLAPSED_DP = 90f

/** "1.5×", "1.33×", "2.0×": two decimals, or one when the second is 0 (rounded first, so 1.2 isn't shown as 1.20). */
fun fmtSqueeze(f: Float): String {
    val hundredths = Math.round(f * 100.0)
    val v = hundredths / 100.0
    return String.format(java.util.Locale.ROOT, if (hundredths % 10 == 0L) "%.1f" else "%.2f", v) + "×"
}

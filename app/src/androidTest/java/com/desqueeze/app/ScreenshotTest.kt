package com.desqueeze.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Screenshots of the export panel and the scopes, saved to files/shots on the device. Run by the UI tests
 * workflow; the pictures come back as a build artifact so layout changes can be looked at.
 */
class ScreenshotTest {
    @get:Rule val rule = createComposeRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun save(name: String) {
        rule.waitForIdle()
        Thread.sleep(600); rule.waitForIdle()
        val img = rule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun state(): AppState {
        val settings = Settings(ctx)
        settings.runListDp = RUN_LIST_COLLAPSED_DP
        val st = AppState(settings, LutManager(ctx))
        st.runs.clear()
        for (i in 1..18) {
            val s = when { i <= 3 -> RunState.DONE; i == 4 -> RunState.RUNNING; else -> RunState.WAITING }
            st.runs += ClipRun("dji_mimo_20261214_1532%02d_%04d.mp4".format(i, 2000 + i),
                if (i % 3 == 0) ExportMode.LOSSLESS else ExportMode.REENCODE, s, pct = if (s == RunState.RUNNING) 37 else if (s == RunState.DONE) 100 else 0,
                note = if (s == RunState.DONE) "Done" else null, num = i)
        }
        st.busy = true; st.progress = 0.2f
        return st
    }

    @Composable
    private fun Phone(st: AppState) {
        AppTheme(true) {
            Box(Modifier.fillMaxSize().background(Color(0xFF101318))) {
                Column(Modifier.fillMaxSize()) {
                    Text("Anamorphic De-Squeeze", style = MaterialTheme.typography.titleLarge, color = Color.White,
                        modifier = Modifier.padding(20.dp))
                    Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 20.dp).background(Color(0xFF1B2028)), contentAlignment = Alignment.Center) {
                        Text("(preview)", color = Color.Gray)
                    }
                    StepBar(st) {}
                }
            }
        }
    }

    @Test fun exportPanel() {
        val st = state()
        rule.setContent { Phone(st) }
        save("export-collapsed")
        rule.onNode(hasContentDescription("Clip list size", substring = true)).performTouchInput {
            swipe(center, center - Offset(0f, 2000f), durationMillis = 600)
        }
        save("export-expanded")
        rule.onNode(hasContentDescription("Clip list size", substring = true)).performTouchInput {
            swipe(center, center + Offset(0f, 350f), durationMillis = 400)
        }
        save("export-part")
    }

    /** A test chart: grey ramp, colour bars, a skin-tone patch, a dark corner and a blown-out highlight. */
    private fun chart(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); val p = Paint()
        p.shader = LinearGradient(0f, 0f, w.toFloat(), 0f, 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h * 0.3f, p); p.shader = null
        val bars = intArrayOf(0xFFBFBFBF.toInt(), 0xFFBFBF00.toInt(), 0xFF00BFBF.toInt(), 0xFF00BF00.toInt(), 0xFFBF00BF.toInt(), 0xFFBF0000.toInt(), 0xFF0000BF.toInt())
        val bw = w / bars.size.toFloat()
        bars.forEachIndexed { i, col -> p.color = col; c.drawRect(i * bw, h * 0.3f, (i + 1) * bw, h * 0.62f, p) }
        p.shader = LinearGradient(0f, 0f, w.toFloat(), 0f, 0xFF3A2418.toInt(), 0xFFE8B898.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, h * 0.62f, w * 0.6f, h.toFloat(), p); p.shader = null
        p.color = 0xFF050505.toInt(); c.drawRect(w * 0.6f, h * 0.62f, w * 0.8f, h.toFloat(), p)
        p.color = 0xFFFFFFFF.toInt(); c.drawRect(w * 0.8f, h * 0.62f, w.toFloat(), h.toFloat(), p)
        return b
    }

    private fun scopeShot(name: String, list: List<Scope>) {
        val (sw, sh) = ScopeEngine.sampleSize(16f / 9f, Scope.WAVEFORM)
        val src = chart(sw, sh)
        val data = list.associateWith { ScopeEngine(it).compute(src) }
        val pic = src.asImageBitmap()
        rule.setContent {
            AppTheme(true) {
                Column(Modifier.fillMaxSize().background(Color(0xFF101318)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    list.forEach { s ->
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                            Image(pic, null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
                            ScopeOverlay(s, data[s], large = true, onLarge = {}, pos = Offset(1f, 0f), onPos = {}, onClose = {})
                        }
                    }
                }
            }
        }
        save(name)
    }

    @Test fun scopesHistogramWaveform() = scopeShot("scopes-1", listOf(Scope.HISTOGRAM, Scope.WAVEFORM))
    @Test fun scopesParadeVector() = scopeShot("scopes-2", listOf(Scope.PARADE, Scope.VECTORSCOPE))

    @Test fun scopesFalseColor() {
        val (fw, fh) = ScopeEngine.sampleSize(16f / 9f, Scope.FALSE_COLOR)
        val src = chart(fw, fh)
        val fc = ScopeEngine(Scope.FALSE_COLOR).compute(src)!!.falseColor!!
        val pic = src.asImageBitmap()
        rule.setContent {
            AppTheme(true) {
                Column(Modifier.fillMaxSize().background(Color(0xFF101318)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) { Image(pic, null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds) }
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                        Image(fc, null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
                        ScopeOverlay(Scope.FALSE_COLOR, null, large = false, onLarge = {}, pos = Offset(1f, 0f), onPos = {}, onClose = {})
                    }
                }
            }
        }
        save("scopes-3-false-color")
    }
}

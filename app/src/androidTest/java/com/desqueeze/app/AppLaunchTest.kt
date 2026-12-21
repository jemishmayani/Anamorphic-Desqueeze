package com.desqueeze.app

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The app starts, survives being recreated, and a temp-file sweep leaves fresh files alone. */
@RunWith(AndroidJUnit4::class)
class AppLaunchTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun launchesAndRecreates() {
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            s.onActivity { assertTrue(!it.isFinishing) }
            s.recreate()
            s.onActivity { assertTrue(!it.isFinishing) }
        }
    }

    @Test fun sweepKeepsFreshTempFiles() {
        val f = java.io.File(ctx.cacheDir, "export_test_${System.nanoTime()}.mp4").apply { writeText("x") }
        Exporter.sweepTemp(ctx)
        assertTrue("a file written just now must survive the sweep", f.exists())
        f.delete()
    }
}

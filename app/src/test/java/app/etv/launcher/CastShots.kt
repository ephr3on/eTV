package app.etv.launcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Pictures of eTV Cast's player screen (1920 × 1080), over a stand-in picture: the controls, a
 * skip, an error, what's next, loading. Not a real test: it's how the screen can be looked at
 * without a TV. Run: ./gradlew testDebugUnitTest --tests '*CastShots*'  →  app/build/shots/
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CastShots {

    private val out = File(System.getProperty("shots.dir") ?: "build/shots").apply { mkdirs() }

    private fun save(v: View, name: String) {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, 1920, 1080)
        val bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        FileOutputStream(File(out, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun player() {
        val ctx = RuntimeEnvironment.getApplication()
        for (theme in listOf(0, 3)) {
            for (kind in listOf("controls", "controls-up", "pickers", "seek", "skip", "error", "upnext", "loading", "sleep", "film", "subs-panel", "langs-panel")) {
                try {
                    val p = Prefs(ctx)
                    p.theme = theme
                    p.accent = if (theme == 0) 1 else 0
                    // Theme 3's pictures show another subtitle look: yellow, in a shaded box.
                    Cast.prefs(ctx).edit().putInt(Cast.SUBTITLE_COLOR, if (theme == 3) 1 else 0)
                        .putInt(Cast.SUBTITLE_BOX, if (theme == 3) 1 else 0).commit()
                    p.setupShown = true
                    p.athanSetupShown = true
                    val c = Robolectric.buildActivity(CastActivity::class.java).create().start()
                    shadowOf(Looper.getMainLooper()).idle()
                    c.get().preview(kind)
                    shadowOf(Looper.getMainLooper()).idle()
                    if (kind.endsWith("-panel")) {
                        // The screen with the panel over it, as one picture.
                        val bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog()
                        for (v in listOfNotNull(c.get().window.decorView, sheet?.window?.decorView)) {
                            v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
                            v.layout(0, 0, 1920, 1080)
                            v.draw(canvas)
                        }
                        FileOutputStream(File(out, "cast-$kind-theme$theme.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        sheet?.dismiss()
                    } else {
                        save(c.get().window.decorView, "cast-$kind-theme$theme")
                    }
                    c.stop().destroy()
                } catch (e: Throwable) {
                    File(out, "error-cast-$kind-$theme.txt").writeText(e.stackTraceToString())
                }
            }
        }
    }
}

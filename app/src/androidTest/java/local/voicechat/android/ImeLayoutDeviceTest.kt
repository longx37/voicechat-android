package local.voicechat.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImeLayoutDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun repeatedKeyboardOpeningKeepsInputJustAboveIme() {
        repeat(3) { cycle ->
            compose.onNode(hasSetTextAction()).performClick()
            compose.waitUntil(6000) {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            compose.waitForIdle()
            // Wait for the platform IME animation, not for speech or an API request.
            Thread.sleep(400)
            val bounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInWindow
            var imeTop = 0
            var tolerance = 0f
            compose.runOnUiThread {
                val decor = compose.activity.window.decorView
                val bottom = ViewCompat.getRootWindowInsets(decor)!!.getInsets(WindowInsetsCompat.Type.ime()).bottom
                imeTop = decor.height - bottom
                tolerance = 76 * decor.resources.displayMetrics.density
            }
            val gap = imeTop - bounds.bottom
            assertTrue("Keyboard cycle $cycle left gap=$gap px, imeTop=$imeTop, inputBottom=${bounds.bottom}", gap >= -8 && gap <= tolerance)
            compose.runOnUiThread {
                WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
            }
            compose.waitUntil(6000) {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
    }
}

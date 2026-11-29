package local.voicechat.android

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Measures the native layout without sending messages or modifying the owner's records. */
@RunWith(AndroidJUnit4::class)
class ChatLayoutDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun landscapeInputAndSendUseTheSameNativeHeight() {
        var previous = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        compose.activityRule.scenario.onActivity {
            previous = it.requestedOrientation
            it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        try {
            compose.waitUntil(10_000) { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            compose.waitForIdle()
            val input = compose.onNodeWithTag("chat-input").fetchSemanticsNode().boundsInRoot
            val send = compose.onNodeWithContentDescription("发送").fetchSemanticsNode().boundsInRoot
            val history = compose.onNodeWithContentDescription("历史记录").fetchSemanticsNode().boundsInRoot
            val settings = compose.onNodeWithContentDescription("设置").fetchSemanticsNode().boundsInRoot
            assertEquals(input.top, send.top, 1f)
            assertEquals(input.bottom, send.bottom, 1f)
            assertEquals(history.left, send.left, 1f)
            assertEquals(settings.right, send.right, 1f)
        } finally {
            compose.activityRule.scenario.onActivity { it.requestedOrientation = previous }
        }
    }
}

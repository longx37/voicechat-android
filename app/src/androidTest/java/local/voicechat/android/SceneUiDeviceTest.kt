package local.voicechat.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SceneUiDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun historyCoversTheRootAndSettingsAreSeparated() {
        compose.waitForIdle()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("历史记录").performClick()
        val overlay = compose.onNodeWithTag("history-overlay").fetchSemanticsNode().boundsInRoot
        assertEquals(root.top, overlay.top, 1f); assertEquals(root.bottom, overlay.bottom, 1f)
        compose.onNodeWithContentDescription("返回对话").performClick()
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("语音", useUnmergedTree = true).performClick()
        compose.onNodeWithText("回复后自动朗读").assertExists()
        compose.onNodeWithText("API Key").assertDoesNotExist()
        compose.onNodeWithText("显示", useUnmergedTree = true).performClick()
        compose.onNodeWithText("选择背景图片").assertExists()
        compose.onNodeWithTag("portrait-toggle").assertIsOn().performClick().assertIsOff()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("portrait-toggle").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("查看换装与表情规则").assertExists()
    }
}

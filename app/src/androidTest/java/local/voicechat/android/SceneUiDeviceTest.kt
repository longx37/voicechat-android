package local.voicechat.android

import androidx.compose.ui.semantics.SemanticsActions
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
    @Test fun longPressHidesUiAndAScreenTapRestoresItAfterRecreation() {
        val fullscreen = hasContentDescription("切换全屏")
        val bottomControl = if (compose.onAllNodes(fullscreen).fetchSemanticsNodes().isNotEmpty())
            compose.onNode(fullscreen) else compose.onNodeWithContentDescription("停止生成")
        bottomControl.assertHasClickAction()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        compose.onNodeWithTag("dialogue-panel").performTouchInput { longClick() }
        compose.onNodeWithTag("dialogue-panel").assertExists()
        compose.onNodeWithTag("scene-blank-area").performTouchInput { longClick(center) }
        compose.onNodeWithTag("dialogue-panel").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithTag("show-ui-overlay").assertExists()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("show-ui-overlay").performTouchInput { click(center) }
        compose.onNodeWithTag("dialogue-panel").assertExists()
        compose.onNode(hasSetTextAction()).assertExists()
        val toggleFullscreen = compose.onAllNodes(fullscreen).fetchSemanticsNodes().isNotEmpty()
        if (toggleFullscreen) compose.onNode(fullscreen).performClick()
        val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("历史记录").performClick()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription("切换全屏").assertDoesNotExist()
        compose.onNodeWithTag("history-overlay").performTouchInput { click(input.center) }
        compose.onNodeWithTag("history-overlay").assertExists()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription("返回对话").performClick()
        compose.onNode(hasSetTextAction()).assertExists()
        compose.onNodeWithTag("dialogue-panel").assertExists()
        if (toggleFullscreen) compose.onNode(fullscreen).performClick()
    }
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

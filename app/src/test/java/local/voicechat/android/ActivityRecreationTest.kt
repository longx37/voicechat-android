package local.voicechat.android

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivityRecreationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var context: Application

    @Before fun saveCompletedResult() {
        context = ApplicationProvider.getApplicationContext()
        completedResult(context)
    }

    @After fun cleanResult() { File(context.filesDir, "results").deleteRecursively() }

    @Test fun backgroundTransparencyControlsSaveIndependentlyAndSurviveRecreation() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            compose.onNodeWithContentDescription("设置").performClick()
            compose.onNodeWithText("显示", useUnmergedTree = true).performClick()
            val values = listOf("dialogue" to 21, "input" to 43, "history" to 65)
            for ((panel, percent) in values) compose.onNodeWithTag("$panel-transparency-slider")
                .performSemanticsAction(SemanticsActions.SetProgress) { it(percent.toFloat()) }
            scenario.recreate()
            compose.onNodeWithText("对话框：21%").assertExists()
            compose.onNodeWithText("输入框：43%").assertExists()
            compose.onNodeWithText("聊天记录：65%").assertExists()
            for ((panel, percent) in values)
                assertEquals(percent, context.getSharedPreferences("chat-ui", 0).getInt("transparency:$panel", -1))
        }
    }

    @Test fun completedVoiceCanBePlayedAndExportedAfterActivityRecreation() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).putExtra("voice_test", true)).use { scenario ->
            scenario.onActivity {
                val controller = ViewModelProvider(it)[BenchmarkViewModel::class.java]
                assertSame(it.application, controller.getApplication<Application>())
                assertNotNull("Saved result missing before recreation", controller.state.value.result)
            }
            scenario.recreate()
            scenario.onActivity {
                assertNotNull("Saved result missing after recreation", ViewModelProvider(it)[BenchmarkViewModel::class.java].state.value.result)
            }
            compose.waitForIdle()
            compose.onNodeWithText("播放生成的语音").assertExists()
            compose.onNodeWithText("导出语音和测试报告").assertExists()
        }
    }

    @Test fun actualActivityRetainsControllerAndSelectedStepsWhenRecreated() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).putExtra("voice_test", true)).use { scenario ->
            lateinit var before: BenchmarkViewModel
            scenario.onActivity {
                before = ViewModelProvider(it)[BenchmarkViewModel::class.java]
                before.selectSteps(8)
                before.editText("お茶を飲みましょう。")
            }
            scenario.recreate()
            scenario.onActivity {
                val after = ViewModelProvider(it)[BenchmarkViewModel::class.java]
                assertSame(before, after)
                assertEquals(8, after.state.value.steps)
                assertEquals("お茶を飲みましょう。", after.state.value.inputText)
            }
        }
    }
    @Test fun voiceFilesPageDeletesLegacyAudioAndTestPageRefreshesResult() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).putExtra("voice_test", true)).use {
            compose.onNodeWithText("‹ 返回设置").performClick()
            compose.onNodeWithText("语音", useUnmergedTree = true).performClick()
            compose.onNodeWithText("语音文件 · 播放与删除").performScrollTo().performClick()
            compose.onNodeWithText("语音文件").assertExists()
            compose.onNodeWithContentDescription("删除语音").performClick()
            compose.onNodeWithText("删除").performClick()
            compose.waitUntil(5000) { !File(context.filesDir, "results/voice.wav").exists() }
            compose.onNodeWithText("‹ 返回").performClick()
            compose.onNodeWithText("语音", useUnmergedTree = true).performClick()
            compose.onNodeWithText("语音测试与模型导入").performScrollTo().performClick()
            compose.onNodeWithText("播放生成的语音").assertDoesNotExist()
        }
    }
    @Test
    @Config(qualifiers = "w900dp-h450dp-land")
    fun landscapeButtonsAlignWithDialogueAndSendSpansBothColumns() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            fun checkAlignment() {
                compose.waitForIdle()
                val panel = compose.onNodeWithTag("dialogue-panel").fetchSemanticsNode().boundsInRoot
                val history = compose.onNodeWithContentDescription("历史记录").fetchSemanticsNode().boundsInRoot
                val settings = compose.onNodeWithContentDescription("设置").fetchSemanticsNode().boundsInRoot
                val exit = compose.onNodeWithContentDescription("退出").fetchSemanticsNode().boundsInRoot
                val send = compose.onNodeWithContentDescription("发送").fetchSemanticsNode().boundsInRoot
                val input = compose.onNodeWithTag("chat-input").fetchSemanticsNode().boundsInRoot
                assertEquals(panel.top, history.top, 1f)
                assertEquals(panel.bottom, exit.bottom, 1f)
                assertEquals(history.left, send.left, 1f)
                assertEquals(settings.right, send.right, 1f)
                assertEquals(input.top, send.top, 1f)
                assertEquals(input.bottom, send.bottom, 1f)
                assertEquals(panel.right, input.right, 1f)
            }
            checkAlignment()
            scenario.recreate()
            checkAlignment()
        }
    }

    @Test fun chatBackupControlsRemainReachableAfterSettingsRecreation() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            compose.onNodeWithContentDescription("设置").performClick()
            compose.onNodeWithText("数据", useUnmergedTree = true).performClick()
            compose.onNodeWithText("导出聊天备份").performScrollTo().assertIsEnabled()
            compose.onNodeWithText("导入聊天备份").performScrollTo().assertIsEnabled()
            scenario.recreate()
            compose.onNodeWithText("导出聊天备份").performScrollTo().assertIsEnabled()
            compose.onNodeWithText("导入聊天备份").performScrollTo().assertIsEnabled()
        }
    }
}

package local.voicechat.android

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.*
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
            compose.onNodeWithText("语音文件 · 播放与删除").performScrollTo().performClick()
            compose.onNodeWithText("语音文件").assertExists()
            compose.onNodeWithContentDescription("删除语音").performClick()
            compose.onNodeWithText("删除").performClick()
            compose.waitUntil(5000) { !File(context.filesDir, "results/voice.wav").exists() }
            compose.onNodeWithText("‹ 返回").performClick()
            compose.onNodeWithText("语音测试与模型导入").performScrollTo().performClick()
            compose.onNodeWithText("播放生成的语音").assertDoesNotExist()
        }
    }
}

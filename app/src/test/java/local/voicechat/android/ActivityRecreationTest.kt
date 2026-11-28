package local.voicechat.android

import android.app.Application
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
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertEquals(context.filesDir, it.filesDir)
                assertNotNull("Disk lookup failed in Activity: ${it.filesDir}", local.voicechat.android.speech.BenchmarkEngine.lastResult(it))
                assertNotNull("Disk lookup failed in Application: ${it.application.filesDir}", local.voicechat.android.speech.BenchmarkEngine.lastResult(it.application))
                assertNotNull("Saved result missing before recreation", ViewModelProvider(it)[BenchmarkViewModel::class.java].state.value.result)
            }
            scenario.recreate()
            scenario.onActivity {
                assertNotNull("Saved result missing after recreation", ViewModelProvider(it)[BenchmarkViewModel::class.java].state.value.result)
            }
            compose.waitForIdle()
            println(compose.onRoot(useUnmergedTree = true).printToString())
            compose.onNodeWithText("播放生成的语音").assertExists()
            compose.onNodeWithText("导出语音和测试报告").assertExists()
        }
    }

    @Test fun actualActivityRetainsControllerAndSelectedStepsWhenRecreated() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var before: BenchmarkViewModel
            scenario.onActivity {
                before = ViewModelProvider(it)[BenchmarkViewModel::class.java]
                before.selectSteps(8)
            }
            scenario.recreate()
            scenario.onActivity {
                val after = ViewModelProvider(it)[BenchmarkViewModel::class.java]
                assertSame(before, after)
                assertEquals(8, after.state.value.steps)
            }
        }
    }
}

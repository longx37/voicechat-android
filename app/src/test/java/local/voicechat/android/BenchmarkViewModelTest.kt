package local.voicechat.android

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import local.voicechat.android.speech.BenchmarkEngine
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BenchmarkViewModelTest {
    private lateinit var context: Application
    private val store = ViewModelStore()

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        completedResult(context)
        val pack = BenchmarkEngine.pack(context).apply { mkdirs() }
        File(pack, "manifest.json").writeText("{}")
        File(pack, "verified.ok").writeText("test fixture")
    }

    @After fun cleanup() {
        store.clear()
        shadowOf(Looper.getMainLooper()).idle()
        File(context.filesDir, "results").deleteRecursively()
        BenchmarkEngine.pack(context).deleteRecursively()
    }

    private fun owner() = object : ViewModelStoreOwner { override val viewModelStore = store }

    @Test fun freshControllerRecoversCompletedFilesWithoutRegenerating() {
        val controller = BenchmarkViewModel(context)
        assertEquals("voice.wav", controller.state.value.result?.name)
        assertTrue(controller.state.value.status.contains("已恢复"))
    }

    @Test fun pendingGenerationAndProgressSurviveOwnerRecreation() {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val controller = BenchmarkViewModel(context, generateAudio = { _, _, progress ->
            calls++
            progress("正在生成：1/40")
            gate.await()
            progress("生成完成")
            completedResult(context)
        })
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = controller as T
        }
        val before = ViewModelProvider(owner(), factory)[BenchmarkViewModel::class.java]
        before.generate()
        shadowOf(Looper.getMainLooper()).idle()
        val after = ViewModelProvider(owner(), factory)[BenchmarkViewModel::class.java]
        assertSame(before, after)
        assertTrue(after.state.value.busy)
        assertEquals("正在生成：1/40", after.state.value.status)
        assertEquals(1, calls)
        gate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(after.state.value.busy)
        assertNotNull(after.state.value.result)
        assertEquals("生成完成", after.state.value.status)
    }

    @Test fun cancellingNewGenerationKeepsLastCompletedAudioAvailable() {
        val gate = CompletableDeferred<Unit>()
        val controller = BenchmarkViewModel(context, generateAudio = { _, _, _ ->
            gate.await()
            completedResult(context)
        })
        controller.generate()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.state.value.busy)
        controller.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(controller.state.value.busy)
        assertNotNull(controller.state.value.result)
        assertEquals("已取消", controller.state.value.status)
    }

    @Test fun partialAudioIsNotRestoredAsACompletedResult() {
        File(context.filesDir, "results/voice.wav").writeBytes(ByteArray(20))
        assertNull(BenchmarkViewModel(context).state.value.result)
    }
}

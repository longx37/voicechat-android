package local.voicechat.android

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import local.voicechat.android.speech.BenchmarkEngine
import local.voicechat.android.speech.ModelPacks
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
    private val services = ArrayList<FakeSpeechService>()
    private fun service(render: local.voicechat.android.speech.SpeechRenderer = { _, _, _ -> sampleSpeech() }) =
        FakeSpeechService(context, render).also(services::add)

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
        services.forEach { it.close() }
        context.deleteDatabase("voice-jobs.sqlite3")
        File(context.filesDir, "audio-library").deleteRecursively()
        File(context.filesDir, "speech-work").deleteRecursively()
        File(context.filesDir, "results").deleteRecursively()
        BenchmarkEngine.pack(context).deleteRecursively()
        ModelPacks.voice(context).deleteRecursively()
        context.getSharedPreferences("voice-input", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun owner() = object : ViewModelStoreOwner { override val viewModelStore = store }

    @Test fun freshControllerRecoversCompletedFilesWithoutRegenerating() {
        val controller = BenchmarkViewModel(context, service().tasks)
        assertEquals("voice.wav", controller.state.value.result?.name)
        assertTrue(controller.state.value.status.contains("已恢复"))
    }

    @Test fun pendingGenerationAndProgressSurviveOwnerRecreation() {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val service = service { _, _, progress ->
            calls++
            progress("正在生成：1/40")
            gate.await()
            progress("生成完成")
            sampleSpeech()
        }
        val controller = BenchmarkViewModel(context, service.tasks)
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
        assertEquals("语音生成完成", after.state.value.status)
    }

    @Test fun cancellingNewGenerationKeepsLastCompletedAudioAvailable() {
        val gate = CompletableDeferred<Unit>()
        val service = service { _, _, _ ->
            gate.await()
            sampleSpeech()
        }
        val controller = BenchmarkViewModel(context, service.tasks)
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
        assertNull(BenchmarkViewModel(context, service().tasks).state.value.result)
    }

    @Test fun editedTextIsSentToLocalSynthesisAndSavedAsDraft() {
        val voice = ModelPacks.voice(context).apply { mkdirs() }
        File(voice, "manifest.json").writeText("{}")
        File(voice, "verified.ok").writeText("fixture")
        val received = ArrayList<String>()
        val service = service { request, _, _ ->
            received.add(request.spoken)
            assertEquals(8, request.steps)
            sampleSpeech()
        }
        val controller = BenchmarkViewModel(context, service.tasks)
        controller.editText("お茶を飲みましょう。")
        controller.selectSteps(8)
        controller.generate()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("お茶を飲みましょう。"), received)
        assertEquals("お茶を飲みましょう。", BenchmarkViewModel(context, service.tasks).state.value.inputText)
        assertNotNull(controller.state.value.result)
    }
}

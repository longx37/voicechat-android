package local.voicechat.android.speech

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import local.voicechat.android.chat.ChatStore
import local.voicechat.android.sampleSpeech
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DurableSpeechTest {
    private lateinit var app: Application
    private lateinit var tasks: SpeechTasks
    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        tasks = SpeechTasks(app, { _, _, _ -> sampleSpeech() }, {}, kotlinx.coroutines.Dispatchers.Unconfined)
    }
    @After fun cleanup() {
        tasks.store.close()
        app.deleteDatabase("voice-jobs.sqlite3")
        listOf("checkpoint-test", "audio-library", "speech-work").forEach { File(app.filesDir, it).deleteRecursively() }
    }
    @Test fun newCheckpointOwnerRestoresExactStepAndCompletedSegments() {
        val root = File(app.filesDir, "checkpoint-test")
        val shape = longArrayOf(1, 2, 2)
        val first = GenerationCheckpoint(root).apply { open("one two", 40, "model-a", listOf("one", "two")) }
        first.saveStep("one", shape, 40, 6, 123, floatArrayOf(.1f, .2f, -.3f, .4f))
        val recovered = GenerationCheckpoint(root).apply { open("one two", 40, "model-a", listOf("one", "two")) }
        val step = recovered.loadStep("one", shape, 40)!!
        assertEquals(6, step.nextStep)
        assertEquals(123L, step.seed)
        assertArrayEquals(floatArrayOf(.1f, .2f, -.3f, .4f), step.latent, 0f)
        recovered.complete(sampleSpeech(), listOf("two"))
        val third = GenerationCheckpoint(root).apply { open("one two", 40, "model-a", emptyList()) }
        assertEquals(listOf("two"), third.pending())
        assertEquals(1, third.completed().size)
        assertNull(third.loadStep("one", shape, 40))
    }
    @Test fun corruptStepAndChangedModelCannotBeUsed() {
        val root = File(app.filesDir, "checkpoint-test")
        val cp = GenerationCheckpoint(root).apply { open("one", 8, "model-a", listOf("one")) }
        cp.saveStep("one", longArrayOf(1, 1, 2), 8, 4, 123, floatArrayOf(.1f, .2f))
        File(root, "step.bin").appendBytes(byteArrayOf(99))
        assertNull(cp.loadStep("one", longArrayOf(1, 1, 2), 8))
        assertThrows(IllegalArgumentException::class.java) { GenerationCheckpoint(root).open("one", 8, "model-b", listOf("one")) }
    }
    @Test fun dedupSurvivesDatabaseReopenAndCompletedChatReplaysExistingFile() = runBlocking {
        val request = VoiceRequest("chat:1", VoiceJobKind.CHAT, "hello", "hello", autoplay = false)
        val first = tasks.submit(request)
        val another = VoiceJobs(app)
        try { assertEquals(first.id, another.enqueue(request, true) { false }.id) } finally { another.close() }
        tasks.processQueue()
        assertEquals(VoiceJobStatus.READY, tasks.store.get(first.id)!!.status)
        assertEquals(first.id, tasks.submit(request).id)
        assertEquals(1, tasks.store.all().size)
        val manual = request.copy(key = "manual", kind = VoiceJobKind.TEXT)
        val a = tasks.submit(manual)
        tasks.processQueue()
        assertNotEquals(a.id, tasks.submit(manual).id)
    }
    @Test fun publishedAudioIsRecoveredWithoutRunningTheModelAgain() = runBlocking {
        val job = tasks.submit(VoiceRequest("recovery", VoiceJobKind.TEXT, "hello", "hello", autoplay = false))
        val directory = File(app.filesDir, "audio-library").apply { mkdirs() }
        VoiceResults.writeWave(File(directory, "${job.id}.wav"), sampleSpeech().samples, 48000)
        File(directory, "${job.id}.json").writeText(JSONObject().put("task_id", job.id).put("audio_seconds", 4.0/48000).toString())
        val recovered = SpeechTasks(app, { _, _, _ -> error("Published output must not be generated twice") }, {}, kotlinx.coroutines.Dispatchers.Unconfined)
        try {
            recovered.processQueue()
            assertEquals(VoiceJobStatus.READY, recovered.store.get(job.id)!!.status)
        } finally { recovered.store.close() }
    }
    @Test fun deletingAudioKeepsChatTextAndRejectsModelPaths() = runBlocking {
        val db = ChatStore(app)
        val message = db.add("default", "assistant", "hello", "translation")
        val job = tasks.submit(VoiceRequest("chat:$message", VoiceJobKind.CHAT, "hello", "hello", messageId = message, autoplay = false))
        tasks.processQueue()
        val library = VoiceAudioFiles(app, tasks)
        val file = library.list().single { it.jobId == job.id }
        library.delete(file)
        assertFalse(library.resolve(file.path).exists())
        assertEquals("hello", db.messages("default").first { it.id == message }.text)
        assertNull(db.messages("default").first { it.id == message }.audio)
        assertThrows(IllegalArgumentException::class.java) { library.resolve("voice/reference.wav") }
        assertThrows(IllegalArgumentException::class.java) { library.resolve("audio-library/../voice/reference.wav") }
        db.close()
    }
}

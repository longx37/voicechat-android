package local.voicechat.android.speech

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import local.voicechat.android.sampleSpeech
import local.voicechat.android.chat.ChatStore
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TaskSafetyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val opened = ArrayList<VoiceJobs>()
    private fun jobs() = VoiceJobs(app).also(opened::add)
    private fun request() = VoiceRequest("fixture", VoiceJobKind.TEXT, "hello", "hello", autoplay = false)
    @Test fun finishingADifferentCharactersTaskDoesNotAutoplayInTheCurrentConversation() = runBlocking {
        app.getSharedPreferences("resources", 0).edit().putString("character", "second").commit()
        val tasks = SpeechTasks(app, renderer = { _, _, _ -> sampleSpeech() }, launchService = {},
            dispatcher = Dispatchers.Unconfined, modelIdentity = { "fixture" }, isVisible = { true })
        try {
            val job = tasks.submit(VoiceRequest("other-role", VoiceJobKind.CHAT, "hello", "hello", character = "first", modelSignature = "fixture"), false)
            tasks.processQueue()
            assertEquals(VoiceJobStatus.READY, tasks.store.get(job.id)?.status)
            assertEquals(0L, tasks.player.startCount)
        } finally { tasks.store.close(); app.getSharedPreferences("resources", 0).edit().clear().commit() }
    }
    @After fun cleanup() {
        opened.forEach { it.close() }
        app.deleteDatabase("voice-jobs.sqlite3")
        File(app.filesDir, "audio-library").deleteRecursively()
        File(app.filesDir, "speech-work").deleteRecursively()
    }
    @Test fun stoppingWinsOverLateCompletionAndLateFailure() {
        val db = jobs(); val job = db.enqueue(request(), false) { false }
        db.start(job.id); db.cancelAll()
        assertFalse(db.status(job.id, VoiceJobStatus.READY, "done", "audio-library/f.wav"))
        assertFalse(db.status(job.id, VoiceJobStatus.FAILED, "late error"))
        assertEquals(VoiceJobStatus.CANCELLED, db.get(job.id)!!.status)
        assertNull(db.get(job.id)!!.output)
    }
    @Test fun completedTaskCannotBeCancelledOrRewrittenByLateFailure() {
        val db = jobs(); val job = db.enqueue(request(), false) { false }
        db.start(job.id)
        assertTrue(db.status(job.id, VoiceJobStatus.READY, "done", "audio-library/f.wav"))
        db.cancelAll()
        assertFalse(db.status(job.id, VoiceJobStatus.FAILED, "late error"))
        assertEquals(VoiceJobStatus.READY, db.get(job.id)!!.status)
    }
    @Test fun queuedTaskKeepsItsModelIdentityAndRejectsReplacementBeforeRendering() = runBlocking {
        var identity = "model-a"; var calls = 0
        val tasks = SpeechTasks(app, { _, _, _ -> calls++; sampleSpeech() }, {}, Dispatchers.Unconfined, { identity })
        opened.add(tasks.store)
        val job = tasks.submit(request())
        assertEquals("model-a", tasks.store.get(job.id)!!.request.modelSignature)
        identity = "model-b"
        tasks.processQueue()
        assertEquals(0, calls)
        assertEquals(VoiceJobStatus.FAILED, tasks.store.get(job.id)!!.status)
        identity = "model-a"
        tasks.retry(job.id); tasks.processQueue()
        assertEquals(1, calls)
        assertEquals(VoiceJobStatus.READY, tasks.store.get(job.id)!!.status)
    }
    @Test fun completedFileRepairsMissingChatReferenceAfterReopening() = runBlocking {
        val chat = ChatStore(app)
        val id = chat.add("default", "assistant", "hello")
        val tasks = SpeechTasks(app, { _, _, _ -> sampleSpeech() }, {}, Dispatchers.Unconfined)
        opened.add(tasks.store)
        val job = tasks.submit(request().copy(messageId = id))
        tasks.processQueue()
        chat.detachAudio(tasks.store.get(job.id)!!.output!!)
        tasks.reconcileCompletedMessages()
        assertEquals(tasks.store.get(job.id)!!.output, chat.messages("default").first { it.id == id }.audio)
        chat.close()
    }
    @Test fun versionOneMigrationPreservesExistingMessageAndTask() {
        val path = app.getDatabasePath("voice-jobs.sqlite3"); path.parentFile!!.mkdirs()
        val old = SQLiteDatabase.openOrCreateDatabase(path, null)
        old.execSQL("""CREATE TABLE jobs(id TEXT PRIMARY KEY,dedup_key TEXT NOT NULL,kind TEXT NOT NULL,
            text TEXT NOT NULL,spoken TEXT NOT NULL,steps INTEGER NOT NULL,character TEXT NOT NULL,
            message_id INTEGER,backend TEXT NOT NULL,autoplay INTEGER NOT NULL,status TEXT NOT NULL,
            progress TEXT NOT NULL,output TEXT,created INTEGER NOT NULL,updated INTEGER NOT NULL,
            attempts INTEGER NOT NULL DEFAULT 0,error TEXT NOT NULL DEFAULT '')""")
        old.execSQL("CREATE UNIQUE INDEX active_voice_key ON jobs(dedup_key) WHERE status IN ('QUEUED','RUNNING')")
        old.execSQL("INSERT INTO jobs VALUES('old','chat:7','CHAT','hello','hello',40,'default',7,'CPU',0,'READY','done','chat-audio/7.wav',123,124,1,'')")
        old.version = 1; old.close()
        val db = jobs(); val recovered = db.get("old")!!
        assertEquals("chat-audio/7.wav", recovered.output)
        assertEquals(7L, recovered.request.messageId)
        assertEquals("", recovered.request.modelSignature)
        assertEquals("natural", recovered.request.referencePreset)
        assertNull(recovered.request.seed)
        assertEquals(VoiceJobStatus.READY, recovered.status)
        assertEquals(3, db.readableDatabase.version)
        val job = db.enqueue(request().copy(modelSignature = "new", referencePreset = "gentle", seed = 42L), false) { false }
        assertEquals("gentle", db.get(job.id)?.request?.referencePreset)
        assertEquals(42L, db.get(job.id)?.request?.seed)
    }
    @Test fun cancelledPublishedFileIsHiddenAndClearedWithItsTaskCache() = runBlocking {
        val tasks = SpeechTasks(app, { _, _, _ -> sampleSpeech() }, {}, Dispatchers.Unconfined)
        opened.add(tasks.store)
        val job = tasks.submit(request()); tasks.cancelAll()
        val folder = File(app.filesDir, "audio-library").apply { mkdirs() }
        val file = File(folder, "${job.id}.wav")
        VoiceResults.writeWave(file, sampleSpeech().samples, 48000)
        val library = VoiceAudioFiles(app, tasks)
        assertTrue(library.list().isEmpty())
        library.removeIncomplete(tasks.store.get(job.id)!!)
        assertFalse(file.exists())
        assertNull(tasks.store.get(job.id))
    }
}

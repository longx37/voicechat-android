package local.voicechat.android

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import local.voicechat.android.speech.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.AfterClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File

/** Uses one temporary on-device model copy and isolated outputs; never copies owner audio. */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class StreamingSpeechDeviceTest {
    companion object {
        private lateinit var fixture: ScopedDeviceContext
        @JvmStatic @BeforeClass fun prepareWeights() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val target = instrumentation.targetContext
            assumeTrue(ModelPacks.voiceReady(target))
            assumeTrue(SpeechTasks.get(target).store.unfinished().isEmpty())
            fixture = ScopedDeviceContext(target)
            try {
                val original = ModelPacks.voice(target)
                val manifest = JSONObject(File(original, "manifest.json").readText())
                val names = manifest.getJSONObject("files").keys().asSequence().toList() + listOf("manifest.json", "verified.ok")
                require(names.none { it.endsWith(".wav", true) || it == "report.json" })
                val size = names.sumOf { File(original, it).length() }
                check(fixture.filesDir.usableSpace > size + 128L * 1024 * 1024) { "Insufficient space for isolated native tests" }
                val destination = File(fixture.filesDir, "voice").apply { mkdirs() }
                val root = destination.canonicalPath + File.separator
                for (name in names) {
                    val file = File(destination, name)
                    check(file.canonicalPath.startsWith(root)); file.parentFile!!.mkdirs()
                    File(original, name).inputStream().use { input -> file.outputStream().use { input.copyTo(it, 1024 * 1024) } }
                }
                instrumentation.sendStatus(2, Bundle().apply { putString("selftest_setup", "temporary model copy prepared on-device; ${size / (1024 * 1024)}MB") })
            } catch (error: Throwable) { fixture.close(); throw error }
        }
        @JvmStatic @AfterClass fun releaseWeights() = runBlocking {
            SpeechExecution.mutex.withLock { VoiceRuntime.clearLocked() }
            if (::fixture.isInitialized) fixture.close()
        }
    }
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var context: ScopedDeviceContext
    private lateinit var tasks: SpeechTasks
    private lateinit var signature: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var runner: Job? = null
    private val first = "こんにちは。今日はいい天気ですね。"
    private val second = "明日は本を読んで、ゆっくり過ごすつもりです。"
    @Before fun setup() {
        val target = instrumentation.targetContext
        assumeTrue(ModelPacks.voiceReady(target))
        assumeTrue(SpeechTasks.get(target).store.unfinished().isEmpty())
        target.startActivity(Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        context = fixture
        context.getSharedPreferences("resources", 0).edit().clear().commit()
        val linked = File(context.filesDir, "voice")
        signature = GenerationCheckpoint.hash(File(linked, "manifest.json").readText())
        tasks = SpeechTasks(context, launchService = {}, isVisible = { true })
    }
    @After fun cleanup() = runBlocking {
        runner?.cancelAndJoin(); scope.cancel()
        if (::tasks.isInitialized) {
            instrumentation.runOnMainSync { tasks.player.stop() }
            tasks.store.close()
        }
        SpeechExecution.mutex.withLock { VoiceRuntime.clearLocked() }
        if (::context.isInitialized) {
            context.deleteDatabase("voice-jobs.sqlite3")
            listOf("audio-library", "speech-work", "voice-packs").forEach { File(context.filesDir, it).deleteRecursively() }
            File(context.cacheDir, "speech-preview").deleteRecursively()
            File(context.cacheDir, "manual.wav").delete()
        }
    }
    private fun await(timeout: Long = 600_000, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < end) { "Device sample timed out" }
            Thread.sleep(50)
        }
    }
    private fun start(job: VoiceJob) {
        runner = scope.launch { tasks.processQueue() }
        await { tasks.store.get(job.id)?.status != VoiceJobStatus.QUEUED }
    }
    private fun request(text: String, resumedParts: Boolean = false): VoiceJob {
        val job = tasks.submit(VoiceRequest("selftest:stream:${java.util.UUID.randomUUID()}", VoiceJobKind.TEXT,
            "独立分段样例", text, 8, autoplay = true, modelSignature = signature), false)
        if (resumedParts) GenerationCheckpoint(File(context.filesDir, "speech-work/${job.id}")).open(
            VoiceTokenizer.normalize(text), 8, signature, listOf(first, second))
        return job
    }
    private fun finished(job: VoiceJob): Pair<VoiceJob, JSONObject> {
        await { tasks.store.get(job.id)?.status in setOf(VoiceJobStatus.READY, VoiceJobStatus.FAILED) }
        val result = tasks.store.get(job.id)!!
        assertEquals(result.error, VoiceJobStatus.READY, result.status)
        val file = tasks.file(result)!!
        return result to JSONObject(File(file.parentFile, file.nameWithoutExtension + ".json").readText())
    }
    private fun emit(name: String, report: JSONObject) = instrumentation.sendStatus(2, Bundle().apply {
        putString("selftest_$name", "parts=${report.getInt("segment_count")}, streamed=${report.getInt("streamed_parts")}, first_ms=${report.optLong("first_playback_ms")}, total_ms=${report.getLong("total_ms")}")
    })

    @Test fun longTextStartsPlayingBeforeCompletionAndDoesNotReplayTheCombinedFile() {
        val smoke = InstrumentationRegistry.getArguments().getString("smoke") == "true"
        val text = if (smoke) first + second else (first + second).repeat(3)
        if (!smoke) assertTrue(SpeechChunks.split(VoiceTokenizer.normalize(text)).size >= 2)
        val job = request(text, resumedParts = smoke)
        // Select a different fixture pack after enqueueing: this task must keep its original weights.
        val otherManifest = JSONObject().put("kind", "free_text_tts").put("schema", 2).toString()
        val otherId = GenerationCheckpoint.hash(otherManifest)
        File(context.filesDir, "voice-packs/$otherId").apply {
            mkdirs(); File(this, "manifest.json").writeText(otherManifest); File(this, "verified.ok").writeText("fixture")
        }
        ModelPacks.select(context, "alternate", otherId)
        val before = tasks.player.startCount
        start(job)
        await { tasks.player.startCount > before || tasks.store.get(job.id)?.status == VoiceJobStatus.FAILED }
        assertEquals(VoiceJobStatus.RUNNING, tasks.store.get(job.id)?.status)
        val (_, report) = finished(job)
        val parts = report.getInt("segment_count")
        assertTrue(parts >= 2); assertEquals(parts, report.getInt("streamed_parts"))
        await(120_000) { tasks.player.startCount >= before + parts }
        Thread.sleep(500)
        assertEquals(before + parts, tasks.player.startCount)
        assertTrue(report.getLong("first_playback_ms") < report.getLong("total_ms"))
        assertEquals(signature, report.getString("model_signature"))
        assertEquals(1, tasks.store.all().size)
        emit("long_stream", report)
    }
    @Test fun manualReplayPreventsLateSegmentsAndFinalAutoplayFromInterruptingIt() {
        val job = request(first + second, resumedParts = true)
        start(job)
        await { tasks.player.startCount == 1L || tasks.store.get(job.id)?.status == VoiceJobStatus.FAILED }
        assertEquals(VoiceJobStatus.RUNNING, tasks.store.get(job.id)?.status)
        val manual = File(context.cacheDir, "manual.wav")
        File(context.cacheDir, "speech-preview/${job.id}-0.wav").copyTo(manual)
        instrumentation.runOnMainSync { tasks.player.play(manual) }
        val (_, report) = finished(job)
        assertEquals(2, report.getInt("segment_count")); assertEquals(1, report.getInt("streamed_parts"))
        assertEquals(2L, tasks.player.startCount)
        assertTrue(manual.isFile)
        emit("manual_override", report)
    }
    @Test fun manualPlaybackBeforeTheFirstSegmentAlsoSuppressesTheLateReply() {
        val job = request(first + second, resumedParts = true)
        val manual = File(context.cacheDir, "manual.wav")
        VoiceResults.writeWave(manual, FloatArray(4800), 48000)
        start(job)
        instrumentation.runOnMainSync { tasks.player.play(manual) }
        val (_, report) = finished(job)
        assertEquals(0, report.getInt("streamed_parts"))
        assertEquals(1L, tasks.player.startCount)
        assertTrue(manual.isFile)
        emit("early_manual_override", report)
    }
    @Test fun stoppingAndResumingKeepsTheTaskAndOnlyPlaysTheRemainingSegment() = runBlocking {
        val job = request(first + second, resumedParts = true)
        start(job)
        await { tasks.player.startCount == 1L || tasks.store.get(job.id)?.status == VoiceJobStatus.FAILED }
        instrumentation.runOnMainSync { tasks.cancelAll() }
        runner!!.join()
        assertEquals(VoiceJobStatus.CANCELLED, tasks.store.get(job.id)?.status)
        assertTrue(File(context.cacheDir, "speech-preview").listFiles().orEmpty().isEmpty())
        tasks.retry(job.id); start(job)
        val (result, report) = finished(job)
        assertEquals(2, result.attempts)
        assertEquals(1, report.getInt("restored_segments"))
        assertEquals(1, report.getInt("streamed_parts"))
        assertEquals(2L, tasks.player.startCount)
        emit("stop_resume", report)
    }
}

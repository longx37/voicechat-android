package local.voicechat.android

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import local.voicechat.android.speech.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses a separate sample task; never deletes or exports the owner's existing recordings. */
@RunWith(AndroidJUnit4::class)
class BackgroundSpeechTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as VoiceChatApplication
    private fun openApp() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await(15_000) { app.isVisible }
    }
    private fun await(timeout: Long, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < until) { "Timed out waiting for speech task" }
            Thread.sleep(150)
        }
    }
    private fun emit(name: String, value: String) = instrumentation.sendStatus(2, Bundle().apply { putString(name, value) })

    @Test fun sameTaskFinishesInBackgroundWithoutDuplicateAndFilesCanBeDeleted() {
        assumeTrue(ModelPacks.voiceReady(app))
        assumeTrue(app.speechTasks.store.unfinished().isEmpty())
        openApp()
        val tasks = app.speechTasks
        val request = VoiceRequest("selftest:background:${System.currentTimeMillis()}", VoiceJobKind.TEXT,
            "背景生成测试", "こんにちは。", 8, autoplay = false)
        val job = tasks.submit(request, false)
        await(60_000) { tasks.store.get(job.id)?.progress?.contains("/8") == true }
        // A real memory-trim callback must promptly return to the main loop.
        val mainStart = SystemClock.elapsedRealtime()
        instrumentation.runOnMainSync { app.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) }
        assertTrue("Memory trim blocked UI", SystemClock.elapsedRealtime() - mainStart < 2000)
        assertEquals(job.id, tasks.submit(request, false).id)
        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        await(15_000) { !app.isVisible }
        await(180_000) { tasks.store.get(job.id)?.status in setOf(VoiceJobStatus.READY, VoiceJobStatus.FAILED) }
        val result = tasks.store.get(job.id)!!
        assertEquals(result.error, VoiceJobStatus.READY, result.status)
        assertEquals(1, result.attempts)
        assertEquals(1, tasks.store.all().count { it.request.key == request.key })
        assertNotNull(VoiceResults.inspect(tasks.file(result)!!))
        val library = VoiceAudioFiles(app, tasks)
        val file = library.list().single { it.jobId == job.id }
        assertTrue(file.seconds!! > 0)
        library.delete(file)
        assertFalse(library.resolve(file.path).exists())
        emit("background_speech", "completed once in background; trim responsive; generated sample deleted")
        openApp()
    }

    /** Run this method, force-stop the process externally, reopen, then run verifyCheckpointRecovery. */
    @Test fun prepareCheckpointRecovery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("checkpoint_phase") == "prepare")
        assumeTrue(ModelPacks.voiceReady(app))
        assumeTrue(app.speechTasks.store.unfinished().isEmpty())
        openApp()
        val tasks = app.speechTasks
        val job = tasks.submit(VoiceRequest("selftest:checkpoint:${System.currentTimeMillis()}", VoiceJobKind.TEXT,
            "断点恢复测试", "こんにちは。", 40, autoplay = false), false)
        val root = File(app.filesDir, "speech-work/${job.id}")
        await(90_000) {
            runCatching {
                val plan = JSONObject(File(root, "plan.json").readText())
                val piece = plan.getJSONArray("pending").getString(0)
                // Parse the checkpoint header without reading latent audio into the test report.
                java.io.DataInputStream(File(root, "step.bin").inputStream()).use { input ->
                    input.readInt(); val size = input.readInt()
                    val header = ByteArray(size); input.readFully(header)
                    val step = JSONObject(String(header)).getInt("next_step")
                    piece.isNotBlank() && step >= 2 && step < 40
                }
            }.getOrDefault(false)
        }
        app.getSharedPreferences("speech-selftest", 0).edit().putString("recovery-id", job.id).commit()
        emit("checkpoint_task", job.id)
    }
    @Test fun verifyCheckpointRecovery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("checkpoint_phase") == "verify")
        val id = app.getSharedPreferences("speech-selftest", 0).getString("recovery-id", null)
        assumeTrue(id != null)
        openApp()
        val tasks = app.speechTasks
        tasks.resumePending()
        await(240_000) { tasks.store.get(id!!)?.status in setOf(VoiceJobStatus.READY, VoiceJobStatus.FAILED) }
        val job = tasks.store.get(id!!)!!
        assertEquals(job.error, VoiceJobStatus.READY, job.status)
        val output = tasks.file(job)!!
        val report = JSONObject(File(output.parentFile, output.nameWithoutExtension + ".json").readText())
        assertTrue("Restarted from first step", report.getInt("resumed_from_step") >= 2)
        assertEquals(1, tasks.store.all().count { it.request.key == job.request.key })
        emit("checkpoint_recovery", "same task; resumed at step ${report.getInt("resumed_from_step")}; attempts=${job.attempts}")
        val library = VoiceAudioFiles(app, tasks)
        library.delete(library.list().single { it.jobId == job.id })
        app.getSharedPreferences("speech-selftest", 0).edit().clear().commit()
    }
    @Test fun stoppedTaskResumesSavedStepsAndCleansOnlyTestOutputs() {
        assumeTrue(ModelPacks.voiceReady(app))
        assumeTrue(app.speechTasks.store.unfinished().isEmpty())
        openApp()
        val tasks = app.speechTasks
        val job = tasks.submit(VoiceRequest("selftest:stop:${System.currentTimeMillis()}", VoiceJobKind.TEXT,
            "停止继续测试", "こんにちは。", 8, autoplay = false), false)
        val checkpoint = File(app.filesDir, "speech-work/${job.id}/step.bin")
        await(90_000) {
            runCatching {
                java.io.DataInputStream(checkpoint.inputStream()).use { input ->
                    input.readInt(); val header = ByteArray(input.readInt()); input.readFully(header)
                    JSONObject(String(header)).getInt("next_step") in 2..6
                }
            }.getOrDefault(false)
        }
        instrumentation.runOnMainSync { tasks.cancelAll() }
        assertEquals(VoiceJobStatus.CANCELLED, tasks.store.get(job.id)!!.status)
        tasks.retry(job.id)
        await(180_000) { tasks.store.get(job.id)?.status in setOf(VoiceJobStatus.READY, VoiceJobStatus.FAILED) }
        val result = tasks.store.get(job.id)!!
        assertEquals(result.error, VoiceJobStatus.READY, result.status)
        assertEquals(2, result.attempts)
        val output = tasks.file(result)!!
        val report = JSONObject(File(output.parentFile, output.nameWithoutExtension + ".json").readText())
        assertTrue(report.getInt("resumed_from_step") >= 2)
        assertEquals(1, tasks.store.all().count { it.request.key == job.request.key })
        instrumentation.runOnMainSync { tasks.play(result) }
        val library = VoiceAudioFiles(app, tasks)
        // Remove only helper-created recordings; original chat/test recordings remain untouched.
        tasks.store.all().filter { it.request.key.startsWith("selftest:") && it.status == VoiceJobStatus.READY }.forEach { sample ->
            library.list().firstOrNull { it.jobId == sample.id }?.let(library::delete)
        }
        emit("stop_resume", "same task; resumed step ${report.getInt("resumed_from_step")}; one output; sample played and deleted")
    }
}

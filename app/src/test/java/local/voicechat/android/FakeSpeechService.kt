package local.voicechat.android

import android.app.Application
import kotlinx.coroutines.*
import local.voicechat.android.speech.*
import org.json.JSONObject

/** A service lifetime independent of every screen owner, without loading native models. */
class FakeSpeechService(app: Application, render: SpeechRenderer = { _, _, _ -> sampleSpeech() }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val tasks: SpeechTasks = SpeechTasks(app, render, { scope.launch { tasks.processQueue() }; Unit }, Dispatchers.Main.immediate)
    fun close() { scope.cancel(); tasks.store.close() }
}

fun sampleSpeech() = VoiceEngine.Speech(floatArrayOf(.1f, 0f, -.1f, 0f), 48000, JSONObject())

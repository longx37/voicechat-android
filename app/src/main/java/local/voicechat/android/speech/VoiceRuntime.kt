package local.voicechat.android.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File

/** Accessed under SpeechExecution.mutex; retain sessions between utterances. */
internal object VoiceRuntime {
    private var signature = ""
    private val sessions = HashMap<String, OrtSession>()
    private val cleanup = ModelCleanup(SpeechExecution.mutex, ::clearLocked)
    class Lease(private val session: OrtSession) : AutoCloseable {
        fun run(inputs: Map<String, OnnxTensor>): OrtSession.Result = session.run(inputs)
        override fun close() = Unit
    }
    fun borrow(directory: File, name: String, options: OrtSession.SessionOptions): Lease {
        val current = directory.absolutePath + File(directory, "manifest.json").readText()
        if (signature != current) { clearLocked(); signature = current }
        return Lease(sessions.getOrPut(name) { OrtEnvironment.getEnvironment().createSession(File(directory, name).absolutePath, options) })
    }
    fun clearLocked() { sessions.values.forEach { it.close() }; sessions.clear(); signature = "" }
    fun releaseWhenIdle() {
        cleanup.request()
    }
}

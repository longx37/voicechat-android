package local.voicechat.android.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File

/** Accessed under SpeechExecution.mutex; reuse this voice's three stages and tokenizer. */
internal object VoiceRuntime {
    private var signature = ""
    private val sessions = StageSessionCache<OrtSession>()
    private var tokenizer: VoiceTokenizer? = null
    private val cleanup = ModelCleanup(SpeechExecution.mutex, ::clearLocked)
    class Lease(private val session: OrtSession) : AutoCloseable {
        fun run(inputs: Map<String, OnnxTensor>): OrtSession.Result = session.run(inputs)
        override fun close() = Unit
    }
    fun borrow(directory: File, name: String, options: OrtSession.SessionOptions): Lease {
        select(directory)
        return Lease(sessions.get(name) { OrtEnvironment.getEnvironment().createSession(File(directory, name).absolutePath, options) })
    }
    fun tokenizer(directory: File): VoiceTokenizer {
        select(directory)
        return tokenizer ?: VoiceTokenizer.load(directory).also { tokenizer = it }
    }
    private fun select(directory: File) {
        val current = directory.absolutePath + File(directory, "manifest.json").readText()
        if (signature != current) { clearLocked(); signature = current }
    }
    fun clearLocked() {
        try { sessions.clear() } finally { tokenizer = null; signature = "" }
    }
    fun releaseWhenIdle() {
        cleanup.request()
    }
}

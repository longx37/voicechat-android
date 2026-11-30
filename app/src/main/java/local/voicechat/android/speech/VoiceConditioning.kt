package local.voicechat.android.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Small independent tensors allow the frontend result/arena to close before diffusion. */
internal class VoiceConditioning private constructor(val duration: Double, val inputs: Map<String, OnnxTensor>) : AutoCloseable {
    override fun close() = inputs.values.forEach { it.close() }
    companion object {
        fun copy(env: OrtEnvironment, result: OrtSession.Result, count: Int): VoiceConditioning {
            val inputs = LinkedHashMap<String, OnnxTensor>()
            try {
                val duration = (result[0] as OnnxTensor).floatBuffer.get(0).toDouble()
                for (index in 0 until count) {
                    val source = result[index + 1] as OnnxTensor
                    val values = source.floatBuffer
                    val buffer = ByteBuffer.allocateDirect(values.remaining() * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    buffer.put(values); buffer.rewind()
                    inputs["text_kv_$index"] = OnnxTensor.createTensor(env, buffer, source.info.shape)
                }
                return VoiceConditioning(duration, inputs)
            } catch (error: Throwable) { inputs.values.forEach { it.close() }; throw error }
        }
    }
}

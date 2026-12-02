package local.voicechat.android.speech

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** A task owns this directory. Completed parts and each Euler step survive process death. */
class GenerationCheckpoint(private val directory: File) {
    data class Step(val nextStep: Int, val seed: Long, val latent: FloatArray)
    private lateinit var plan: JSONObject
    private val planFile get() = AtomicFile(File(directory, "plan.json"))
    private val stepFile get() = AtomicFile(File(directory, "step.bin"))

    fun open(text: String, steps: Int, modelSignature: String, initialParts: List<String>) {
        directory.mkdirs()
        if (planFile.baseFile.exists() || File(directory, "plan.json.bak").exists()) {
            plan = JSONObject(planFile.openRead().bufferedReader().use { it.readText() })
            require(plan.getString("text_hash") == hash(text) && plan.getInt("steps") == steps &&
                plan.getString("model") == modelSignature) { "模型或生成参数已变化，请重新生成这条语音" }
        } else {
            plan = JSONObject().put("schema", 1).put("text_hash", hash(text)).put("steps", steps)
                .put("model", modelSignature).put("pending", JSONArray(initialParts)).put("completed", JSONArray())
            savePlan()
        }
    }
    fun pending(): List<String> = plan.getJSONArray("pending").let { a -> (0 until a.length()).map(a::getString) }
    fun completed(): List<VoiceEngine.Speech> = readCompleted(plan)

    // The playback reader must not call AtomicFile.openRead while the worker is writing.
    fun completedSnapshot(): List<VoiceEngine.Speech> =
        readCompleted(JSONObject(planFile.baseFile.readText()))

    private fun readCompleted(snapshot: JSONObject): List<VoiceEngine.Speech> = snapshot.getJSONArray("completed").let { entries ->
        (0 until entries.length()).map { index ->
            val row = entries.getJSONObject(index)
            val bytes = File(directory, "part-$index.f32").readBytes()
            require(bytes.size == row.getInt("samples") * 4) { "已保存的语音分段不完整" }
            val audio = FloatArray(row.getInt("samples"))
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(audio)
            VoiceEngine.Speech(audio, row.getInt("rate"), row.getJSONObject("report"))
        }
    }
    fun pending(parts: List<String>) { plan.put("pending", JSONArray(parts)); savePlan() }
    fun complete(part: VoiceEngine.Speech, remaining: List<String>) {
        val completed = plan.getJSONArray("completed")
        val file = AtomicFile(File(directory, "part-${completed.length()}.f32"))
        val bytes = ByteBuffer.allocate(part.samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(part.samples)
        write(file, bytes.array())
        completed.put(JSONObject().put("samples", part.samples.size).put("rate", part.sampleRate).put("report", part.report))
        plan.put("pending", JSONArray(remaining))
        savePlan()
        stepFile.delete()
    }
    fun loadStep(text: String, shape: LongArray, steps: Int): Step? = runCatching {
        DataInputStream(stepFile.openRead().buffered()).use { input ->
            require(input.readInt() == 0x56534331)
            val headerSize = input.readInt()
            require(headerSize in 1..16_384)
            val header = ByteArray(headerSize).also(input::readFully)
            val json = JSONObject(header.toString(Charsets.UTF_8))
            require(json.getString("text_hash") == hash(text) && json.getInt("steps") == steps)
            val savedShape = json.getJSONArray("shape")
            require(savedShape.length() == shape.size && shape.indices.all { savedShape.getLong(it) == shape[it] })
            val next = json.getInt("next_step")
            require(next in 0..steps)
            val count = shape.fold(1L, Long::times)
            require(count in 1..1_000_000)
            val bytes = ByteArray(count.toInt() * 4).also(input::readFully)
            require(hash(bytes) == json.getString("latent_hash") && input.read() == -1)
            val latent = FloatArray(count.toInt())
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(latent)
            require(latent.all { it.isFinite() })
            Step(next, json.getLong("seed"), latent)
        }
    }.getOrNull()

    fun saveStep(text: String, shape: LongArray, steps: Int, nextStep: Int, seed: Long, latent: FloatArray) {
        val data = ByteBuffer.allocate(latent.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        data.asFloatBuffer().put(latent)
        val header = JSONObject().put("text_hash", hash(text)).put("shape", JSONArray(shape.toList()))
            .put("steps", steps).put("next_step", nextStep).put("seed", seed).put("latent_hash", hash(data.array()))
            .toString().toByteArray(Charsets.UTF_8)
        val stream = stepFile.startWrite()
        try {
            val output = DataOutputStream(stream)
            output.writeInt(0x56534331); output.writeInt(header.size); output.write(header); output.write(data.array())
            output.flush(); stepFile.finishWrite(stream)
        } catch (error: Throwable) { stepFile.failWrite(stream); throw error }
    }
    private fun savePlan() = write(planFile, plan.toString().toByteArray(Charsets.UTF_8))
    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Throwable) { file.failWrite(stream); throw error }
    }
    companion object {
        fun hash(text: String) = hash(text.toByteArray(Charsets.UTF_8))
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

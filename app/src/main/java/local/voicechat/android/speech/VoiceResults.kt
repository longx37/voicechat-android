package local.voicechat.android.speech

import android.content.Context
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToLong

/** Publish a complete audio/report pair, keeping the last result until then. */
object VoiceResults {
    data class AudioInfo(val rate: Int, val samples: Long) { val seconds: Double get() = samples.toDouble()/rate }
    fun inspect(file: File): AudioInfo? = runCatching {
        val header = ByteArray(44)
        file.inputStream().use { require(it.read(header) == header.size) }
        val bytes = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" && String(header, 8, 8, Charsets.US_ASCII) == "WAVEfmt ")
        require(String(header, 36, 4, Charsets.US_ASCII) == "data")
        require(bytes.getShort(20).toInt() == 1 && bytes.getShort(22).toInt() == 1 && bytes.getShort(34).toInt() == 16)
        val rate = bytes.getInt(24); val length = bytes.getInt(40).toLong()
        require(rate > 0 && length > 0 && length % 2 == 0L && file.length() == 44 + length)
        AudioInfo(rate, length / 2)
    }.getOrNull()
    private fun directory(context: Context): File {
        val current = File(context.filesDir, "results")
        val previous = File(context.filesDir, "results-previous")
        if (!current.exists() && previous.exists()) previous.renameTo(current)
        return current
    }

    fun last(context: Context): File? = runCatching {
        val directory = directory(context)
        val wave = File(directory, "voice.wav").takeIf { it.isFile }
            ?: directory.listFiles()?.filter { it.extension.equals("wav", ignoreCase = true) }
                ?.maxByOrNull { it.lastModified() }
            ?: error("没有已保存的语音")
        val report = JSONObject(File(directory, "report.json").readText())
        val header = ByteArray(44)
        wave.inputStream().use { require(it.read(header) == header.size) }
        val bytes = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF")
        require(String(header, 8, 8, Charsets.US_ASCII) == "WAVEfmt ")
        require(String(header, 36, 4, Charsets.US_ASCII) == "data")
        require(bytes.getShort(20).toInt() == 1 && bytes.getShort(22).toInt() == 1 && bytes.getShort(34).toInt() == 16)
        val rate = bytes.getInt(24)
        require(rate == report.optInt("sample_rate", 48000))
        val samples = (report.getDouble("audio_seconds") * rate).roundToLong()
        require(samples > 0 && wave.length() == 44 + samples * 2 && bytes.getInt(40).toLong() == samples * 2)
        wave
    }.getOrNull()

    fun save(context: Context, audio: FloatArray, rate: Int, report: JSONObject): File {
        require(audio.isNotEmpty() && audio.all { it.isFinite() })
        val staging = File(context.filesDir, "result-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            writeWave(File(staging, "voice.wav"), audio, rate)
            File(staging, "report.json").writeText(report.toString(2))
            val current = directory(context)
            val backup = File(context.filesDir, "results-previous")
            backup.deleteRecursively()
            if (current.exists()) check(current.renameTo(backup)) { "无法暂存上次语音" }
            if (!staging.renameTo(current)) {
                backup.renameTo(current)
                error("无法保存语音")
            }
            backup.deleteRecursively()
            return File(current, "voice.wav")
        } finally { staging.deleteRecursively() }
    }

    fun archive(context: Context, wave: File = requireNotNull(last(context)) { "没有完整的语音结果可导出" }): File {
        require(inspect(wave) != null) { "语音文件不完整" }
        val report = if (wave.parentFile == File(context.filesDir, "audio-library")) File(wave.parentFile, "${wave.nameWithoutExtension}.json")
            else File(wave.parentFile, "report.json")
        val root = File(context.cacheDir, "shared-voice").apply { mkdirs() }
        val output = File(root, "voice-test-result.zip")
        ZipOutputStream(output.outputStream()).use { zip ->
            for ((name, file) in listOf("report.json" to report, "voice.wav" to wave)) {
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return output
    }

    internal fun writeWave(file: File, audio: FloatArray, rate: Int) {
        DataOutputStream(file.outputStream().buffered()).use { out ->
            fun intLE(value: Int) { out.writeInt(Integer.reverseBytes(value)) }
            fun shortLE(value: Int) { out.writeShort(java.lang.Short.reverseBytes(value.toShort()).toInt()) }
            out.writeBytes("RIFF"); intLE(36 + audio.size * 2); out.writeBytes("WAVEfmt ")
            intLE(16); shortLE(1); shortLE(1); intLE(rate); intLE(rate * 2); shortLE(2); shortLE(16)
            out.writeBytes("data"); intLE(audio.size * 2)
            for (value in audio) shortLE((value.coerceIn(-1f, 1f) * 32767).toInt())
        }
    }
}

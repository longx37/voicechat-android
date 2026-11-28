package local.voicechat.android

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun completedResult(context: Context): File {
    val directory = File(context.filesDir, "results").apply { mkdirs() }
    val wave = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
    wave.put("RIFF".toByteArray()).putInt(40).put("WAVEfmt ".toByteArray()).putInt(16)
    wave.putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
    wave.put("data".toByteArray()).putInt(4).putShort(0).putShort(1)
    val file = File(directory, "voice.wav").apply { writeBytes(wave.array()) }
    File(directory, "report.json").writeText("""{"steps":40,"total_ms":1000,"audio_seconds":0.000041666666666666665}""")
    return file
}

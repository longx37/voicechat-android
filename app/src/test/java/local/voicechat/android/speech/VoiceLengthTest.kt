package local.voicechat.android.speech

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceLengthTest {
    @Test fun roundsAndClampsToTheModelRange() {
        assertEquals(13, VoiceEngine.durationFrames(10.0, 13, 750))
        assertEquals(70, VoiceEngine.durationFrames(70.5, 13, 750))
        assertEquals(71, VoiceEngine.durationFrames(70.75, 13, 750))
        assertEquals(750, VoiceEngine.durationFrames(915.0, 13, 750))
    }
}

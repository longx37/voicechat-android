package local.voicechat.android.speech

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class EulerSamplerTest {
    @Test fun irodoriUsesDescendingNoiseSchedule() {
        assertEquals(0.999f, EulerSampler.time(0, 40), 1e-7f)
        assertEquals(0.4995f, EulerSampler.time(20, 40), 1e-7f)
        assertEquals(0f, EulerSampler.time(40, 40), 1e-7f)
        val x = floatArrayOf(1f)
        EulerSampler.advance(x, floatArrayOf(2f), 1, floatArrayOf(3f, 5f), -0.25f)
        assertArrayEquals(floatArrayOf(0.5f), x, 1e-7f)
    }
    @Test fun conditionalStepUsesOnlyOneBranch() {
        val x = floatArrayOf(1f, 2f)
        EulerSampler.advance(x, floatArrayOf(4f, -2f), 1, floatArrayOf(3f, 5f), 0.25f)
        assertArrayEquals(floatArrayOf(2f, 1.5f), x, 1e-6f)
    }

    @Test fun independentGuidanceUsesConditionalBaseForBothDifferences() {
        val x = floatArrayOf(0f, 1f)
        // conditional [2,4], no text [1,2], no speaker [0,3]
        EulerSampler.advance(x, floatArrayOf(2f, 4f, 1f, 2f, 0f, 3f), 3, floatArrayOf(3f, 5f), 0.1f)
        assertArrayEquals(floatArrayOf(1.5f, 2.5f), x, 1e-6f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMismatchedTensorShape() {
        EulerSampler.advance(floatArrayOf(0f), floatArrayOf(1f), 3, floatArrayOf(3f, 5f), 0.1f)
    }
}

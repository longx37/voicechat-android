package local.voicechat.android.speech

import org.junit.Assert.*
import org.junit.Test

class StageSessionCacheTest {
    @Test fun switchingStagesClosesWeightsBeforeAllocatingTheNextGraph() {
        val cache = StageSessionCache<AutoCloseable>(1)
        var live = 0; var loads = 0
        fun load(): AutoCloseable {
            assertEquals("Old weights overlap the next model load", 0, live)
            live++; loads++
            return AutoCloseable { live-- }
        }
        val first = cache.get("frontend", ::load)
        assertSame(first, cache.get("frontend", ::load))
        cache.get("denoiser", ::load); cache.get("decoder", ::load)
        assertEquals(3, loads); assertEquals(1, live)
        cache.clear(); cache.clear(); assertEquals(0, live)
    }
    @Test fun failedLoadDoesNotLeaveAClosedSessionAvailableForReuse() {
        val cache = StageSessionCache<AutoCloseable>(1)
        var closed = false
        cache.get("frontend") { AutoCloseable { closed = true } }
        try { cache.get("denoiser") { error("Failed native load") }; fail() }
        catch (_: IllegalStateException) { }
        assertTrue(closed)
        var reloaded = false
        cache.get("frontend") { reloaded = true; AutoCloseable {} }
        assertTrue(reloaded); cache.clear()
    }
    @Test fun theThreePipelineStagesRemainWarmUntilThePackIsCleared() {
        val cache = StageSessionCache<AutoCloseable>()
        var loads = 0; var closes = 0
        repeat(2) {
            for (stage in listOf("frontend", "denoiser", "decoder")) cache.get(stage) { loads++; AutoCloseable { closes++ } }
        }
        assertEquals(3, loads); assertEquals(0, closes)
        cache.clear(); assertEquals(3, closes)
    }
}

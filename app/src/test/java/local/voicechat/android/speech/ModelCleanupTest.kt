package local.voicechat.android.speech

import android.os.Looper
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ModelCleanupTest {
    @Test fun memoryTrimNeverDisposesNativeModelsOnTheMainThread() {
        val disposed = CountDownLatch(1)
        val onMain = AtomicBoolean(false)
        val cleanup = ModelCleanup(Mutex()) {
            onMain.set(Thread.currentThread() == Looper.getMainLooper().thread)
            disposed.countDown()
        }
        cleanup.request()
        assertTrue(disposed.await(2, TimeUnit.SECONDS))
        assertFalse("Native session disposal blocked the main/UI thread", onMain.get())
    }
}

package local.voicechat.android.speech

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal class ModelCleanup(private val mutex: Mutex, private val dispose: () -> Unit) {
    private val requested = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun request() {
        if (!requested.compareAndSet(false, true)) return
        scope.launch {
            mutex.withLock {
                try { dispose() } finally { requested.set(false) }
            }
        }
    }
}

package local.voicechat.android

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

/** Reads only this application's historical main-thread ANR stack. */
@RunWith(AndroidJUnit4::class)
class ProcessExitDiagnosticsTest {
    @Test fun readLastMainThreadAnr() {
        if (Build.VERSION.SDK_INT < 30) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = context.getSystemService(ActivityManager::class.java)
        val entry = manager.getHistoricalProcessExitReasons(context.packageName, 0, 20)
            .firstOrNull { it.reason == ApplicationExitInfo.REASON_ANR }
        val trace = entry?.traceInputStream?.bufferedReader()?.use { reader ->
            val lines = reader.lineSequence()
            val stack = ArrayList<String>()
            var inMain = false
            for (line in lines) {
                if (line.startsWith("\"main\"")) inMain = true
                if (inMain) {
                    if (line.isBlank() && stack.isNotEmpty()) break
                    stack.add(line)
                    if (stack.size >= 60) break
                }
            }
            stack.joinToString("\n")
        }.orEmpty()
        instrumentation.sendStatus(2, Bundle().apply { putString("main_thread_stack", trace.ifEmpty { "No readable ANR trace" }) })
    }
}

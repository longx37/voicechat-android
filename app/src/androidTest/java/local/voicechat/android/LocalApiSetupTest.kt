package local.voicechat.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import local.voicechat.android.chat.*
import org.json.JSONArray
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.io.File

/** Explicit local provisioning. No secrets are included in the test APK or printed. */
@RunWith(AndroidJUnit4::class)
class LocalApiSetupTest {
    @Test fun importUserProvidedConfigurations() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "incoming-services.json")
        assumeTrue("Provide the local configurations first", file.isFile)
        try {
            val settings = ApiSettings(context)
            val previous = settings.load()
            val rows = JSONArray(file.readText())
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val provider = ApiProvider.valueOf(row.getString("provider"))
                val config = ApiConfig(provider, row.getString("url"), row.getString("key"), row.getString("model"))
                settings.save(config)
                check(settings.load(provider).key == config.key)
            }
            if (previous.key.isNotBlank()) settings.save(previous)
        } finally { check(file.delete()) }
    }
}

package local.voicechat.android.speech

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35])
class SpeechServiceTest {
    @Test fun foregroundServiceKeepsTheRequiredPlatformType() {
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        try {
            controller.startCommand(0, 1)
            assertEquals(if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, controller.get().foregroundServiceType)
        } finally { controller.destroy() }
    }
}

package local.voicechat.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatGptLoginEntryDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun subscriptionUsesBrowserLoginInsteadOfAnApiKey() {
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("ChatGPT 订阅").performScrollTo().performClick()
        compose.onNodeWithText("API Key").assertDoesNotExist()
        compose.onNodeWithText("登录ChatGPT").performScrollTo().assertIsEnabled()
    }
}

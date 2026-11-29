package local.voicechat.android

import android.app.Application
import android.app.Activity
import android.os.Bundle
import local.voicechat.android.speech.SpeechTasks
import local.voicechat.android.speech.VoiceRuntime
import local.voicechat.android.chat.ConversationEngine

class VoiceChatApplication : Application() {
    val speechTasks by lazy { SpeechTasks(this) }
    val conversations by lazy { ConversationEngine(this) }
    @Volatile var isVisible = false
        private set
    private var visibleActivities = 0
    override fun onCreate() {
        super.onCreate()
        java.io.File(cacheDir, "speech-preview").deleteRecursively()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { visibleActivities++; isVisible = true }
            override fun onActivityStopped(activity: Activity) { visibleActivities = maxOf(0, visibleActivities - 1); isVisible = visibleActivities > 0 }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) VoiceRuntime.releaseWhenIdle()
    }
}

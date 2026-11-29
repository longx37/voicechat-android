package local.voicechat.android.speech

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.voicechat.android.MainActivity
import local.voicechat.android.VoiceChatApplication

class SpeechService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tasks get() = SpeechTasks.get(this)
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotification = 0L
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "语音生成", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:speech")
            .apply { setReferenceCounted(false) }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = when {
            Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else -> 0
        }
        // Older AndroidX versions mask out the mediaProcessing bit introduced in API 35.
        // Passing that bit directly avoids starting a target-35 service with type NONE.
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification("正在准备语音生成"), type)
        else startForeground(NOTIFICATION, notification("正在准备语音生成"))
        if (intent?.action == CANCEL) tasks.cancelAll()
        if (wakeLock?.isHeld != true) { wakeLock?.acquire(2 * 60 * 60 * 1000L) }
        scope.launch {
            try {
                tasks.processQueue { job ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotification >= 750 || job.status != VoiceJobStatus.RUNNING) {
                        lastNotification = now
                        postNotification(NOTIFICATION, notification(job.progress))
                        if (job.status == VoiceJobStatus.READY && !(application as VoiceChatApplication).isVisible) {
                            postNotification(COMPLETED, notification("语音已保存，点击返回应用播放", true))
                        }
                    }
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { stopSelfResult(startId) }
            }
        }
        return START_STICKY
    }
    override fun onDestroy() {
        scope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }
    private fun postNotification(id: Int, value: Notification) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try { getSystemService(NotificationManager::class.java).notify(id, value) }
        catch (_: SecurityException) { /* Revoking notifications must not fail a completed voice task. */ }
    }
    private fun notification(message: String, completed: Boolean = false): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, 1, Intent(this, SpeechService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (completed) "VoiceChat · 语音已生成" else "VoiceChat · 正在生成语音").setContentText(message).setContentIntent(open)
            .setOnlyAlertOnce(true).setOngoing(!completed).setAutoCancel(completed).setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .apply { if (!completed) addAction(android.R.drawable.ic_media_pause, "停止", cancel) }.build()
    }
    companion object {
        private const val CHANNEL = "speech-generation"
        private const val NOTIFICATION = 1001
        private const val COMPLETED = 1002
        private const val CANCEL = "local.voicechat.android.STOP_SPEECH"
        fun start(context: Context) { ContextCompat.startForegroundService(context, Intent(context, SpeechService::class.java)) }
    }
}

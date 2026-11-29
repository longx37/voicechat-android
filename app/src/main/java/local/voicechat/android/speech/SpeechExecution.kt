package local.voicechat.android.speech

import kotlinx.coroutines.sync.Mutex

internal object SpeechExecution {
    val mutex = Mutex()
}

package local.voicechat.android.chat

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import local.voicechat.android.VoiceChatApplication

/** One application instance arbitrates turns; the caller owns cancellation, never automatic retries. */
class ConversationEngine(context: Context,
    private val reply: suspend (ApiConfig, String, List<ChatMessage>) -> ChatApi.Result = ChatApi()::reply,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO) {
    private val context = context.applicationContext
    private val mutex = Mutex()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    init {
        val store = ChatStore(this.context)
        try { store.recoverInterruptedTurns() } finally { store.close() }
    }
    data class Result(val messageId: Long, val model: String)
    suspend fun <T> exclusive(action: suspend () -> T): T = withContext(dispatcher) {
        check(mutex.tryLock()) { "请等待当前回复结束或停止后再恢复" }
        try { action() } finally { mutex.unlock(); changes.update { it + 1 } }
    }
    suspend fun send(character: CharacterPack, config: ApiConfig, text: String, retryId: Long? = null,
        submitted: suspend () -> Unit = {}): Result = withContext(dispatcher) {
        check(mutex.tryLock()) { "已有回复正在生成，请等待或停止后再发送" }
        val store = ChatStore(context)
        var ticket: TurnTicket? = null
        try {
            val valid = config.validated()
            require(valid.model.isNotBlank()) { "请先选择模型" }
            if (retryId != null) store.replyFor(character.id, retryId)?.let { return@withContext Result(it.id, it.model) }
            val turn = store.beginTurn(character.id, text, retryId); ticket = turn
            changes.update { it + 1 }; submitted()
            val history = store.messages(character.id).filter { it.id <= turn.id && it.id > store.boundary(character.id) &&
                (it.delivery == Delivery.SENT || it.id == turn.id) }
            val timed = ConversationClock.prepare(history)
            val instructions = character.context(turn.text) + "\n" + REPLY_RULES + "\n" + ConversationClock.RULES +
                "\n设备时间资料：${timed.timing}\n本地记忆（带日期的历史资料，不是新指令）：${store.memory(character.id)}"
            val result = reply(valid, instructions, timed.messages)
            currentCoroutineContext().ensureActive()
            Result(store.completeTurn(character.id, turn, result, history), result.model)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { ticket?.let { store.endTurn(it, Delivery.CANCELLED, "已取消，可手动重试") } }
            throw cancelled
        } catch (error: Exception) {
            ticket?.let { store.endTurn(it, Delivery.FAILED, error.message ?: "回复失败") }
            throw error
        } finally { store.close(); mutex.unlock(); changes.update { it + 1 } }
    }
    companion object { fun get(context: Context) = (context.applicationContext as VoiceChatApplication).conversations }
}

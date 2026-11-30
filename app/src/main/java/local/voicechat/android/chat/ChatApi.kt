package local.voicechat.android.chat

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ChatApi(private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(300, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build(),
    private val onPreview: (ReplyPreview) -> Unit = {}, private val subscription: ChatGptAuth? = null) {
    data class Result(val reply: ChatReply, val model: String)
    private suspend fun <T> execute(request: Request, parse: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("连接失败，请检查网络和接口地址"))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (!it.isSuccessful) {
                            val message = when (it.code) {
                                400 -> "模型或推理参数不受支持，请检查设置"
                                401 -> "API Key验证失败，请核对密钥和地域"
                                402 -> "API服务余额不足"
                                403 -> "API访问被拒绝，请检查业务空间、密钥所属空间及模型权限"
                                404, 405 -> "接口或模型不存在，可手动填写模型ID"
                                429 -> "API额度或请求频率达到限制"
                                else -> "API请求失败（HTTP ${it.code}）"
                            }
                            throw ApiFailure(it.code, message)
                        }
                        parse(it)
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
            }
        })
    }
    class ApiFailure(val code: Int, message: String) : IllegalStateException(message)
    private fun request(config: ApiConfig, url: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer ${config.key}")

    suspend fun models(value: ApiConfig): List<String> {
        val config = value.validated()
        if (config.provider == ApiProvider.CHATGPT) {
            val auth = subscription ?: error("请从应用内使用ChatGPT订阅登录")
            val token = auth.accessToken()
            return execute(request(config.copy(key = token), ChatGptAuth.RESOURCE + "/models").get().build()) {
                val payload = JSONObject(it.body!!.string()).optJSONArray("models") ?: error("账号未返回订阅模型列表")
                val levels = linkedMapOf<String, List<String>>()
                for (i in 0 until payload.length()) {
                    val row = payload.getJSONObject(i)
                    if (row.optString("visibility") != "list") continue
                    val id = row.optString("slug"); if (id.isBlank()) continue
                    val values = row.optJSONArray("supported_reasoning_levels") ?: JSONArray()
                    levels[id] = (0 until values.length()).mapNotNull { values.optJSONObject(it)?.optString("effort") }
                }
                check(levels.isNotEmpty()) { "账号暂未返回可用订阅模型，请核对授权" }
                auth.capabilities(levels)
                levels.keys.toList()
            }
        }
        val uri = java.net.URI(config.baseUrl)
        if (config.provider == ApiProvider.QWEN && uri.host.endsWith(".maas.aliyuncs.com") &&
            !uri.host.startsWith("trial.") && !uri.host.startsWith("token-plan.")) {
            val all = ArrayList<String>()
            try {
                for (page in 1..25) {
                    val url = "${uri.scheme}://${uri.authority}/api/v1/models?page_no=$page&page_size=20&capabilities=TG"
                    val json = execute(request(config, url).get().build()) { JSONObject(it.body!!.string()) }
                    require(json.optBoolean("success", true)) { "业务空间模型列表读取失败" }
                    val output = json.getJSONObject("output")
                    val batch = output.getJSONArray("models")
                    for (i in 0 until batch.length()) batch.getJSONObject(i).optString("model").takeIf(String::isNotBlank)?.let(all::add)
                    if (batch.length() == 0 || page*20 >= output.optInt("total", 0)) return all.distinct().sorted()
                }
                return all.distinct().sorted()
            } catch (e: ApiFailure) { if (e.code != 404 && e.code != 405) throw e }
        }
        return execute(request(config, config.baseUrl + "/models").get().build()) { response ->
            val data = JSONObject(response.body!!.string()).getJSONArray("data")
            (0 until data.length()).mapNotNull { data.getJSONObject(it).optString("id").takeIf(String::isNotBlank) }.distinct().sorted()
        }
    }

    suspend fun reply(value: ApiConfig, instructions: String, history: List<ChatMessage>): Result {
        val config = value.validated()
        require(config.model.isNotBlank()) { "请先选择或填写模型ID" }
        if (config.provider == ApiProvider.CHATGPT) return subscriptionReply(config, instructions, history)
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", instructions))
        for (row in history) {
            val content = if (row.role == "user") "【消息ID:${row.id}】\n${row.text}" else
                JSONObject().put("ja", row.text).put("zh", row.translation).toString()
            messages.put(JSONObject().put("role", row.role).put("content", content))
        }
        val body = JSONObject().put("model", config.model).put("messages", messages).put("stream", true)
        config.reasoning(body)
        if (config.provider == ApiProvider.QWEN && config.model.startsWith("qwen4-max")) body.put("preserve_thinking", false)
        val request = request(config, config.baseUrl + "/chat/completions")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return execute(request) { response ->
            var model = config.model
            val text = StringBuilder()
            var completed = false
            fun event(payload: String): Boolean {
                if (payload.trim() == "[DONE]") return true
                val json = JSONObject(payload)
                require(!json.has("error")) { "API返回错误，回复未完成" }
                model = json.optString("model", model)
                val choices = json.optJSONArray("choices") ?: return false
                for (i in 0 until choices.length()) {
                    val choice = choices.getJSONObject(i)
                    if (choice.optInt("index", 0) != 0) continue
                    val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                    (delta?.opt("content") as? String)?.let(text::append)
                    require(text.length <= 100_000) { "AI回复过长" }
                    onPreview(ReplyPreview.parse(text.toString()))
                    val finish = choice.opt("finish_reason") as? String
                    if (finish == "stop") completed = true
                    else require(finish.isNullOrEmpty()) { "AI回复被截断或过滤，请重试" }
                }
                return false
            }
            val responseBody = requireNotNull(response.body)
            if (responseBody.contentType()?.subtype?.contains("event-stream") == true) {
                val source = responseBody.source()
                val payload = ArrayList<String>()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.startsWith("data:")) payload.add(line.substring(5).trimStart())
                    else if (line.isEmpty() && payload.isNotEmpty()) {
                        val stop = event(payload.joinToString("\n")); payload.clear()
                        if (stop) break
                    }
                }
                if (payload.isNotEmpty()) event(payload.joinToString("\n"))
            } else event(responseBody.string())
            require(completed) { "API连接提前结束，回复尚未完成，请重试" }
            Result(ChatReply.parse(text.toString()), model)
        }
    }

    private suspend fun subscriptionReply(config: ApiConfig, instructions: String, history: List<ChatMessage>): Result {
        val auth = subscription ?: error("请先使用ChatGPT订阅登录")
        val token = auth.accessToken()
        val input = JSONArray(history.map { row -> JSONObject().put("role", row.role).put("content",
            if (row.role == "user") "【消息ID:${row.id}】\n${row.text}" else JSONObject().put("ja", row.text).put("zh", row.translation).toString()) })
        val body = JSONObject().put("model", config.model).put("instructions", instructions).put("input", input).put("store", false).put("stream", true)
        if (config.effort != "auto") {
            require(config.effort in auth.efforts(config.model)) { "该订阅模型不支持所选推理强度，请重新读取模型列表" }
            body.put("reasoning", JSONObject().put("effort", config.effort))
        }
        val req = request(config.copy(key = token), ChatGptAuth.RESOURCE + "/responses")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return execute(req) { response ->
            val text = StringBuilder(); var done = false; var model = config.model
            fun event(payload: String) {
                if (payload == "[DONE]") return
                val json = JSONObject(payload)
                when (json.optString("type")) {
                    "response.output_text.delta" -> {
                        text.append(json.optString("delta")); require(text.length <= 100_000) { "回复过长" }
                        onPreview(ReplyPreview.parse(text.toString()))
                    }
                    "response.completed" -> { done = true; model = json.optJSONObject("response")?.optString("model", model) ?: model }
                    "response.failed", "response.incomplete", "error" -> error("ChatGPT回复未完成，请检查订阅额度或重试")
                }
            }
            val source = requireNotNull(response.body).source(); val lines = ArrayList<String>()
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (line.startsWith("data:")) lines.add(line.substring(5).trimStart())
                else if (line.isEmpty() && lines.isNotEmpty()) { event(lines.joinToString("\n")); lines.clear(); if (done) break }
            }
            if (lines.isNotEmpty()) event(lines.joinToString("\n"))
            require(done) { "ChatGPT连接提前结束，回复未完成" }
            Result(ChatReply.parse(text.toString()), model)
        }
    }
}

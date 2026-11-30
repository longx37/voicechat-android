package local.voicechat.android.chat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ApiProvider(val label: String, val defaultUrl: String) {
    QWEN("千问", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com"),
    CHATGPT("ChatGPT 订阅", "https://api.openai.com/v1"),
    OPENAI("OpenAI API", "https://api.openai.com/v1"), CUSTOM("自定义兼容API", "")
}

data class ApiConfig(val provider: ApiProvider = ApiProvider.QWEN, val baseUrl: String = provider.defaultUrl,
    val key: String = "", val model: String = "", val effort: String = "auto",
    val supportedEfforts: List<String> = emptyList()) {
    override fun toString() = "ApiConfig(provider=$provider, model=$model, key=hidden)"
    fun validated(): ApiConfig {
        var url = baseUrl.trim().trimEnd('/')
        if (!url.contains("://")) url = "https://$url"
        val uri = try { URI(url) } catch (_: Exception) { error("接口地址格式不正确") }
        require(!uri.host.isNullOrBlank() && (uri.scheme == "https" ||
            (uri.scheme == "http" && uri.host in listOf("localhost", "127.0.0.1", "::1")))) { "请填写HTTPS接口地址" }
        require(uri.userInfo == null && uri.query == null && uri.fragment == null) { "接口地址不能包含密码或查询参数" }
        require(!url.contains('{') && !url.contains('}')) { "请填写实际业务空间地址" }
        require(!listOf("/models", "/chat/completions", "/responses").any(url::endsWith)) { "请填写Base URL，不包含具体接口路径" }
        if (provider == ApiProvider.QWEN && uri.path.isNullOrEmpty()) url += "/compatible-mode/v1"
        if (provider == ApiProvider.CHATGPT) require(url == ChatGptAuth.RESOURCE) { "订阅登录只能使用官方服务地址" }
        else require(key.isNotBlank()) { "请先填写API Key" }
        return copy(baseUrl = url, key = key.trim(), model = model.trim())
    }

    fun efforts(): List<String> = when {
        provider == ApiProvider.CHATGPT -> listOf("auto") + supportedEfforts.filter { it in setOf("none", "minimal", "low", "medium", "high", "xhigh", "max") }.distinct()
        provider == ApiProvider.DEEPSEEK && (model == "deepseek-flash" || model.startsWith("deepseek-v4-")) -> listOf("auto", "none", "low", "high", "max")
        provider == ApiProvider.QWEN && model.startsWith("qwen4-max") -> listOf("auto", "none", "low", "high", "xhigh")
        provider == ApiProvider.QWEN && (model.startsWith("qwen-plus") || model.startsWith("qwen-flash") || model.startsWith("qwen3")) -> listOf("auto", "none", "enabled")
        provider == ApiProvider.OPENAI && (model.startsWith("gpt-5") || model.startsWith("o3") || model.startsWith("o4")) -> listOf("auto", "low", "medium", "high")
        else -> listOf("auto")
    }

    fun reasoning(body: JSONObject) {
        require(effort in efforts()) { "当前模型不支持所选推理选项，请改为自动" }
        if (effort == "auto") return
        when (provider) {
            ApiProvider.DEEPSEEK -> {
                body.put("thinking", JSONObject().put("type", if (effort == "none") "disabled" else "enabled"))
                if (effort != "none") body.put("reasoning_effort", effort)
            }
            ApiProvider.QWEN -> if (model.startsWith("qwen4-max")) body.put("reasoning_effort", effort)
                else body.put("enable_thinking", effort == "enabled")
            else -> body.put("reasoning_effort", effort)
        }
    }
}

/** API secrets are encrypted with a non-exportable Android Keystore key. */
class ApiSettings(context: Context) {
    private val preferences = context.getSharedPreferences("api-settings", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey("voicechat-api", null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("voicechat-api", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun active() = runCatching { ApiProvider.valueOf(preferences.getString("active", null) ?: "QWEN") }.getOrDefault(ApiProvider.QWEN)
    fun load(provider: ApiProvider = active()): ApiConfig {
        val json = readEncrypted(provider.name) ?: return ApiConfig(provider)
        val efforts = json.optJSONArray("supported_efforts")
        return ApiConfig(provider, json.getString("url"), json.getString("key"), json.getString("model"), json.optString("effort", "auto"),
            if (efforts == null) emptyList() else (0 until efforts.length()).map(efforts::getString))
    }
    private fun readEncrypted(name: String): JSONObject? {
        val saved = preferences.getString(name, null) ?: return null
        val envelope = JSONObject(saved)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)))
        val data = cipher.doFinal(Base64.decode(envelope.getString("data"), Base64.NO_WRAP))
        return JSONObject(data.toString(Charsets.UTF_8))
    }
    fun save(value: ApiConfig) {
        val config = value.validated()
        val json = JSONObject().put("url", config.baseUrl).put("key", config.key).put("model", config.model).put("effort", config.effort)
            .put("supported_efforts", org.json.JSONArray(config.supportedEfforts))
        writeEncrypted(config.provider.name, json, config.provider.name)
    }
    internal fun account() = readEncrypted("__chatgpt_account")
    internal fun account(value: JSONObject?) {
        if (value == null) check(preferences.edit().remove("__chatgpt_account").commit())
        else writeEncrypted("__chatgpt_account", value)
    }
    private fun writeEncrypted(name: String, json: JSONObject, active: String? = null) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val envelope = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        val edit = preferences.edit().putString(name, envelope.toString())
        if (active != null) edit.putString("active", active)
        check(edit.commit())
    }
}

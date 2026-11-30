package local.voicechat.android.chat

import android.content.Context
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Independent public-client OAuth registration. Desktop and Codex tokens are never imported. */
class ChatGptAuth(context: Context) {
    private val settings = ApiSettings(context)
    private val preferences = context.getSharedPreferences("chatgpt-client", 0)
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    fun email(): String = settings.account()?.optString("email").orEmpty()
    fun efforts(model: String): List<String> = runCatching {
        val values = JSONObject(preferences.getString("model-efforts", "{}")!!).optJSONArray(model) ?: JSONArray()
        (0 until values.length()).map(values::getString)
    }.getOrDefault(emptyList())
    fun capabilities(values: Map<String, List<String>>) {
        val json = JSONObject(); values.forEach { (model, levels) -> json.put(model, JSONArray(levels)) }
        preferences.edit().putString("model-efforts", json.toString()).apply()
    }
    private fun json(request: Request): JSONObject = http.newCall(request).execute().use {
        check(it.isSuccessful) {
            when (it.code) {
                401 -> "ChatGPT登录已失效，请重新登录"
                403 -> "账号尚未获准使用订阅共享或所选模型"
                429 -> "ChatGPT订阅额度或请求频率达到限制"
                else -> "ChatGPT登录服务请求失败（HTTP ${it.code}）"
            }
        }
        val text = it.body?.string().orEmpty()
        check(text.length <= 2_000_000) { "登录服务响应过大" }
        JSONObject(text)
    }
    private fun get(url: String) = json(Request.Builder().url(url).get().build())
    private fun token(fields: Map<String, String>): JSONObject {
        val form = FormBody.Builder(); fields.forEach { (k, v) -> form.add(k, v) }
        return json(Request.Builder().url(TOKEN).post(form.build()).build())
    }
    suspend fun signIn(openBrowser: suspend (String) -> Unit): String = withContext(Dispatchers.IO) {
        val state = random(); val nonce = random(); val verifier = random()
        val host = preferences.getString("host-id", null) ?: ("urn:uuid:" + UUID.randomUUID()).also {
            check(preferences.edit().putString("host-id", it).commit())
        }
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 500
            val redirect = "http://127.0.0.1:${server.localPort}/auth/callback"
            val authorize = Uri.parse("$ISSUER/api/accounts/authorize").buildUpon()
            mapOf("client_id" to "dynamic_agent_client", "ext_agent_host_id" to host,
                "agent_name_hint" to "VoiceChat Android", "redirect_uri" to redirect,
                "response_type" to "code", "scope" to SCOPES, "resource" to RESOURCE,
                "state" to state, "nonce" to nonce, "code_challenge_method" to "S256", "code_challenge" to challenge)
                .forEach { (k, v) -> authorize.appendQueryParameter(k, v) }
            openBrowser(authorize.build().toString())
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            var callback: Uri? = null
            while (callback == null) {
                currentCoroutineContext().ensureActive()
                check(System.nanoTime() < deadline) { "登录等待超时，请重新点击登录" }
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 1500
                        val bytes = ArrayList<Byte>()
                        val input = socket.getInputStream()
                        while (bytes.size < 8192) {
                            val b = input.read(); if (b < 0 || b == 10) break
                            bytes.add(b.toByte())
                        }
                        val first = bytes.toByteArray().toString(Charsets.US_ASCII).trim().split(' ')
                        val uri = first.getOrNull(1)?.let { Uri.parse("http://127.0.0.1$it") }
                        val valid = first.firstOrNull() == "GET" && uri?.path == "/auth/callback" &&
                            constantEquals(uri.getQueryParameter("state").orEmpty(), state)
                        val message = if (valid) "授权回调已收到，请返回 VoiceChat 等待登录完成。" else "无效回调。"
                        val body = message.toByteArray(Charsets.UTF_8)
                        val header = "HTTP/1.1 ${if (valid) "200 OK" else "400 Bad Request"}\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n"
                        socket.getOutputStream().apply { write(header.toByteArray(Charsets.US_ASCII)); write(body); flush() }
                        if (valid) callback = uri
                    }
                } catch (_: SocketTimeoutException) { /* Poll cancellation while the browser is open. */ }
            }
            val result = requireNotNull(callback)
            check(result.getQueryParameter("error").isNullOrBlank()) { "登录未获授权，请重新登录并允许使用订阅额度" }
            val client = result.getQueryParameter("client_id").orEmpty()
            val code = result.getQueryParameter("code").orEmpty()
            check(client.isNotBlank() && client != "dynamic_agent_client" && code.isNotBlank()) { "登录注册未完成，缺少客户端标识或授权码" }
            val tokens = token(mapOf("grant_type" to "authorization_code", "client_id" to client, "code" to code,
                "code_verifier" to verifier, "redirect_uri" to redirect, "resource" to RESOURCE))
            val discovery = get("$ISSUER/.well-known/openid-configuration")
            check(discovery.optString("issuer") == ISSUER) { "登录服务身份配置无效" }
            val jwks = discovery.getString("jwks_uri"); requireAuthUrl(jwks)
            val identity = verifyIdentity(tokens.getString("id_token"), get(jwks), client, nonce)
            check("chatgpt.tokens.use.direct" in tokens.optString("scope").split(' ')) { "账号未授权使用订阅额度，请重新登录授权" }
            check(tokens.optString("access_token").isNotBlank() && tokens.optString("refresh_token").isNotBlank()) { "登录凭据不完整" }
            tokens.put("client_id", client).put("email", identity.optString("email", "ChatGPT账号"))
                .put("expires_at", System.currentTimeMillis() / 1000 + tokens.optLong("expires_in", 3600))
            currentCoroutineContext().ensureActive()
            accountLock.withLock { settings.account(tokens) }
            tokens.getString("email")
        }
    }
    suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        accountLock.withLock {
            val account = settings.account() ?: error("请先使用ChatGPT订阅登录")
            check("chatgpt.tokens.use.direct" in account.optString("scope").split(' ')) { "请重新登录并授权订阅额度" }
            if (account.optLong("expires_at") < System.currentTimeMillis() / 1000 + 90) {
                val fresh = token(mapOf("grant_type" to "refresh_token", "client_id" to account.getString("client_id"),
                    "refresh_token" to account.getString("refresh_token"), "resource" to RESOURCE))
                check(fresh.optString("access_token").isNotBlank()) { "登录刷新未完成，请重新登录" }
                fresh.keys().forEach { account.put(it, fresh.get(it)) }
                check("chatgpt.tokens.use.direct" in account.optString("scope").split(' ')) { "请重新登录并授权订阅额度" }
                account.put("expires_at", System.currentTimeMillis() / 1000 + fresh.optLong("expires_in", 3600))
                settings.account(account)
            }
            account.getString("access_token")
        }
    }
    suspend fun signOut(): Boolean = withContext(Dispatchers.IO) {
        accountLock.withLock {
            val account = settings.account(); var revoked = account == null
            try {
                if (account != null) {
                    val endpoint = get("$ISSUER/.well-known/openid-configuration").getString("revocation_endpoint")
                    requireAuthUrl(endpoint)
                    val form = FormBody.Builder().add("token", account.getString("refresh_token"))
                        .add("token_type_hint", "refresh_token").add("client_id", account.getString("client_id")).build()
                    http.newCall(Request.Builder().url(endpoint).post(form).build()).execute().use { revoked = it.code == 200 }
                }
            } catch (_: Exception) { /* Always remove the local credential, even if revocation is unavailable. */ }
            finally { settings.account(null); preferences.edit().remove("model-efforts").apply() }
            revoked
        }
    }
    companion object {
        const val ISSUER = "https://auth.openai.com"
        const val RESOURCE = "https://api.openai.com/v1"
        private const val TOKEN = "$ISSUER/api/accounts/oauth/token"
        private const val SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
        private val accountLock = Mutex()
        private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        private fun decode(text: String) = Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP)
        private fun random() = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
        private fun constantEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
        private fun requireAuthUrl(url: String) {
            val uri = java.net.URI(url)
            require(uri.scheme == "https" && uri.host == "auth.openai.com" && uri.userInfo == null && uri.port in listOf(-1, 443) && uri.fragment == null) { "登录服务地址验证失败" }
        }
        internal fun verifyIdentity(token: String, jwks: JSONObject, client: String, nonce: String, now: Long = System.currentTimeMillis() / 1000): JSONObject {
            require(token.length <= 131072) { "身份令牌过大" }
            val parts = token.split('.'); require(parts.size == 3) { "身份令牌格式无效" }
            val header = JSONObject(decode(parts[0]).toString(Charsets.UTF_8))
            require(header.optString("alg") == "RS256") { "不支持的登录签名算法" }
            val keys = jwks.getJSONArray("keys")
            val key = (0 until keys.length()).map(keys::getJSONObject).firstOrNull { it.optString("kid") == header.optString("kid") }
                ?: error("登录签名密钥不存在")
            require(key.optString("kty") == "RSA" && key.optString("alg", "RS256") == "RS256" && key.optString("use", "sig") == "sig") { "登录密钥类型无效" }
            val rsa = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(1, decode(key.getString("n"))), BigInteger(1, decode(key.getString("e")))))
            val verifier = Signature.getInstance("SHA256withRSA"); verifier.initVerify(rsa)
            verifier.update((parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII))
            require(verifier.verify(decode(parts[2]))) { "登录签名验证失败" }
            val claims = JSONObject(decode(parts[1]).toString(Charsets.UTF_8))
            val aud = claims.opt("aud")
            val audience = aud == client || (aud is JSONArray && (0 until aud.length()).any { aud.optString(it) == client })
            val authorizedParty = (!claims.has("azp") && !(aud is JSONArray && aud.length() > 1)) || claims.optString("azp") == client
            require(audience && authorizedParty && claims.optString("iss") == ISSUER && claims.optString("sub").isNotBlank() &&
                claims.has("iat") && claims.getLong("iat") <= now + 5 && claims.getLong("exp") > now - 5 &&
                claims.optLong("nbf", 0) <= now + 5 && constantEquals(claims.optString("nonce"), nonce)) { "登录身份、有效期或随机校验失败" }
            return claims
        }
    }
}

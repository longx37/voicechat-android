package local.voicechat.android.chat

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChatGptIdentityTest {
    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    @Test fun signedIdentityMustMatchNonceAudienceIssuerAndTime() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = pair.public as RSAPublicKey
        fun unsigned(bytes: ByteArray) = if (bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        val jwks = JSONObject().put("keys", JSONArray().put(JSONObject().put("kid", "test").put("kty", "RSA")
            .put("n", b64(unsigned(key.modulus.toByteArray()))).put("e", b64(unsigned(key.publicExponent.toByteArray())))))
        val claims = JSONObject().put("iss", ChatGptAuth.ISSUER).put("aud", "test-client").put("sub", "subject")
            .put("iat", 1000).put("exp", 1200).put("nonce", "test-nonce")
        fun token(value: JSONObject): String {
            val content = b64("""{"alg":"RS256","kid":"test"}""".toByteArray()) + "." + b64(value.toString().toByteArray())
            val signer = Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update(content.toByteArray(Charsets.US_ASCII)) }
            return content + "." + b64(signer.sign())
        }
        val valid = token(claims)
        assertEquals("subject", ChatGptAuth.verifyIdentity(valid, jwks, "test-client", "test-nonce", 1100).getString("sub"))
        for (failure in listOf<() -> Unit>(
            { ChatGptAuth.verifyIdentity(valid, jwks, "wrong-client", "test-nonce", 1100) },
            { ChatGptAuth.verifyIdentity(valid, jwks, "test-client", "wrong-nonce", 1100) },
            { ChatGptAuth.verifyIdentity(valid, jwks, "test-client", "test-nonce", 1300) },
            { ChatGptAuth.verifyIdentity(token(JSONObject(claims.toString()).put("iss", "https://example.com")), jwks, "test-client", "test-nonce", 1100) },
            { ChatGptAuth.verifyIdentity(valid.substringBeforeLast('.') + "." + b64(ByteArray(256)), jwks, "test-client", "test-nonce", 1100) }
        )) {
            var rejected = false
            try { failure() } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue("Invalid identity accepted", rejected)
        }
    }
    @Test fun subscriptionCredentialsCannotBeDirectedToAnArbitraryHost() {
        assertEquals("", ApiConfig(ApiProvider.CHATGPT).validated().key)
        var rejected = false
        try { ApiConfig(ApiProvider.CHATGPT, "https://example.com/v1").validated() } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        assertEquals(listOf("auto", "high"), ApiConfig(ApiProvider.CHATGPT, supportedEfforts = listOf("high", "invented")).efforts())
    }
}

package org.rtspmic.core.auth

import java.security.MessageDigest
import java.security.SecureRandom

/** Credentials as entered by the user. Never logged, never serialised into status output. */
class Credentials(val username: String, val password: String) {
    override fun toString() = "Credentials(username=$username, password=***)"
}

/**
 * HTTP/RTSP Digest authentication (RFC 7616 / RFC 2617, MD5, qop=auth) for trusted-LAN use.
 * The password itself never crosses the network. Nonces are stateless (timestamp + HMAC-like
 * hash with a per-instance secret) and expire after [nonceLifetimeSeconds]; replay of a captured
 * response within that window is possible, which is acceptable on a trusted private network.
 */
class DigestAuthenticator(
    private val realm: String,
    credentials: Credentials,
    private val nonceLifetimeSeconds: Long = 600
) {
    enum class Result { OK, UNAUTHORIZED, STALE }

    private val user = credentials.username
    private val ha1 = md5Hex("${credentials.username}:$realm:${credentials.password}")
    private val secret = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val secretHex = secret.joinToString("") { "%02x".format(it) }

    /** Value for a WWW-Authenticate header. */
    fun challenge(stale: Boolean = false): String =
        "Digest realm=\"$realm\", qop=\"auth\", algorithm=MD5, nonce=\"${newNonce()}\"" + if (stale) ", stale=true" else ""

    fun verify(method: String, authorizationHeader: String?): Result {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Digest ", ignoreCase = true)) return Result.UNAUTHORIZED
        val p = parseParams(authorizationHeader.substring(7))
        val username = p["username"] ?: return Result.UNAUTHORIZED
        val nonce = p["nonce"] ?: return Result.UNAUTHORIZED
        val uri = p["uri"] ?: return Result.UNAUTHORIZED
        val response = p["response"] ?: return Result.UNAUTHORIZED
        if (p["realm"] != null && p["realm"] != realm) return Result.UNAUTHORIZED
        val algorithm = p["algorithm"]
        if (algorithm != null && !algorithm.equals("MD5", ignoreCase = true)) return Result.UNAUTHORIZED

        val nonceState = checkNonce(nonce)
        if (nonceState == null) return Result.UNAUTHORIZED

        val ha2 = md5Hex("$method:$uri")
        val qop = p["qop"]
        val expected = if (qop != null) {
            if (!qop.equals("auth", ignoreCase = true)) return Result.UNAUTHORIZED
            val nc = p["nc"] ?: return Result.UNAUTHORIZED
            val cnonce = p["cnonce"] ?: return Result.UNAUTHORIZED
            md5Hex("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
        } else {
            md5Hex("$ha1:$nonce:$ha2") // RFC 2069 clients
        }
        val ok = constantTimeEquals(expected, response.lowercase()) and constantTimeEquals(user, username)
        if (!ok) return Result.UNAUTHORIZED
        return if (nonceState) Result.OK else Result.STALE
    }

    private fun newNonce(): String {
        val ts = java.lang.Long.toHexString(System.currentTimeMillis() / 1000).padStart(10, '0')
        return ts + md5Hex("$ts:$secretHex")
    }

    /** null = invalid, true = valid and fresh, false = valid but expired. */
    private fun checkNonce(nonce: String): Boolean? {
        if (nonce.length != 10 + 32) return null
        val ts = nonce.substring(0, 10)
        if (!constantTimeEquals(md5Hex("$ts:$secretHex"), nonce.substring(10))) return null
        val issued = ts.toLongOrNull(16) ?: return null
        return (System.currentTimeMillis() / 1000 - issued) <= nonceLifetimeSeconds
    }

    companion object {
        fun md5Hex(s: String): String {
            val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            return d.joinToString("") { "%02x".format(it) }
        }

        private fun constantTimeEquals(a: String, b: String): Boolean {
            val x = a.toByteArray(Charsets.UTF_8)
            val y = b.toByteArray(Charsets.UTF_8)
            return MessageDigest.isEqual(x, y)
        }

        /** Parses `key=value, key="quoted value"` lists. */
        internal fun parseParams(s: String): Map<String, String> {
            val out = HashMap<String, String>()
            var i = 0
            val n = s.length
            while (i < n) {
                while (i < n && (s[i] == ' ' || s[i] == ',')) i++
                val ks = i
                while (i < n && s[i] != '=' && s[i] != ',') i++
                if (i >= n || s[i] != '=') { if (i == ks) i++; continue }
                val key = s.substring(ks, i).trim().lowercase()
                i++ // '='
                val value: String
                if (i < n && s[i] == '"') {
                    i++
                    val sb = StringBuilder()
                    while (i < n && s[i] != '"') {
                        if (s[i] == '\\' && i + 1 < n) i++
                        sb.append(s[i]); i++
                    }
                    i++ // closing quote
                    value = sb.toString()
                } else {
                    val vs = i
                    while (i < n && s[i] != ',') i++
                    value = s.substring(vs, i).trim()
                }
                out[key] = value
            }
            return out
        }
    }
}

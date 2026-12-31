// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.network.http

import xdm.core.util.CryptoProviders
import java.security.SecureRandom

/**
 * A Digest challenge XDM can answer. [algorithm] is the name as the server wrote it, null when it named
 * none (MD5); [qopAuth] is false for the old form without `qop`.
 */
class DigestChallenge(
    val realm: String,
    val nonce: String,
    val opaque: String?,
    val algorithm: String?,
    val qopAuth: Boolean,
    /** The credentials were right, only the nonce was too old: answer again with this one. */
    val stale: Boolean,
) {
    internal val hash: String get() = if (algorithm.orEmpty().startsWith("SHA-256", ignoreCase = true)) "SHA-256" else "MD5"
    internal val session: Boolean get() = algorithm.orEmpty().endsWith("-sess", ignoreCase = true)
}

/** HTTP Digest authentication (RFC 7616, and RFC 2617 for servers without `qop`), for requests without a body. */
object Digest {
    private val ALGORITHMS = listOf("MD5", "MD5-sess", "SHA-256", "SHA-256-sess")
    private val random = SecureRandom()

    /**
     * The strongest answerable challenge among [offers] (the parameters of each `Digest` challenge, names in
     * lower case), or null: an unknown algorithm, or a `qop` without `auth`.
     */
    fun choose(offers: List<Map<String?, String>>): DigestChallenge? {
        val usable = offers.mapNotNull { parse(it) }
        return usable.firstOrNull { it.hash == "SHA-256" } ?: usable.firstOrNull()
    }

    private fun parse(params: Map<String?, String>): DigestChallenge? {
        val nonce = params["nonce"] ?: return null
        val algorithm = params["algorithm"]
        if (algorithm != null && ALGORITHMS.none { it.equals(algorithm, ignoreCase = true) }) return null
        val qop = params["qop"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val auth = qop.any { it.equals("auth", ignoreCase = true) }
        if (qop.isNotEmpty() && !auth) return null
        return DigestChallenge(
            params["realm"].orEmpty(), nonce, params["opaque"], algorithm, auth, params["stale"].equals("true", ignoreCase = true),
        )
    }

    /** False for a user name that cannot be written in a header. */
    fun canSend(user: String): Boolean = user.none { it < ' ' || it == '\u007f' }

    /**
     * The `Authorization` / `Proxy-Authorization` value for one request. [uri] is the path with its query, or
     * `host:port` for a CONNECT; [count] says how often this nonce has been used, this request included. The
     * value may hold non-ASCII characters (the user name or realm), to be sent as UTF-8.
     */
    fun authorization(
        challenge: DigestChallenge, credentials: BasicCredentials, method: String, uri: String, count: Int,
        cnonce: String = newCnonce(),
    ): String {
        fun h(text: String) = hex(CryptoProviders.messageDigest(challenge.hash).digest(text.toByteArray(Charsets.UTF_8)))
        val login = h("${credentials.user}:${challenge.realm}:${credentials.password}")
        val a1 = if (challenge.session) h("$login:${challenge.nonce}:$cnonce") else login
        val a2 = h("$method:$uri")
        val nc = "00000000".plus(Integer.toHexString(count)).takeLast(8)
        val response = if (challenge.qopAuth) h("$a1:${challenge.nonce}:$nc:$cnonce:auth:$a2") else h("$a1:${challenge.nonce}:$a2")

        val fields = mutableListOf(
            "username=${quote(credentials.user)}", "realm=${quote(challenge.realm)}", "nonce=${quote(challenge.nonce)}",
            "uri=${quote(uri)}", "response=\"$response\"",
        )
        challenge.algorithm?.let { fields += "algorithm=$it" }
        challenge.opaque?.let { fields += "opaque=${quote(it)}" }
        if (challenge.qopAuth) fields += listOf("qop=auth", "nc=$nc")
        if (challenge.qopAuth || challenge.session) fields += "cnonce=\"$cnonce\""
        return "Digest " + fields.joinToString(", ")
    }

    private fun quote(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun newCnonce() = hex(ByteArray(16).also { random.nextBytes(it) })

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** How often each nonce has been used: servers refuse a count they have already seen. Keeps the latest ones. */
class DigestNonceCounter {
    private val counts = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>) = size > MAX_NONCES
    }

    /** The count for the next request with [nonce], starting at 1. */
    fun next(nonce: String): Int = synchronized(counts) {
        val count = (counts[nonce] ?: 0) + 1
        counts[nonce] = count
        count
    }

    private companion object {
        const val MAX_NONCES = 64
    }
}

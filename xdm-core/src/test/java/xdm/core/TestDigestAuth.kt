// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.core.network.http.AuthScope
import xdm.core.network.http.BasicCredentials
import xdm.core.network.http.CredentialPrompt
import xdm.core.network.http.HttpAuth
import xdm.core.network.http.impl.HttpClientImpl
import xdm.core.util.isLinkExpiredStatus
import java.io.Closeable
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Digest against servers and proxies that check the URI, the nonce and its count, as strict ones do. */
class TestDigestAuth {
    private val right = BasicCredentials("alice", "right")
    private val wrong = BasicCredentials("alice", "wrong")
    private val open = mutableListOf<Closeable>()

    @AfterEach
    fun tearDown() = open.asReversed().forEach { it.close() }

    private class ScriptedPrompt(vararg answers: BasicCredentials?) : CredentialPrompt {
        private val queue = ArrayDeque(answers.toList())
        val asked: MutableList<Pair<AuthScope, Boolean>> = Collections.synchronizedList(mutableListOf())
        override fun ask(scope: AuthScope, rejected: Boolean): BasicCredentials? {
            asked += scope to rejected
            Thread.sleep(100) // let parallel segments pile up on the same scope
            return synchronized(queue) { queue.removeFirstOrNull() }
        }
    }

    /** Checks Digest answers with its own arithmetic. With [oneNonce] every challenge carries the same nonce. */
    private class Verifier(
        val proxy: Boolean, val user: String = "alice", val password: String = "right", val realm: String = "files",
        val algorithm: String = "MD5", val oneNonce: Boolean = false, val alwaysStale: Boolean = false, staleFirst: Int = 0,
    ) {
        private val issued = AtomicInteger()
        private val staleLeft = AtomicInteger(staleFirst)
        private val used = ConcurrentHashMap<String, MutableSet<String>>()
        val accepted = AtomicInteger()
        val offeredUsers: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Null when [r] is authorized, else the refusal. */
        fun check(r: RawRequest): RawReply? {
            val header = r.header(if (proxy) "Proxy-Authorization" else "Authorization")
            if (header == null || !header.startsWith("Digest ")) return challenge(false)
            val f = Regex("(\\w+)=(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^,\\s]+))").findAll(header.substring(7))
                .associate { it.groupValues[1] to it.groupValues[2].replace(Regex("\\\\(.)"), "$1") + it.groupValues[3] }
            offeredUsers += f.getValue("username")
            // A plain proxy request names the whole URL; the answer is computed over its path.
            val uri = if (r.method == "CONNECT") r.target else r.target.replace(Regex("^http://[^/]+"), "")
            if (f["uri"] != uri) return RawReply("400 Bad Request", body = "uri ${f["uri"]} for $uri")
            fun h(s: String) = MessageDigest.getInstance(if (algorithm == "MD5") "MD5" else "SHA-256").digest(s.toByteArray())
                .joinToString("") { "%02x".format(it) }
            val expected = h("${h("$user:$realm:$password")}:${f["nonce"]}:${f["nc"]}:${f["cnonce"]}:auth:${h("${r.method}:$uri")}")
            if (f["response"] != expected || f["username"] != user) return challenge(false)
            val seen = used[f.getValue("nonce")] ?: return challenge(true)
            if (alwaysStale || staleLeft.getAndDecrement() > 0 || !seen.add(f.getValue("nc"))) return challenge(true)
            accepted.incrementAndGet()
            return null
        }

        private fun challenge(stale: Boolean): RawReply {
            val nonce = if (oneNonce) "same" else "n${issued.incrementAndGet()}"
            used.computeIfAbsent(nonce) { ConcurrentHashMap.newKeySet() }
            val value = "Digest realm=\"$realm\", qop=\"auth\", nonce=\"$nonce\", algorithm=$algorithm" + if (stale) ", stale=true" else ""
            return if (proxy) RawReply("407 Proxy Authentication Required", listOf("Proxy-Authenticate" to value))
            else RawReply("401 Unauthorized", listOf("WWW-Authenticate" to value))
        }
    }

    private val ok = RawReply("200 OK", body = "ok")

    private fun server(tunnelPort: Int? = null, handler: (RawRequest) -> RawReply) = RawHttpServer(tunnelPort, handler).also { open += it }

    private fun client(prompt: CredentialPrompt?, proxy: RawHttpServer? = null, login: BasicCredentials? = null, trustAll: Boolean = false) =
        HttpClientImpl(
            8, proxy?.asProxy, if (trustAll) TrustAllForTests else null, readTimeoutSeconds = 10,
            proxyUser = login?.user.orEmpty(), proxyPassword = login?.password.orEmpty(), auth = prompt?.let { HttpAuth(it) }, serverAuth = true,
        ).also { c -> open += Closeable { c.close() } }

    private fun HttpClientImpl.fetch(url: String): Pair<Int, String> =
        getResponse(url, null, null, null).getOrThrow().use { it.statusCode to it.inputStream.readBytes().toString(Charsets.UTF_8) }

    private fun noBasic(server: RawHttpServer) = assertFalse(
        server.requests.any { r -> r.headers.any { it.first.endsWith("authorization") && it.second.startsWith("Basic", true) } },
        "password sent as Basic to a Digest-only party",
    )

    @Test
    fun server_wrongThenRightPassword() {
        for (algorithm in listOf("MD5", "SHA-256")) {
            val v = Verifier(proxy = false, algorithm = algorithm)
            val srv = server { v.check(it) ?: ok }
            val prompt = ScriptedPrompt(wrong, right)
            assertEquals(200 to "ok", client(prompt).fetch(srv.url("/a%20b?x=1&y=%22")), algorithm)
            assertEquals(listOf(false, true), prompt.asked.map { it.second }, "prompts and their rejected flags")
            assertEquals("files", prompt.asked[0].first.realm, "realm not passed to the prompt")
            noBasic(srv)
        }
    }

    @Test
    fun server_cancelLeaves401_thatIsNotAnExpiredLink() {
        val v = Verifier(proxy = false)
        val srv = server { v.check(it) ?: ok }
        val prompt = ScriptedPrompt(null)
        val c = client(prompt)
        c.getResponse(srv.url(), null, null, null).getOrThrow().use {
            assertEquals(401, it.statusCode, "cancel should leave the 401")
            assertFalse(isLinkExpiredStatus(it.statusCode, it.getHeader("WWW-Authenticate")), "Digest 401 read as an expired link")
        }
        assertEquals(401, c.fetch(srv.url()).first, "cancelled download should keep failing")
        assertEquals(1, prompt.asked.size, "prompted again after cancel")
    }

    @Test
    fun server_nonAsciiUser() {
        val v = Verifier(proxy = false, user = "zoé\"x")
        val srv = server { v.check(it) ?: ok }
        assertEquals(200, client(ScriptedPrompt(BasicCredentials("zoé\"x", "right"))).fetch(srv.url()).first, "UTF-8 user name")
    }

    @Test
    fun server_staleNonce_retriedWithoutPrompt_butNotForever() {
        val v = Verifier(proxy = false, staleFirst = 2)
        val srv = server { v.check(it) ?: ok }
        val prompt = ScriptedPrompt(right)
        assertEquals(200, client(prompt).fetch(srv.url()).first, "stale nonce")
        assertEquals(1, prompt.asked.size, "a stale nonce is not a wrong password")

        val broken = Verifier(proxy = false, alwaysStale = true)
        val srv2 = server { broken.check(it) ?: ok }
        val prompt2 = ScriptedPrompt(right)
        assertEquals(401, client(prompt2).fetch(srv2.url()).first, "always stale")
        assertEquals(1, prompt2.asked.size, "prompted for an always stale nonce")
        assertEquals(4, srv2.requests.size, "one bare request, one answer, two stale retries")
    }

    @Test
    fun server_parallelSegments_onePrompt() {
        val v = Verifier(proxy = false)
        val srv = server { v.check(it) ?: ok }
        val prompt = ScriptedPrompt(right)
        val c = client(prompt)
        val pool = Executors.newFixedThreadPool(8)
        val results = (1..8).map { pool.submit<Int> { c.fetch(srv.url()).first } }.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(List(8) { 200 }, results, "every segment should get through")
        assertEquals(1, prompt.asked.size, "one dialog per scope, not per segment")
    }

    @Test
    fun server_sameNonceAgain_countRises() {
        val v = Verifier(proxy = false, oneNonce = true)
        val srv = server { v.check(it) ?: ok }
        val c = client(ScriptedPrompt(right))
        repeat(3) { assertEquals(200, c.fetch(srv.url()).first, "request $it") }
        assertEquals(6, srv.requests.size, "a reused count would have been refused as stale")
    }

    @Test
    fun redirectOnSameHost_answersForTheNewPath() {
        val v = Verifier(proxy = false)
        val srv = server { r -> v.check(r) ?: if (r.target == "/file") RawReply("302 Found", listOf("Location" to "/real?id=2")) else ok }
        val prompt = ScriptedPrompt(right)
        assertEquals(200 to "ok", client(prompt).fetch(srv.url()), "redirect inside the protected area")
        assertEquals(1, prompt.asked.size, "prompted again after a redirect")
    }

    @Test
    fun redirectToAnotherHost_loginStaysBehind() {
        val otherCheck = Verifier(proxy = false, user = "carol", password = "other")
        val other = server { otherCheck.check(it) ?: ok }
        val v = Verifier(proxy = false)
        val srv = server { r -> v.check(r) ?: RawReply("302 Found", listOf("Location" to other.url())) }
        val prompt = ScriptedPrompt(right, BasicCredentials("carol", "other"))
        assertEquals(200 to "ok", client(prompt).fetch(srv.url()), "both logins")
        assertEquals(setOf("carol"), otherCheck.offeredUsers, "other host was sent the first one's login")
        assertEquals(listOf(false, false), prompt.asked.map { it.second }, "the other host had not refused anything yet")
    }

    @Test
    fun proxy_plainHttp_configuredThenTyped() {
        val v = Verifier(proxy = true)
        val proxy = server { v.check(it) ?: ok }
        assertEquals(200, client(null, proxy, right).fetch("http://example.invalid/file?a=b").first, "Settings pair, no prompt available")
        assertEquals(407, client(null, proxy, wrong).fetch("http://example.invalid/file").first, "wrong pair stands")
        val prompt = ScriptedPrompt(right)
        assertEquals(200, client(prompt, proxy, wrong).fetch("http://example.invalid/file").first, "typed pair")
        assertEquals(listOf(true), prompt.asked.map { it.second }, "configured pair is tried before any prompt")
        noBasic(proxy)
    }

    @Test
    fun proxy_httpsTunnel_neverSeesBasic_andOriginSeesNoProxyLogin() {
        val origin = SelfSignedOrigin().also { open += it }
        val v = Verifier(proxy = true)
        val proxy = server(origin.port) { v.check(it) ?: if (it.method == "CONNECT") ok else RawReply("302 Found", listOf("Location" to "https://localhost:${origin.port}/x")) }
        assertEquals(200 to "secure", client(null, proxy, right, trustAll = true).fetch("https://localhost:${origin.port}/file"), "CONNECT")
        assertEquals(200 to "secure", client(null, proxy, right, trustAll = true).fetch("http://example.invalid/file"), "redirect into a tunnel")
        noBasic(proxy)
        assertTrue(origin.requests.none { "proxy-authorization" in it }, "website was sent the proxy login")
    }

    @Test
    fun proxyAndServerBothDigest_eachGetsItsOwn() {
        val p = Verifier(proxy = true, user = "bob", password = "proxypass", realm = "proxy", oneNonce = true)
        val s = Verifier(proxy = false, oneNonce = true)
        val proxy = server { p.check(it) ?: s.check(it) ?: ok }
        val c = client(ScriptedPrompt(right), proxy, BasicCredentials("bob", "proxypass"))
        repeat(2) { assertEquals(200 to "ok", c.fetch("http://example.invalid/file"), "request $it") }
        assertEquals(setOf("bob"), p.offeredUsers, "proxy logins")
        assertEquals(setOf("alice"), s.offeredUsers, "server logins")
        assertEquals(6, proxy.requests.size, "each party challenges once per request, with no stale round")
    }

    @Test
    fun basicProxy_askedFirst_thenSentAhead() {
        val origin = SelfSignedOrigin().also { open += it }
        val expected = "Basic " + java.util.Base64.getEncoder().encodeToString("alice:right".toByteArray())
        val proxy = server(origin.port) {
            if (it.header("Proxy-Authorization") == expected) ok
            else RawReply("407 Proxy Authentication Required", listOf("Proxy-Authenticate" to "Basic realm=\"p\"", "Connection" to "close"))
        }
        val c = client(null, proxy, right, trustAll = true)
        fun tunnels() = proxy.requests.map { it.header("Proxy-Authorization") != null }
        assertEquals(200, c.fetch("https://localhost:${origin.port}/file").first, "first tunnel")
        assertEquals(listOf(false, true), tunnels(), "password sent before the proxy asked")
        // Two at once need a second connection, whose CONNECT now carries the login straight away.
        val held = c.getResponse("https://localhost:${origin.port}/a", null, null, null).getOrThrow()
        assertEquals(200, c.fetch("https://localhost:${origin.port}/b").first, "second tunnel")
        held.close()
        assertEquals(listOf(false, true, true), tunnels(), "later tunnels should skip the extra round trip")
    }

    @Test
    fun digestAndBasicOffered_digestUsed_unusableDigestFallsBack() {
        fun offering(digest: String) = server { r ->
            if (r.header("Authorization") != null) ok
            else RawReply("401 Unauthorized", listOf("WWW-Authenticate" to "Basic realm=\"b\"", "WWW-Authenticate" to digest))
        }
        val both = offering("Digest realm=\"d\", nonce=\"n\", qop=\"auth\"")
        assertEquals(200, client(ScriptedPrompt(right)).fetch(both.url()).first, "both offered")
        noBasic(both)
        val unusable = offering("Digest realm=\"d\", nonce=\"n\", algorithm=SHA-512-256")
        assertEquals(200, client(ScriptedPrompt(right)).fetch(unusable.url()).first, "fallback")
        assertTrue(unusable.requests.last().header("Authorization")!!.startsWith("Basic "), "Basic should be used")

        val only = server { RawReply("401 Unauthorized", listOf("WWW-Authenticate" to "Digest realm=\"d\", nonce=\"n\", qop=\"auth-int\"")) }
        val prompt = ScriptedPrompt(right)
        assertEquals(401, client(prompt).fetch(only.url()).first, "nothing answerable")
        assertEquals(0, prompt.asked.size, "prompted for a login that cannot be sent")
    }
}

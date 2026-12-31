// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.network.http.impl

import okhttp3.*
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import xdm.core.CoreConfig
import xdm.core.network.http.*
import xdm.core.util.Gc
import xdm.core.util.Logger
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OkHttp-backed client.
 *
 * TLS certificate and hostname verification use the platform's checks plus the certificates the user
 * trusted ([CertExceptions], through the shared context [SharedTls]). A certificate refused on the way
 * goes to [onRefused], so the app can offer to trust it. Only a [certTrust] the app passes (the
 * desktop's explicit, off-by-default setting) replaces those checks.
 */
class HttpClientImpl @JvmOverloads constructor(
    poolSize: Int,
    proxy: Proxy? = null,
    /** Certificate checks of the app's own instead of the shared ones; null for the shared ones. */
    certTrust: CertTrust? = null,
    /** How long a read may wait for data before failing with a timeout, so a stalled server is retried. */
    readTimeoutSeconds: Int = CoreConfig.DEFAULT_READ_TIMEOUT_SECONDS,
    /** Credentials for an authenticating HTTP proxy; empty user means none are configured. */
    proxyUser: String = "",
    proxyPassword: String = "",
    /** Asks the user when a proxy (407) or, with [serverAuth], a server (401) wants credentials. */
    private val auth: HttpAuth? = null,
    /** Answer a server's 401 challenge; off for background fetches the user did not start. */
    serverAuth: Boolean = false,
    /** Resolves host names; tests pass a fixed address list. */
    dns: Dns = Dns.SYSTEM,
    /** A certificate was refused: the host and its leaf certificate's fingerprint ([CertExceptions]). */
    private val onRefused: ((host: String, fingerprint: String) -> Unit)? = null,
) : PoolingHttpClient {
    /** Set when the user cancels a credentials prompt: this client stops asking. */
    private val authCancelled = AtomicBoolean(false)

    /** The proxy's last challenge was answered with Basic: only then do tunnels send it before being asked. */
    private val proxyTakesBasic = AtomicBoolean(false)

    private val digestNonces = DigestNonceCounter()

    /**
     * Calls whose response is still open. OkHttp's dispatcher stops tracking a synchronous call once
     * `execute()` returns the headers, so `cancelAll()` cannot abort a thread blocked reading the body;
     * [close] cancels these instead.
     */
    private val openCalls: MutableSet<Call> = ConcurrentHashMap.newKeySet()

    private val dispatcher: Dispatcher = Dispatcher().apply {
        maxRequests = poolSize
        maxRequestsPerHost = poolSize
    }

    private val connectionPool: ConnectionPool = ConnectionPool(poolSize, 5, TimeUnit.SECONDS)

    /**
     * fastFallback (Happy Eyeballs, RFC 8305): a connect starts on the next resolved address every 250 ms
     * until one succeeds, IPv6 and IPv4 interleaved. So one dead address of a CDN host (seen with
     * desktop.githubusercontent.com) costs 250 ms instead of failing every retry, and a call fails only
     * once all addresses did. It does not depend on retryOnConnectionFailure, which stays off: XDM retries.
     */
    private val client: OkHttpClient =
        OkHttpClient.Builder().dispatcher(dispatcher).connectionPool(connectionPool)
            .proxy(proxy)
            .dns(dns)
            .fastFallback(true)
            .protocols(listOf(Protocol.HTTP_1_1))
            .addNetworkInterceptor(ProxyLoginStaysOutside)
            .addNetworkInterceptor(DigestHeaders(digestNonces))
            .addNetworkInterceptor(HostFirst)
            .connectTimeout(30, TimeUnit.SECONDS).readTimeout(readTimeoutSeconds.toLong(), TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .apply { if (certTrust != null) ownTrust(this, certTrust) else sharedTls(this) }
            .apply { if (proxy != null) proxyAuthentication(this, proxy, proxyUser, proxyPassword) }
            .apply { if (serverAuth && auth != null) serverAuthentication(this, auth) }
            .build()

    /** The process-wide TLS context ([SharedTls]) instead of OkHttp's own per client. */
    private fun sharedTls(builder: OkHttpClient.Builder) {
        val tls = SharedTls.instance ?: return
        builder.sslSocketFactory(tls.socketFactory, tls.trustManager)
            .hostnameVerifier(tls.hostnameVerifier(onRefused))
    }

    private fun ownTrust(builder: OkHttpClient.Builder, trust: CertTrust) {
        Logger.info("XDM", "TLS certificate checks replaced by the app (${trust.javaClass.simpleName})")
        builder.sslSocketFactory(trust.socketFactory, trust.trustManager)
            .hostnameVerifier(trust.hostnameVerifier)
    }

    /**
     * OkHttp does not consult [java.net.Authenticator] for proxies, so answer the proxy's 407 here:
     * first with the credentials from the config, then, each time the proxy refuses what was sent,
     * with what the user enters through [auth]. Without [auth] the configured pair is offered once.
     *
     * NTLM (see [ntlmStep]), Digest (see [digestStep]) and Basic are answered, in that order of preference;
     * Kerberos is not. Basic only goes to a proxy that offers it, as it shows the password. SOCKS
     * authentication does not come through here at all: the JDK socket layer asks the default
     * authenticator itself.
     */
    private fun proxyAuthentication(builder: OkHttpClient.Builder, proxy: Proxy, user: String, password: String) {
        val address = proxy.address() as? InetSocketAddress ?: return
        val configured = if (user.isNotEmpty()) BasicCredentials(user, password) else null
        val scope = AuthScope(proxy = true, host = address.hostString, port = address.port, realm = null)
        fun credentials(sent: BasicCredentials?, scope: AuthScope): BasicCredentials? =
            if (auth != null) auth.onChallenge(scope, sent, authCancelled, configured) else configured?.takeIf { sent == null }

        builder.proxyAuthenticator { _, response ->
            val preemptive = response.header("Proxy-Authenticate").equals(PREEMPTIVE_CHALLENGE, ignoreCase = true)
            // Nobody has asked yet; the CONNECT goes out without a login and the proxy says what it takes.
            if (preemptive && !proxyTakesBasic.get()) return@proxyAuthenticator null
            ntlmChallenge(response, "Proxy-Authenticate")?.let { challenge ->
                proxyTakesBasic.set(false)
                return@proxyAuthenticator ntlmStep(response, challenge, "Proxy-Authorization") { sent ->
                    credentials(sent, scope.withNtlm())
                }
            }
            digestChallenge(response)?.let { challenge ->
                proxyTakesBasic.set(false)
                return@proxyAuthenticator digestStep(response, challenge, scope) { sent -> credentials(sent, scope) }
            }
            if (!preemptive && basicChallenge(response) == null) return@proxyAuthenticator null
            proxyTakesBasic.set(true)
            val sent = decodeBasic(response.request.header("Proxy-Authorization"))
            val next = credentials(sent, scope)
            // [HttpAuth] hands back the refused pair only if the user typed it again, so that is a
            // retry, not a loop; without it, the configured pair is only ever offered once.
            if (next == null) return@proxyAuthenticator null
            Logger.info("XDM", "Authenticating to proxy ${scope.host}:${scope.port} as ${next.user}")
            response.request.newBuilder().tag(ProxyDigest::class.java, null)
                .header("Proxy-Authorization", encodeBasic(next)).build()
        }
    }

    /**
     * Answers a server's 401 with credentials from [auth], asking the user again each time the server
     * refuses them: NTLM (or Negotiate, answered with NTLM) when offered, else Digest, else Basic. A
     * challenge offering none of them (Bearer) cannot be met with a user name and password, so the 401 stands.
     */
    private fun serverAuthentication(builder: OkHttpClient.Builder, auth: HttpAuth) {
        builder.authenticator { _, response ->
            val url = response.request.url
            ntlmChallenge(response, "WWW-Authenticate")?.let { challenge ->
                val scope = AuthScope(proxy = false, host = url.host, port = url.port, realm = null).withNtlm()
                return@authenticator ntlmStep(response, challenge, "Authorization") { sent ->
                    auth.onChallenge(scope, sent, authCancelled)
                }
            }
            digestChallenge(response)?.let { challenge ->
                val scope = AuthScope(proxy = false, host = url.host, port = url.port, realm = challenge.realm)
                return@authenticator digestStep(response, challenge, scope) { sent -> auth.onChallenge(scope, sent, authCancelled) }
            }
            val basic = basicChallenge(response) ?: return@authenticator null
            val scope = AuthScope(proxy = false, host = url.host, port = url.port, realm = basic.realm)
            val sent = decodeBasic(response.request.header("Authorization"))
            val next = auth.onChallenge(scope, sent, authCancelled) ?: return@authenticator null
            Logger.info("XDM", "Authenticating to ${url.host} as ${next.user}")
            response.request.newBuilder().tag(ServerDigest::class.java, null)
                .header("Authorization", encodeBasic(next)).build()
        }
    }

    /**
     * The request to answer a Digest [challenge] with, or null to let the 401 / 407 stand. It only carries what
     * to answer with, as a tag: [DigestHeaders] writes the header each time the request goes out, since it is
     * only good for one path and one use. A CONNECT does not pass there, so it gets its header here.
     *
     * A challenge marked stale refused the nonce, not the credentials, which are sent again a few times
     * without asking. The tag outlives a redirect, so an attempt counts only for the [scope] it was made for.
     */
    private fun digestStep(
        response: Response,
        challenge: DigestChallenge,
        scope: AuthScope,
        credentials: (sent: BasicCredentials?) -> BasicCredentials?,
    ): Request? {
        val request = response.request
        val tagged = if (scope.proxy) request.tag(ProxyDigest::class.java)?.attempt else request.tag(ServerDigest::class.java)?.attempt
        val attempt = tagged?.takeIf { it.scope == scope }
        val next = if (attempt != null && challenge.stale) {
            if (attempt.staleRetries >= DIGEST_STALE_RETRIES) return null
            DigestAttempt(challenge, attempt.credentials, scope, attempt.staleRetries + 1)
        } else {
            val login = credentials(attempt?.credentials) ?: return null
            Logger.info("XDM", "Digest authentication to ${if (scope.proxy) "proxy " else ""}${scope.host} as ${login.user}")
            DigestAttempt(challenge, login, scope, 0)
        }
        if (!Digest.canSend(next.credentials.user)) return null
        val builder = request.newBuilder()
        if (scope.proxy) builder.tag(ProxyDigest::class.java, ProxyDigest(next)) else builder.tag(ServerDigest::class.java, ServerDigest(next))
        if (request.method == "CONNECT") {
            val host = request.url.host
            val target = (if (':' in host) "[$host]" else host) + ":" + request.url.port
            builder.headers(request.headers.withLogin("Proxy-Authorization", next.header("CONNECT", target, digestNonces)))
        }
        return builder.build()
    }

    /**
     * One step of the NTLM handshake for a 401 / 407 carrying [challenge], or null to let it stand.
     *
     * NTLM authenticates a connection (Type1, Type2, Type3 on one socket), but OkHttp sends a retry
     * on whichever pooled connection is idle. So each step is decided from the challenge and the
     * [NtlmAttempt] tagged on the request that drew it (one per proxy and per server): a Type2 is answered with a Type3; a bare
     * challenge after a Type1 or Type3 restarts the handshake once with the same credentials (it may
     * have crossed connections), and after that counts as a refusal, which asks [credentials] again
     * with the refused pair.
     */
    private fun ntlmStep(
        response: Response,
        challenge: NtlmChallenge,
        header: String,
        credentials: (sent: BasicCredentials?) -> BasicCredentials?,
    ): Request? {
        // The proxy's and the server's handshakes are tracked apart: a request can carry both, and
        // mistaking one for the other would answer a server with the proxy's credentials.
        val proxy = header == "Proxy-Authorization"
        val url = response.request.url
        // Tags outlive a redirect: a handshake with another host says nothing about this one, and
        // restarting it here would hand this host the other one's login.
        val attempt = if (proxy) response.request.tag(ProxyNtlm::class.java)?.attempt
        else response.request.tag(ServerNtlm::class.java)?.takeIf { it.host == url.host && it.port == url.port }?.attempt
        val type2 = challenge.token?.let { Ntlm.parseType2(it) }
        if (type2 != null && attempt != null && !attempt.sentType3) {
            val (domain, user) = Ntlm.splitUser(attempt.credentials.user)
            val type3 = Ntlm.type3(type2, user, domain, attempt.credentials.password)
            return ntlmRequest(response, header, challenge.scheme, type3, NtlmAttempt(attempt.credentials, true, attempt.restarts))
        }
        if (attempt != null && attempt.restarts < NTLM_RESTARTS) {
            val restart = NtlmAttempt(attempt.credentials, false, attempt.restarts + 1)
            return ntlmRequest(response, header, challenge.scheme, Ntlm.type1(), restart)
        }
        val next = credentials(attempt?.credentials) ?: return null
        val target = if (proxy) "proxy" else response.request.url.host
        Logger.info("XDM", "NTLM authentication to $target as ${next.user}")
        return ntlmRequest(response, header, challenge.scheme, Ntlm.type1(), NtlmAttempt(next, false, 0))
    }

    private fun ntlmRequest(response: Response, header: String, scheme: String, message: ByteArray, attempt: NtlmAttempt) =
        response.request.newBuilder()
            .header(header, scheme + " " + message.toByteString().base64())
            .apply {
                if (header == "Proxy-Authorization") tag(ProxyNtlm::class.java, ProxyNtlm(attempt))
                else tag(ServerNtlm::class.java, ServerNtlm(attempt, response.request.url.host, response.request.url.port))
            }
            .build()

    override fun close() {
        openCalls.forEach { it.cancel() }
        openCalls.clear()
        client.dispatcher.cancelAll()
        connectionPool.evictAll()
        // The dispatcher's executor is deliberately left alone: every request goes through
        // `call.execute()` (synchronous), which never uses it, so touching `executorService` here
        // only forced the thread pool to be created just to shut it down again — once per download.
        Thread {
            Logger.info("XDM", "Trying connection pool clean up..")
            client.cache?.close()
            Logger.info("XDM", "Connection pool clean up.. triggering GC")
            Gc.collect()
        }.apply { isDaemon = true }.start()
    }

    override fun getResponse(url: String, headers: HeaderMap?, cookie: String?, range: Range?): Result<HttpResponse> {
        val requestBuilder = Request.Builder().url(url).get()
        val cookies: MutableSet<String> = LinkedHashSet()

        headers?.forEach { (name, value) ->
            if (name.equals("Host", ignoreCase = true)) {
                // OkHttp keeps a caller's `Host` as it is; a saved one (e.g. from a browser that reports it)
                // may name another host than [url] and gets the request refused. OkHttp derives it from the URL.
                return@forEach
            }
            if (name.lowercase() == "cookie" && value.isNotEmpty()) {
                cookies.add(value.first())
            } else {
                for (headerValue in value) {
                    requestBuilder.addHeader(name, headerValue)
                }
            }
        }

        if (range != null) {
            val end = range.end ?: 0
            if (end <= 0) {
                requestBuilder.addHeader("Range", String.format("bytes=%d-", range.start))
            } else {
                requestBuilder.addHeader(
                    "Range", String.format("bytes=%d-%d", range.start, range.end)
                )
            }
        }

        cookie?.let { cookies.add(it) }
        if (cookies.isNotEmpty()) {
            requestBuilder.addHeader("Cookie", cookies.joinToString("; "))
        }

        return kotlin.runCatching {
            val request = requestBuilder.build()
            val call = client.newCall(request)
            openCalls.add(call)
            val response = try {
                call.execute()
            } catch (e: Throwable) {
                openCalls.remove(call)
                untrustedCertificate(e)?.let { refused ->
                    onRefused?.invoke(refused.host ?: request.url.host.lowercase(), refused.fingerprint)
                }
                throw e
            }
            val body = response.body
            val inputStreamBody = body.byteStream()

            val finalUrl = response.request.url.toUri().toASCIIString()
            val redirected = response.priorResponse?.isRedirect ?: false

            // Only answers that are not data: a segmented download makes thousands of requests.
            // Set-Cookie values are session credentials; log that they came, not what they are.
            if (response.code !in 200..299) {
                Logger.info("HTTP ${response.code} ${request.url.host}\n" + response.headers.joinToString("\n") { (name, value) ->
                    if (name.equals("Set-Cookie", ignoreCase = true)) "$name: <redacted>" else "$name: $value"
                } + "\n" + describeSentRequest(response.networkResponse?.request ?: response.request))
            }

            HttpResponseImpl(
                contentDisposition = response.headers.get("Content-Disposition"),
                statusCode = response.code,
                statusMessage = response.message,
                contentLength = if (body.contentLength() > 0) body.contentLength() else null,
                contentType = body.contentType()?.let { "${it.type}/${it.subtype}" }
                    ?: response.header("Content-Type"),
                lastModifiedMillis = response.headers.getDate("Last-Modified")?.time,
                inputStream = inputStreamBody,
                isRedirected = redirected,
                finalUrl = finalUrl,
                closeCallback = {
                    try {
                        inputStreamBody.close()
                    } catch (ex: Exception) {// Swallow error
                    }
                    try {
                        body.close()
                    } catch (ex: Exception) {// Swallow error
                    }
                    try {
                        response.close()
                    } catch (ex: Exception) {// Swallow error
                    }
                    openCalls.remove(call)
                },
                headerCallback = {
                    response.header(
                        it
                    )
                },
                cancelCallback = { call.cancel() })
        }
    }

    private companion object {
        /** The challenge OkHttp puts on the fake 407 it uses to ask for preemptive tunnel credentials. */
        const val PREEMPTIVE_CHALLENGE = "OkHttp-Preemptive"

        /** Handshakes restarted with the same credentials before a bare NTLM challenge counts as a refusal. */
        const val NTLM_RESTARTS = 1

        /** Times in a row the same credentials are sent again because the server found the nonce too old. */
        const val DIGEST_STALE_RETRIES = 2
    }
}

/** What an NTLM request carried, so the next challenge can tell a Type2 reply from a refusal. */
private class NtlmAttempt(val credentials: BasicCredentials, val sentType3: Boolean, val restarts: Int)

/** Request tags: the proxy's handshake and the server's, kept apart. */
private class ProxyNtlm(val attempt: NtlmAttempt)
private class ServerNtlm(val attempt: NtlmAttempt, val host: String, val port: Int)

/** What a request answers a Digest [challenge] with. */
private class DigestAttempt(
    val challenge: DigestChallenge, val credentials: BasicCredentials, val scope: AuthScope, val staleRetries: Int,
) {
    fun header(method: String, uri: String, nonces: DigestNonceCounter) =
        Digest.authorization(challenge, credentials, method, uri, nonces.next(challenge.nonce))
}

/** Request tags: the answer for the proxy and the one for the server, kept apart. */
private class ProxyDigest(val attempt: DigestAttempt)
private class ServerDigest(val attempt: DigestAttempt)

/**
 * Writes the Digest headers of a request tagged by the authenticators, on every send: a redirect changes the
 * path, and a request sent again for the other party's challenge may not repeat a nonce count. The server's
 * goes only to the host it was made for; the proxy's not into the tunnel of an HTTPS request.
 */
private class DigestHeaders(private val nonces: DigestNonceCounter) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val proxy = request.tag(ProxyDigest::class.java)?.attempt?.takeIf { !request.isHttps }
        val server = request.tag(ServerDigest::class.java)?.attempt?.takeIf { it.scope.host == url.host && it.scope.port == url.port }
        if (proxy == null && server == null) return chain.proceed(request)
        val uri = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        var headers = request.headers
        if (proxy != null) headers = headers.withLogin("Proxy-Authorization", proxy.header(request.method, uri, nonces))
        if (server != null) headers = headers.withLogin("Authorization", server.header(request.method, uri, nonces))
        return chain.proceed(request.newBuilder().headers(headers).build())
    }
}

/** These headers with [name] set to [value], which may hold a non-ASCII user name. */
private fun Headers.withLogin(name: String, value: String): Headers = newBuilder().removeAll(name).addUnsafeNonAscii(name, value).build()

/** The Digest challenge in [response] that can be answered, if any. */
private fun digestChallenge(response: Response): DigestChallenge? =
    Digest.choose(response.challenges().filter { it.scheme.equals("Digest", ignoreCase = true) }.map { it.authParams })

private fun basicChallenge(response: Response): Challenge? =
    response.challenges().firstOrNull { it.scheme.equals("Basic", ignoreCase = true) }

/** An `NTLM` or `Negotiate` challenge, with its token (a Type2) or null for a bare one. */
private class NtlmChallenge(val scheme: String, val token: ByteArray?)

/**
 * The NTLM challenge in [response]'s [header], preferring `NTLM` over `Negotiate` (answered with raw
 * NTLM tokens, which Windows' Negotiate package accepts). Null when neither is offered, or when a
 * Negotiate token is not NTLM (a Kerberos reply).
 */
private fun ntlmChallenge(response: Response, header: String): NtlmChallenge? {
    val entries = response.headers(header).flatMap { it.split(',') }.map { it.trim() }
    fun find(scheme: String) = entries.firstOrNull { it.equals(scheme, ignoreCase = true) || it.startsWith("$scheme ", ignoreCase = true) }
    val entry = find("NTLM") ?: find("Negotiate") ?: return null
    val space = entry.indexOf(' ')
    if (space < 0) return NtlmChallenge(entry, null)
    val token = entry.substring(space + 1).trim().decodeBase64()?.toByteArray()
        ?.takeIf { Ntlm.isNtlmMessage(it) } ?: return null
    return NtlmChallenge(entry.substring(0, space), token)
}

private fun encodeBasic(c: BasicCredentials): String = Credentials.basic(c.user, c.password, Charsets.UTF_8)

/** The pair inside a `Basic` authorization header, or null for none or another scheme (Bearer). */
private fun decodeBasic(header: String?): BasicCredentials? {
    if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return null
    val decoded = header.substring(6).trim().decodeBase64()?.utf8() ?: return null
    val colon = decoded.indexOf(':')
    if (colon < 0) return null
    return BasicCredentials(decoded.substring(0, colon), decoded.substring(colon + 1))
}

/**
 * Keeps the proxy's login out of HTTPS requests, which go through the proxy's tunnel to the server: OkHttp
 * copies `Proxy-Authorization` along when a plain HTTP request is redirected to HTTPS. The CONNECT that
 * opens the tunnel does not come through here and keeps its own.
 */
internal object ProxyLoginStaysOutside : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.isHttps || request.header("Proxy-Authorization") == null) return chain.proceed(request)
        return chain.proceed(request.newBuilder().removeHeader("Proxy-Authorization").build())
    }
}

/**
 * Writes `Host` as the first header after the request line, as browsers and curl do. OkHttp adds it after
 * the caller's headers, and some servers refuse such a request: a CDN answered 410 to every segment of a
 * stream the browser was playing, and 206 to the same request with `Host` moved to the top. A network
 * interceptor, so it sees the `Host` OkHttp added and runs again on each redirect hop (another host gets
 * its own `Host`). Everything else keeps its order.
 */
internal object HostFirst : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val headers = request.headers
        val index = (0 until headers.size).firstOrNull { headers.name(it).equals("Host", ignoreCase = true) }
        if (index == null || index == 0) return chain.proceed(request)
        // Copied as they are: they passed OkHttp's checks when they were set.
        val reordered = Headers.Builder().addUnsafeNonAscii(headers.name(index), headers.value(index))
        for (i in 0 until headers.size) if (i != index) reordered.addUnsafeNonAscii(headers.name(i), headers.value(i))
        return chain.proceed(request.newBuilder().headers(reordered.build()).build())
    }
}

/** Headers whose values are logged as sent: they say what was asked for and who asked, and carry no credentials. */
private val LOGGED_HEADER_VALUES = listOf("Range", "User-Agent")

/**
 * The request a non-2xx answer was given to, as it went out (after OkHttp added its own headers): the method,
 * the [LOGGED_HEADER_VALUES] values, and only the names of the other headers. Values such as Cookie,
 * Authorization, Referer or a signed URL can carry the user's login, so they stay out of the log.
 */
internal fun describeSentRequest(request: Request): String {
    val shown = LOGGED_HEADER_VALUES.joinToString(", ") { name -> "$name: ${request.header(name) ?: "<none>"}" }
    val others = request.headers.names()
        .filter { name -> LOGGED_HEADER_VALUES.none { it.equals(name, ignoreCase = true) } }
        .sortedBy { it.lowercase() }
    return "Sent ${request.method}, $shown, other headers: ${others.joinToString(", ").ifEmpty { "<none>" }}"
}

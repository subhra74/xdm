// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/** A request as it came over the wire: header names in lower case, values as sent. */
class RawRequest(val method: String, val target: String, val headers: List<Pair<String, String>>) {
    fun header(name: String) = headers.firstOrNull { it.first == name.lowercase() }?.second
}

/** An empty-bodied answer unless [body] is given; [headers] are written as they are. */
class RawReply(val status: String, val headers: List<Pair<String, String>> = emptyList(), val body: String = "")

/**
 * A keep-alive HTTP/1.1 server or proxy that answers with [handler] and records every request. A 200 to a
 * CONNECT opens a tunnel to [tunnelPort], whatever host was asked for.
 */
class RawHttpServer(private val tunnelPort: Int? = null, private val handler: (RawRequest) -> RawReply) : Closeable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port get() = socket.localPort
    val requests: MutableList<RawRequest> = CopyOnWriteArrayList()
    val asProxy get() = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val s = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { s.use { serve(it) } } }
            }
        }
    }

    fun url(path: String = "/file") = "http://127.0.0.1:$port$path"

    override fun close() = socket.close()

    private fun serve(s: Socket) {
        s.soTimeout = 15_000
        val input = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        while (true) {
            val request = read(input) ?: return
            requests += request
            val reply = handler(request)
            if (request.method == "CONNECT" && reply.status.startsWith("200")) {
                out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                out.flush()
                return tunnel(s, input, out)
            }
            val body = reply.body.toByteArray()
            val head = listOf("HTTP/1.1 ${reply.status}") + reply.headers.map { "${it.first}: ${it.second}" } + "Content-Length: ${body.size}"
            out.write((head.joinToString("\r\n") + "\r\n\r\n").toByteArray())
            out.write(body)
            out.flush()
        }
    }

    private fun tunnel(client: Socket, input: InputStream, out: OutputStream) {
        Socket(InetAddress.getByName("127.0.0.1"), tunnelPort!!).use { target ->
            thread(isDaemon = true) { runCatching { input.copyTo(target.getOutputStream()) }; runCatching { target.shutdownOutput() } }
            runCatching { target.getInputStream().copyTo(out) }
            runCatching { client.shutdownOutput() }
        }
    }

    private fun read(input: InputStream): RawRequest? {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            bytes.write(c)
            if (c == '\n'.code && bytes.toString("ISO-8859-1").endsWith("\r\n\r\n")) break
        }
        val lines = bytes.toString("UTF-8").trimEnd().split("\r\n")
        val (method, target) = lines[0].split(' ')
        return RawRequest(method, target, lines.drop(1).map { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() })
    }
}

/** An HTTPS origin on 127.0.0.1 with a throwaway certificate, answering "secure" and recording request headers. */
class SelfSignedOrigin : Closeable {
    val requests: MutableList<Map<String, List<String>>> = CopyOnWriteArrayList()
    private val executor = Executors.newCachedThreadPool()
    private val server: HttpsServer
    val port get() = server.address.port

    init {
        val store = File.createTempFile("xdm-origin", ".p12").apply { delete() }
        val password = "changeit".toCharArray()
        val keys = try {
            val p = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "t", "-keyalg", "RSA",
                "-keysize", "2048", "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12",
                "-keystore", store.path, "-storepass", "changeit", "-keypass", "changeit",
            ).redirectErrorStream(true).start()
            p.inputStream.readBytes()
            check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "keytool failed" }
            KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password) } }
        } finally {
            store.delete()
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val ssl = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(ssl)
            createContext("/") { ex ->
                requests += ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() }
                ex.sendResponseHeaders(200, 6)
                ex.responseBody.use { it.write("secure".toByteArray()) }
            }
            executor = this@SelfSignedOrigin.executor
            start()
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

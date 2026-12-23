package xdm.integration


import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

const val CRLF = "\r\n"

class RequestContext(
    head: HttpParser.RequestHead,
    private val body: BoundedInputStream,
    /** The body's length from `Content-Length`; 0 when there is none. */
    val contentLength: Long,
    private val socket: Socket,
) {
    val requestMethod: String = head.method
    val requestPath: String = head.path
    val requestHeaders: Map<String, List<String>> = head.headers

    /**
     * The body as a stream read straight off the connection, or null when there is none. Read the
     * body either this way or through [requestBody], not both.
     */
    val requestBodyStream: InputStream? get() = body.takeIf { contentLength > 0 }

    /** The whole body, read on first use into an array of exactly its size; null when there is none. */
    val requestBody: ByteArray? by lazy { requestBodyStream?.readNBytes(contentLength.toInt()) }

    /**
     * Whether the socket stays open for another request. Initialised from the request's HTTP
     * version and `Connection` header, but the handler may force it to `false` to make the response
     * the last one on this connection (and so end the thread serving it).
     */
    var keepAlive: Boolean = head.keepAlive

    /** Drops whatever of the body the handler did not read, so the next request can be parsed. */
    fun discardRemainingBody() = body.discardRemaining()

    var responseBody: ByteArray? = null

    /** Insertion-ordered, so headers go out in the order they were added. */
    private val responseHeaders: MutableMap<String, MutableList<String>> = LinkedHashMap()

    var statusCode: Int = 200

    var statusMessage = "OK"

    /**
     * Writes an HTTP/1.1 response: one `Name: value` line per header value, then `Content-Length`
     * (always, 0 without a body) and a `Connection` header that matches whether the server keeps the
     * socket open for another request ([keepAlive]).
     */
    fun sendResponse() {
        val io = sendHead((responseBody?.size ?: 0).toLong())
        responseBody?.let { io.write(it, 0, it.size) }
        io.flush()
    }

    /**
     * Writes the response's head, announcing a body of [contentLength] bytes, and returns the stream for the caller to
     * write that body to: for one too long, or not there yet, to be a [responseBody].
     */
    fun sendHead(contentLength: Long): OutputStream {
        val lines = mutableListOf("HTTP/1.1 $statusCode $statusMessage")
        responseHeaders
            .filterKeys { !it.equals("Content-Length", ignoreCase = true) && !it.equals("Connection", ignoreCase = true) }
            .forEach { (name, values) -> values.forEach { lines += "$name: $it" } }
        lines += "Content-Length: $contentLength"
        lines += "Connection: ${if (keepAlive) "keep-alive" else "close"}"

        val io = socket.getOutputStream()
        io.write((lines.joinToString(CRLF) + CRLF + CRLF).toByteArray(StandardCharsets.UTF_8))
        return io
    }

    /**
     * Sleeps for [ms] while the client waits for the rest of a response; false as soon as it has hung up. Only for the
     * last response on a connection: anything the client sends meanwhile is dropped.
     */
    fun clientWaits(ms: Int): Boolean {
        val deadline = System.nanoTime() + ms * 1_000_000L
        while (true) {
            val left = ((deadline - System.nanoTime()) / 1_000_000).toInt()
            if (left <= 0) return true
            socket.soTimeout = left
            try {
                if (socket.getInputStream().read() == -1) return false
            } catch (_: SocketTimeoutException) {
                return true
            }
        }
    }

    /** Cuts the connection, also under a thread that is writing the response. */
    fun closeConnection() = socket.close()

    fun getRequestHeader(name: String): String? =
        requestHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun addResponseHeader(name: String, value: String) {
        val values = responseHeaders.getOrDefault(name, ArrayList())
        values.add(value)
        responseHeaders[name] = values
    }
}

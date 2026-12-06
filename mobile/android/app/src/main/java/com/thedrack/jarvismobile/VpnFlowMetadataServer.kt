package com.thedrack.jarvismobile

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Read-only loopback HTTP bridge owned by JarvisVpnService.
 *
 * It has no AccessibilityService dependency and exposes only health and bounded
 * network metadata routes. Every request requires the local pairing bearer token.
 */
internal class VpnFlowMetadataServer(
    private val port: Int = DEFAULT_PORT,
    private val authorizer: (String?) -> Boolean,
    private val snapshotProvider: () -> JSONObject
) : Closeable {
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    private val clients = ThreadPoolExecutor(
        1,
        2,
        30,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(8)
    ) { runnable ->
        Thread(runnable, "jarvis-vpn-flow-client").apply { isDaemon = true }
    }

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    val boundAddress: String?
        get() = serverSocket?.inetAddress?.hostAddress

    @Synchronized
    fun start() {
        if (serverSocket?.isClosed == false) return
        require(port in 0..65535) { "VPN metadata port is invalid" }
        val socket = ServerSocket()
        socket.reuseAddress = false
        socket.bind(
            InetSocketAddress(InetAddress.getByName(LOOPBACK), port),
            BACKLOG
        )
        serverSocket = socket
        acceptThread = Thread({ acceptLoop(socket) }, "jarvis-vpn-flow-listener").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                if (socket.isClosed) break
                continue
            }
            try {
                clients.execute { handleClient(client) }
            } catch (_: RuntimeException) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = CLIENT_TIMEOUT_MS
            val output = BufferedOutputStream(client.getOutputStream())
            try {
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readLine(input, MAX_REQUEST_LINE)
                    ?: throw IllegalArgumentException("empty_request")
                val parts = requestLine.split(" ")
                if (parts.size != 3 || parts[2] != "HTTP/1.1") {
                    respond(output, 400, JSONObject().put("error", "bad_request"))
                    return
                }
                val headers = mutableMapOf<String, String>()
                var headerCount = 0
                while (true) {
                    val line = readLine(input, MAX_HEADER_LINE)
                        ?: throw IllegalArgumentException("incomplete_headers")
                    if (line.isEmpty()) break
                    headerCount += 1
                    if (headerCount > MAX_HEADERS) {
                        throw IllegalArgumentException("too_many_headers")
                    }
                    val separator = line.indexOf(':')
                    if (separator > 0) {
                        headers[line.substring(0, separator).trim().lowercase(Locale.ROOT)] =
                            line.substring(separator + 1).trim()
                    }
                }
                if (!runCatching { authorizer(headers["authorization"]) }.getOrDefault(false)) {
                    respond(output, 401, JSONObject().put("error", "unauthorized"))
                    return
                }
                val contentLength = headers["content-length"]
                if (
                    headers.containsKey("transfer-encoding") ||
                    (contentLength != null && contentLength.toIntOrNull() != 0)
                ) {
                    respond(output, 400, JSONObject().put("error", "request_body_not_supported"))
                    return
                }
                if (parts[0] != "GET") {
                    respond(output, 405, JSONObject().put("error", "method_not_allowed"))
                    return
                }
                val payload = when (parts[1]) {
                    "/healthz" -> JSONObject()
                        .put("status", "ready")
                        .put("service", "jarvis-vpn-flow")
                    "/v1/network/flows" -> runCatching { snapshotProvider() }
                        .getOrElse {
                            respond(output, 503, JSONObject().put("error", "snapshot_unavailable"))
                            return
                        }
                    else -> {
                        respond(output, 404, JSONObject().put("error", "not_found"))
                        return
                    }
                }
                respond(output, 200, payload)
            } catch (_: IllegalArgumentException) {
                respond(output, 400, JSONObject().put("error", "invalid_request"))
            } catch (_: Exception) {
                respond(output, 500, JSONObject().put("error", "internal_error"))
            }
        }
    }

    private fun readLine(input: BufferedInputStream, limit: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (bytes.size() == 0) return null
                throw IllegalArgumentException("incomplete_line")
            }
            if (value == '\n'.code) {
                val line = bytes.toByteArray()
                val length = if (line.lastOrNull() == '\r'.code.toByte()) line.size - 1 else line.size
                return String(line, 0, length, StandardCharsets.US_ASCII)
            }
            if (bytes.size() >= limit) throw IllegalArgumentException("line_too_long")
            bytes.write(value)
        }
    }

    private fun respond(output: BufferedOutputStream, status: Int, payload: JSONObject) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            503 -> "Service Unavailable"
            else -> "Internal Server Error"
        }
        val body = payload.toString().toByteArray(StandardCharsets.UTF_8)
        val headers = (
            "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)
        output.write(headers)
        output.write(body)
        output.flush()
    }

    @Synchronized
    override fun close() {
        val socket = serverSocket ?: return
        serverSocket = null
        runCatching { socket.close() }
        acceptThread?.interrupt()
        acceptThread = null
        clients.shutdownNow()
    }

    companion object {
        const val DEFAULT_PORT = 18767
        private const val LOOPBACK = "127.0.0.1"
        private const val BACKLOG = 8
        private const val CLIENT_TIMEOUT_MS = 5_000
        private const val MAX_REQUEST_LINE = 4_096
        private const val MAX_HEADER_LINE = 8_192
        private const val MAX_HEADERS = 32
    }
}

package tw.kevinzhang.moneylook.server.net

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors

/**
 * The single way out for extension traffic, both `sdk.http` and Chrome. It resolves every request
 * itself and connects to the address it checked, so redirects and DNS rebinding cannot reach the
 * loopback, home-network or tailnet addresses that [policy] rejects. TLS stays end to end.
 */
class EgressProxy(private val policy: AddressPolicy) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "egress-proxy").apply { isDaemon = true } }

    val port: Int get() = server.localPort

    fun start(): EgressProxy = apply {
        workers.execute {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                workers.execute { runCatching { client.use(::serve) } }
            }
        }
    }

    override fun close() {
        server.close()
        workers.shutdownNow()
    }

    private fun serve(client: Socket) {
        client.soTimeout = IDLE_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val requestLine = readLine(input) ?: return
        val headers = readHeaders(input)
        val parts = requestLine.split(' ')
        if (parts.size != 3) return reply(output, "400 Bad Request")
        val (method, target, version) = parts
        val tunnel = method.equals("CONNECT", ignoreCase = true)
        val uri = runCatching { URI(if (tunnel) "tcp://$target" else target) }.getOrNull()
        val host = uri?.host?.removeSurrounding("[", "]")
        if (host == null || (!tunnel && !uri.scheme.equals("http", ignoreCase = true))) {
            return reply(output, "400 Bad Request")
        }
        val port = if (uri.port != -1) uri.port else 80
        val length = headers.value("content-length")?.toLongOrNull() ?: 0L
        // A chunked body would need parsing to know where this request ends; neither client sends one.
        if (!tunnel && (headers.value("transfer-encoding") != null || length < 0)) {
            return reply(output, "411 Length Required")
        }
        val upstream = connect(host, port) ?: return reply(output, "403 Forbidden")
        upstream.use {
            upstream.soTimeout = IDLE_TIMEOUT_MS
            if (tunnel) tunnel(input, output, upstream) else forward(method, uri, version, headers, length, input, output, upstream)
        }
    }

    private fun tunnel(input: InputStream, output: OutputStream, upstream: Socket) {
        output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
        output.flush()
        val upload = workers.submit {
            runCatching { pipe(input, upstream.getOutputStream()) }
            runCatching { upstream.shutdownOutput() }
        }
        runCatching { pipe(upstream.getInputStream(), output) }
        upload.cancel(true)
    }

    /**
     * Relays exactly one plain-HTTP request and closes. A client that reused the connection would
     * otherwise send its next request, possibly for another host, to this upstream unchecked.
     */
    private fun forward(
        method: String,
        uri: URI,
        version: String,
        headers: List<String>,
        length: Long,
        input: InputStream,
        output: OutputStream,
        upstream: Socket,
    ) {
        val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { query -> "?$query" } ?: "")
        val toUpstream = upstream.getOutputStream()
        writeHead(toUpstream, "$method $path $version", headers)
        if (!copy(input, toUpstream, length)) return
        val response = BufferedInputStream(upstream.getInputStream())
        val statusLine = readLine(response) ?: return
        val responseHeaders = readHeaders(response)
        writeHead(output, statusLine, responseHeaders)
        val status = statusLine.split(' ').getOrNull(1)
        val declared = when {
            method.equals("HEAD", ignoreCase = true) || status == "204" || status == "304" -> 0L
            responseHeaders.value("transfer-encoding") != null -> null
            else -> responseHeaders.value("content-length")?.toLongOrNull()
        }
        if (declared == null) pipe(response, output) else copy(response, output, declared)
    }

    /** Copies exactly [length] bytes; false if the stream ended first. */
    private fun copy(from: InputStream, to: OutputStream, length: Long): Boolean {
        val buffer = ByteArray(16 * 1024)
        var remaining = length
        while (remaining > 0) {
            val read = from.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read == -1) return false
            to.write(buffer, 0, read)
            remaining -= read
        }
        to.flush()
        return true
    }

    private fun writeHead(to: OutputStream, startLine: String, headers: List<String>) {
        val forwarded = headers.filterNot { header ->
            header.substringBefore(':').lowercase() in setOf("connection", "proxy-connection", "keep-alive")
        } + "Connection: close"
        to.write("$startLine\r\n${forwarded.joinToString("\r\n")}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        to.flush()
    }

    private fun readHeaders(input: InputStream): List<String> =
        generateSequence { readLine(input)?.takeIf(String::isNotEmpty) }.take(MAX_HEADERS).toList()

    private fun List<String>.value(name: String): String? =
        firstOrNull { it.substringBefore(':').equals(name, ignoreCase = true) }?.substringAfter(':')?.trim()

    /** Connects to an allowed address of [host]; a host with any disallowed address is refused outright. */
    private fun connect(host: String, port: Int): Socket? {
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrNull().orEmpty()
        if (addresses.isEmpty() || !addresses.all(policy::allows)) return null
        return addresses.firstNotNullOfOrNull { address ->
            val socket = Socket()
            runCatching { socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS) }
                .map { socket }
                .onFailure { socket.close() }
                .getOrNull()
        }
    }

    private fun reply(output: OutputStream, status: String) {
        output.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val next = input.read()
            if (next == -1) return line.toString().ifEmpty { null }
            if (next == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(next.toChar())
            if (line.length > MAX_LINE) throw IOException("proxy header is too long")
        }
    }

    private fun pipe(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = from.read(buffer)
            if (read == -1) return
            to.write(buffer, 0, read)
            to.flush()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val IDLE_TIMEOUT_MS = 70_000
        const val MAX_LINE = 32 * 1024
        const val MAX_HEADERS = 128
    }
}

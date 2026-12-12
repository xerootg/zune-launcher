package io.github.xerootg.gemstone.keep

import android.net.ssl.SSLSockets
import io.github.xerootg.gemstone.net.Gate
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * One HTTPS form POST over a TLS connection that offers no ALPN, for Google's sign-in service,
 * which turns away any handshake that offers it. OkHttp always offers ALPN, even when held to
 * HTTP/1.1, so this speaks HTTP/1.1 itself on a socket from [sockets], which offers ALPN only
 * when asked to. The certificate is checked by [sockets] as for any connection, and the host
 * name both during the handshake and again by [hostnames] once it is done. Every call has its
 * own connection, held to the timeouts given, and an answer longer than [most] bytes is cut
 * off with an error. [tune] may adjust each socket before its handshake.
 */
class NoAlpnHttps(
    private val sockets: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    private val hostnames: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
    private val tune: (SSLSocket) -> Unit = {},
    private val connectMillis: Int = 5_000,
    private val readMillis: Int = 15_000,
    private val callMillis: Long = 20_000,
    private val most: Int = MOST,
    /** The app's one gate, which every call passes as any request does; none in tests that need none. */
    private val gate: Gate? = null,
) {
    /** The answer's status code and body. */
    class Answer(val code: Int, val body: String)

    /**
     * Posts [fields] as a form to the https [address] with the extra [headers], and gives back
     * the answer whatever its status. Failures, a refused certificate or host name included,
     * come out as an IOException.
     */
    suspend fun post(address: String, fields: List<Pair<String, String>>, headers: List<Pair<String, String>> = emptyList()): Answer {
        val url = address.toHttpUrl()
        if (!url.isHttps) throw IOException("not https")
        val form = FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        val body = Buffer().also { form.writeTo(it) }.readByteArray()
        val host = if (url.port == 443) url.host else "${url.host}:${url.port}"
        val head = buildString {
            append("POST ").append(url.encodedPath)
            url.encodedQuery?.let { append('?').append(it) }
            append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append("\r\n")
            append("Content-Type: application/x-www-form-urlencoded\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
            append("\r\n")
        }
        val request = head.toByteArray(Charsets.ISO_8859_1) + body
        // Google's sign-in is on the internet: refused at once over a local network only. The
        // gate holds the whole call to its limit, the wait for a turn included.
        if (gate != null) return gate.around(url.host, needsInternet = true, withinMs = callMillis) { exchange(url.host, url.port, request) }
        return try {
            withTimeout(callMillis) { exchange(url.host, url.port, request) }
        } catch (e: TimeoutCancellationException) {
            throw SocketTimeoutException("timed out")
        }
    }

    // A cancelled or timed-out call closes the socket, which ends whatever read is blocked on it.
    private suspend fun exchange(host: String, port: Int, request: ByteArray): Answer = coroutineScope {
        val raw = Socket()
        val closer = launch {
            try {
                awaitCancellation()
            } finally {
                runCatching { raw.close() }
            }
        }
        try {
            runInterruptible(Dispatchers.IO) {
                raw.connect(InetSocketAddress(host, port), connectMillis)
                raw.soTimeout = readMillis
                (sockets.createSocket(raw, host, port, true) as SSLSocket).use { tls ->
                    tls.sslParameters = tls.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                        if (!isAddress(host)) serverNames = listOf(SNIHostName(host))
                    }
                    tune(tls)
                    tls.startHandshake()
                    if (!hostnames.verify(host, tls.session)) throw SSLPeerUnverifiedException("certificate is not for $host")
                    tls.outputStream.apply { write(request); flush() }
                    read(tls.inputStream.buffered())
                }
            }
        } finally {
            closer.cancel()
        }
    }

    private fun read(input: InputStream): Answer {
        var code: Int
        var fields: Map<String, String>
        do {
            val status = line(input) ?: throw IOException("no answer")
            val parts = status.split(' ')
            if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) throw IOException("not an HTTP answer")
            code = parts[1].toIntOrNull() ?: throw IOException("not an HTTP answer")
            fields = headerLines(input)
        } while (code in 100..199)
        val bytes = when {
            fields["transfer-encoding"]?.lowercase()?.contains("chunked") == true -> chunked(input)
            fields["content-length"] != null -> {
                val length = fields["content-length"]?.trim()?.toLongOrNull() ?: throw IOException("bad length")
                if (length < 0 || length > most) throw IOException("answer too long")
                exactly(input, length.toInt())
            }
            else -> toEnd(input)
        }
        return Answer(code, bytes.toString(Charsets.UTF_8))
    }

    private fun headerLines(input: InputStream): Map<String, String> {
        val fields = HashMap<String, String>()
        var total = 0
        while (true) {
            val line = line(input) ?: throw IOException("answer cut short")
            if (line.isEmpty()) return fields
            total += line.length
            if (total > most) throw IOException("answer too long")
            val colon = line.indexOf(':')
            if (colon > 0) fields[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
    }

    private fun chunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = line(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: throw IOException("bad chunk")
            if (size < 0 || out.size().toLong() + size > most) throw IOException("answer too long")
            if (size == 0) {
                headerLines(input)
                return out.toByteArray()
            }
            out.write(exactly(input, size))
            if (line(input) != "") throw IOException("bad chunk")
        }
    }

    private fun exactly(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var at = 0
        while (at < length) {
            val read = input.read(bytes, at, length - at)
            if (read < 0) throw IOException("answer cut short")
            at += read
        }
        return bytes
    }

    private fun toEnd(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            if (out.size() + read > most) throw IOException("answer too long")
            out.write(buffer, 0, read)
        }
    }

    // One line up to CRLF (or LF), without it; null at the end of the stream before any byte.
    private fun line(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else throw IOException("answer cut short")
            if (b == '\n'.code) break
            if (out.size() >= MOST_LINE) throw IOException("answer too long")
            out.write(b)
        }
        val bytes = out.toByteArray()
        val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
        return String(bytes, 0, end, Charsets.ISO_8859_1)
    }

    companion object {
        /** The longest answer read: the sign-in service's answers are a few hundred bytes. */
        const val MOST = 64 * 1024
        private const val MOST_LINE = 8 * 1024

        private fun isAddress(host: String) = host.contains(':') || host.all { it.isDigit() || it == '.' }
    }
}

/**
 * Turns on TLS session tickets on a phone's socket, as the sign-in service expects them and the
 * phone leaves them off by default. Does nothing to a socket it does not know how to change.
 */
fun phoneSessionTickets(socket: SSLSocket) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        if (SSLSockets.isSupportedSocket(socket)) SSLSockets.setUseSessionTickets(socket, true)
    } else {
        runCatching { socket.javaClass.getMethod("setUseSessionTickets", Boolean::class.javaPrimitiveType).invoke(socket, true) }
    }
}

package app.manka.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Result of probing one resolved address: transport reachability and whether the application protocol worked. */
data class IpEndpointObservation(
    val ip: String,
    val tcp80: Boolean = false,
    val tcp443: Boolean = false,
    /** True when the application request (HTTPS on 443, or HTTP on 80 when 443 is closed) returned a valid status line. */
    val tlsHttpOk: Boolean = false,
    val error: String = "",
) {
    val openPorts: List<Int> get() = listOfNotNull(80.takeIf { tcp80 }, 443.takeIf { tcp443 })
}

/** A host whose TCP port accepts packets but whose TLS/HTTP exchange does not complete. */
data class IpBlockInfo(
    val url: String,
    val host: String,
    val ip: String,
    val ports: List<Int>,
    val reason: String,
)

/**
 * Pure part of the IP-block diagnosis. DPI desync cannot repair a flow that never completes at the
 * destination IP: if raw TCP connects to 80/443 yet TLS/HTTP hangs or is reset, recommend a tunnel
 * or another network instead. A working TLS/HTTP exchange means this is not classified as an IP block.
 */
object IpBlockDiagnoser {
    private val SCHEME = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://""")
    private val HOST = Regex("""^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$""")

    fun normalizeUrl(input: String): String {
        val v = input.trim()
        return if (SCHEME.containsMatchIn(v)) v else "https://$v"
    }

    fun hostOf(url: String): String? = runCatching {
        val raw = URL(normalizeUrl(url))
        if (raw.protocol != "http" && raw.protocol != "https") return@runCatching null
        val host = raw.host.trimEnd('.').lowercase()
        if (host.isEmpty() || host.length > 253 || !HOST.matches(host) || ".." in host) null else host
    }.getOrNull()

    fun classify(url: String, observations: List<IpEndpointObservation>): IpBlockInfo? {
        val host = hostOf(url) ?: return null
        // An address that completed TLS/HTTP is alive; the failure may be DPI or another path, not an IP block.
        if (observations.any { it.tlsHttpOk }) return null
        val candidate = observations.firstOrNull { it.openPorts.isNotEmpty() && !it.tlsHttpOk } ?: return null
        return IpBlockInfo(
            url = normalizeUrl(url),
            host = host,
            ip = candidate.ip,
            ports = candidate.openPorts,
            reason = candidate.error.ifBlank { "TCP открыт, но TLS/HTTP не ответил" },
        )
    }
}

/** Blocking socket implementation. Every stage is bounded; failures are observations, never exceptions to UI. */
object IpBlockProbe {
    suspend fun diagnose(url: String, timeoutMs: Int = 3500): IpBlockInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val normalized = IpBlockDiagnoser.normalizeUrl(url)
            val parsed = URL(normalized)
            if (parsed.protocol != "http" && parsed.protocol != "https") return@runCatching null
            val host = parsed.host.trimEnd('.').lowercase()
            if (host.isEmpty()) return@runCatching null
            val limit = timeoutMs.coerceIn(1500, 8_000)
            val addresses = InetAddress.getAllByName(host).map { it.hostAddress.orEmpty() }.filter { it.isNotBlank() }.distinct()
            // Probe a few addresses only: enough to distinguish IP blocking from a single dead CDN edge.
            val observations = addresses.take(4).map { ip -> probeAddress(host, ip, limit) }
            IpBlockDiagnoser.classify(normalized, observations)
        }.getOrNull()
    }

    private fun probeAddress(host: String, ip: String, timeoutMs: Int): IpEndpointObservation {
        val tcp80 = tcp(ip, 80, timeoutMs)
        val tcp443 = tcp(ip, 443, timeoutMs)
        if (!tcp80 && !tcp443) return IpEndpointObservation(ip, tcp80, tcp443, error = "TCP 80/443 недоступны")
        var failure = ""
        if (tcp443) {
            try {
                if (httpsStatus(host, ip, timeoutMs)) return IpEndpointObservation(ip, tcp80, tcp443, tlsHttpOk = true)
                failure = "HTTPS-сервер не вернул HTTP-ответ"
            } catch (e: Exception) {
                failure = "TLS/HTTPS: ${e.javaClass.simpleName}: ${e.message?.take(80).orEmpty()}".trimEnd(':', ' ')
            }
        } else if (tcp80) {
            try {
                if (http80Status(host, ip, timeoutMs)) return IpEndpointObservation(ip, tcp80, tcp443, tlsHttpOk = true)
                failure = "HTTP-сервер не вернул ответ"
            } catch (e: Exception) {
                failure = "HTTP: ${e.javaClass.simpleName}: ${e.message?.take(80).orEmpty()}".trimEnd(':', ' ')
            }
        }
        return IpEndpointObservation(ip, tcp80, tcp443, tlsHttpOk = false, error = failure.ifBlank { "TLS/HTTP не ответил" })
    }

    private fun tcp(ip: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(ip), port), timeoutMs) }
        true
    } catch (_: Exception) {
        false
    }

    private fun httpsStatus(host: String, ip: String, timeoutMs: Int): Boolean {
        var socket: SSLSocket? = null
        try {
            val raw = SSLSocketFactory.getDefault().createSocket() as SSLSocket
            raw.soTimeout = timeoutMs
            val params = raw.sslParameters
            if (host.any { it.isLetter() }) params.serverNames = listOf(SNIHostName(host))
            @Suppress("DEPRECATION")
            params.endpointIdentificationAlgorithm = null // diagnostic: reachability of the exchange, not PKI
            raw.sslParameters = params
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), 443), timeoutMs)
            socket = raw
            raw.startHandshake()
            return requestReturnsHttpStatus(raw, host, "/")
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun http80Status(host: String, ip: String, timeoutMs: Int): Boolean {
        var socket: Socket? = null
        try {
            val raw = Socket()
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), 80), timeoutMs)
            socket = raw
            return requestReturnsHttpStatus(raw, host, "/")
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun requestReturnsHttpStatus(socket: Socket, host: String, path: String): Boolean {
        val req = "GET $path HTTP/1.1\r\nHost: $host\r\n" +
            "User-Agent: Mozilla/5.0 (Linux; Android 15; Manka) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36\r\n" +
            "Accept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(req.toByteArray(Charsets.ISO_8859_1))
        out.flush()
        val line = readLine(BufferedInputStream(socket.getInputStream())) ?: return false
        return line.startsWith("HTTP/") && Regex("""^HTTP/\d(?:\.\d)?\s+\d{3}\b""").containsMatchIn(line)
    }

    private fun readLine(input: InputStream, max: Int = 512): String? {
        val out = ByteArrayOutputStream()
        while (out.size() < max) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) return out.toString("ISO-8859-1").trimEnd('\r')
            out.write(b)
        }
        return out.toString("ISO-8859-1")
    }
}

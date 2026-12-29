package app.manka.ai

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/** DNS wire-format helper: used for DoH POST and for the module's ordinary resolver on localhost. */
object DnsWire {
    data class Parsed(val rcode: Int, val addresses: List<String>)

    fun buildQuery(domain: String, id: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id shr 8) and 0xFF)
        out.write(id and 0xFF)
        // standard query, recursion desired
        out.write(0x01); out.write(0x00)
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        out.write(0x00); out.write(0x00) // ANCOUNT
        out.write(0x00); out.write(0x00) // NSCOUNT
        out.write(0x00); out.write(0x00) // ARCOUNT
        val labels = domain.trim().trimEnd('.').split('.')
        if (labels.isEmpty() || labels.any { it.isEmpty() || it.length > 63 }) throw IllegalArgumentException("bad domain")
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        out.write(0x00); out.write(0x01) // QTYPE A
        out.write(0x00); out.write(0x01) // QCLASS IN
        return out.toByteArray()
    }

    fun parse(data: ByteArray, expectedId: Int? = null): Parsed {
        if (data.size < 12) throw IOException("short DNS response")
        val id = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (expectedId != null && id != expectedId) throw IOException("DNS id mismatch")
        val flags = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        if (flags and 0x8000 == 0) throw IOException("not a response")
        val rcode = flags and 0x0F
        val qd = u16(data, 4)
        val an = u16(data, 6)
        var p = 12
        repeat(qd) {
            p = skipName(data, p)
            if (p + 4 > data.size) throw IOException("truncated question")
            p += 4
        }
        val addresses = ArrayList<String>()
        repeat(an) {
            p = skipName(data, p)
            if (p + 10 > data.size) throw IOException("truncated answer")
            val type = u16(data, p)
            val cls = u16(data, p + 2)
            val rdlen = u16(data, p + 8)
            p += 10
            if (p + rdlen > data.size) throw IOException("truncated rdata")
            if (type == 1 && cls == 1 && rdlen == 4) {
                addresses.add("${data[p].toInt() and 0xFF}.${data[p + 1].toInt() and 0xFF}.${data[p + 2].toInt() and 0xFF}.${data[p + 3].toInt() and 0xFF}")
            }
            p += rdlen
        }
        return Parsed(rcode, addresses)
    }

    private fun u16(d: ByteArray, p: Int) = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)

    private fun skipName(d: ByteArray, start: Int): Int {
        var p = start
        var guard = 0
        while (p < d.size && guard++ < 128) {
            val len = d[p].toInt() and 0xFF
            if (len == 0) return p + 1
            if (len and 0xC0 == 0xC0) {
                if (p + 1 >= d.size) throw IOException("bad pointer")
                return p + 2
            }
            p += 1 + len
        }
        throw IOException("bad name")
    }
}

/** Network probes for Smart DNS: DoH to a provider, the module's ordinary resolver as baseline, HTTPS by IP with SNI. */
object AiProbe {
    const val LOCAL_RESOLVER_PORT = 10853
    const val AI_RESOLVER_PORT = 10854

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var left = max
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
        }
        return out.toByteArray()
    }

    /** HTTP POST of a wire-format DNS query to a DoH endpoint. */
    fun doh(url: String, domain: String, timeoutMs: Int = 5000): DnsAnswer {
        val started = System.nanoTime()
        val id = Random.nextInt(1, 65535)
        val query = DnsWire.buildQuery(domain, id)
        val c = URL(url).openConnection() as HttpsURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.requestMethod = "POST"
            c.doOutput = true
            c.useCaches = false
            c.instanceFollowRedirects = false
            c.setRequestProperty("Content-Type", "application/dns-message")
            c.setRequestProperty("Accept", "application/dns-message")
            c.setRequestProperty("User-Agent", "Manka")
            c.outputStream.use { it.write(query) }
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val bytes = c.inputStream.use { readLimited(it, 65536) }
            val parsed = DnsWire.parse(bytes, id)
            return DnsAnswer(parsed.rcode, parsed.addresses, (System.nanoTime() - started) / 1_000_000)
        } finally {
            c.disconnect()
        }
    }

    /** Asks the module's ordinary (non-AI) resolver on localhost; null when it is not running. */
    fun localBaseline(domain: String, timeoutMs: Int = 4500): DnsAnswer? {
        val started = System.nanoTime()
        val id = Random.nextInt(1, 65535)
        val query = DnsWire.buildQuery(domain, id)
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val addr = InetAddress.getByName("127.0.0.1")
            socket.send(DatagramPacket(query, query.size, addr, LOCAL_RESOLVER_PORT))
            val buf = ByteArray(4096)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            val parsed = DnsWire.parse(buf.copyOf(resp.length), id)
            DnsAnswer(parsed.rcode, parsed.addresses, (System.nanoTime() - started) / 1_000_000)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Plain UDP DNS query to an external Smart DNS provider (e.g. Zombiez). The app's raw :53
     * queries are exempted from Manka's own DNS redirect by the module (APP_UID).
     */
    fun udp(upstream: String, domain: String, timeoutMs: Int = 6000): DnsAnswer {
        val started = System.nanoTime()
        val id = Random.nextInt(1, 65535)
        val query = DnsWire.buildQuery(domain, id)
        val host = upstream.trim().substringBefore(':')
        val port = upstream.trim().substringAfter(':', "").toIntOrNull() ?: 53
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val addr = InetAddress.getByName(host)
            socket.send(DatagramPacket(query, query.size, addr, port))
            val buf = ByteArray(4096)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            val parsed = DnsWire.parse(buf.copyOf(resp.length), id)
            return DnsAnswer(parsed.rcode, parsed.addresses, (System.nanoTime() - started) / 1_000_000)
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun readLine(input: InputStream, max: Int = 4096): String? {
        val out = ByteArrayOutputStream()
        while (out.size() < max) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) return out.toString("ISO-8859-1").trimEnd('\r')
            out.write(b)
        }
        return out.toString("ISO-8859-1")
    }

    private fun readUntil(input: InputStream, max: Int, stopNeedle: String?, deadlineMs: Long): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var left = max
        val overlap = (stopNeedle?.length ?: 0) + 8
        var tail = ""
        while (left > 0) {
            // a provider that drips bytes slowly must not keep a probe (and the whole check) busy forever
            if (System.currentTimeMillis() > deadlineMs) throw IOException("HTTPS body timeout")
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
            if (stopNeedle != null) {
                val window = tail + String(buf, 0, n, Charsets.UTF_8)
                if (window.contains(stopNeedle, ignoreCase = true)) break
                tail = if (window.length > overlap) window.substring(window.length - overlap) else window
            }
        }
        return out.toString("UTF-8")
    }

    /** Consumes the response headers so the body reader starts at the payload. */
    private fun skipHeaders(input: InputStream) {
        var lines = 0
        while (lines++ < 120) {
            val header = readLine(input) ?: break
            if (header.isEmpty()) break
        }
    }

    private fun cleanTitle(raw: String): String {
        val t = raw.replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    /** IPv4 literal of the proxy answer, without sinkholes; null when the value is not usable. */
    private fun proxyIp(value: String): String? {
        val v = value.trim()
        val parts = v.split('.')
        if (parts.size != 4) return null
        if (!parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && (p.toIntOrNull() ?: -1) in 0..255 }) return null
        if (v == "0.0.0.0") return null
        return v
    }

    /**
     * Opens TLS to [ip]:443 with SNI=[host] (the proxy IP returned by Smart DNS), sends a GET and checks
     * the response: trace — 200 and exit country is not RU; title — 200 and page title contains [expect];
     * status — any 2xx/3xx; reachable — any HTTP response at all after a completed TLS handshake
     * (secondary API/CDN aliases answer 4xx for "/", their certificate and transport are what matter).
     * TTFB is measured from connect start to the status line.
     */
    fun httpsProbe(host: String, ip: String, path: String, mode: String, expect: String, timeoutMs: Int = 8000): ProbeReply {
        val started = System.nanoTime()
        var socket: SSLSocket? = null
        try {
            val cleanHost = AiLogic.cleanDomain(host) ?: throw IOException("некорректный probeHost")
            val target = proxyIp(ip) ?: throw IOException("некорректный IP для HTTPS-пробы")
            val bodyDeadline = System.currentTimeMillis() + maxOf(timeoutMs.toLong() * 3, 15_000L)
            val raw = SSLSocketFactory.getDefault().createSocket() as SSLSocket
            raw.soTimeout = timeoutMs
            val params = raw.sslParameters
            params.serverNames = listOf(SNIHostName(cleanHost))
            @Suppress("DEPRECATION")
            params.endpointIdentificationAlgorithm = null
            raw.sslParameters = params
            raw.connect(InetSocketAddress(target, 443), timeoutMs)
            socket = raw
            raw.startHandshake()
            // Because we connect by raw IP literal, endpoint identification is disabled above and
            // must be explicitly verified against the intended SNI hostname so a shared edge with
            // a wrong-host certificate is rejected instead of accepted.
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(cleanHost, raw.session)) {
                throw SSLPeerUnverifiedException("TLS certificate mismatch for $cleanHost")
            }
            val req = "GET $path HTTP/1.1\r\nHost: $cleanHost\r\n" +
                "User-Agent: Mozilla/5.0 (Linux; Android 15; Manka) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36\r\n" +
                "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8\r\n" +
                "Accept-Encoding: identity\r\nConnection: close\r\n\r\n"
            val out = raw.outputStream
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val input = BufferedInputStream(raw.inputStream)
            val statusLine = readLine(input) ?: throw IOException("no status line")
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("bad status: ${statusLine.take(40)}")
            val ttfb = (System.nanoTime() - started) / 1_000_000
            return when (mode) {
                // Secondary probe domains (API, CDN, auth aliases) do not share the main page's path: any
                // HTTP response after a valid TLS handshake proves this provider edge serves the hostname.
                "reachable" -> ProbeReply(true, ttfb)
                "status" -> {
                    val ok = code in 200..399
                    ProbeReply(ok, ttfb, error = if (ok) "" else "HTTP $code")
                }
                "trace" -> {
                    skipHeaders(input)
                    val body = readUntil(input, 4096, null, bodyDeadline)
                    val loc = Regex("""(?:^|\n)loc=([A-Za-z]{2})""").find(body)
                        ?.groupValues?.get(1)?.uppercase(Locale.US).orEmpty()
                    val ok = code == 200 && loc.isNotEmpty() && loc != "RU"
                    ProbeReply(ok, ttfb, exitCountry = loc, error = when {
                        code != 200 -> "HTTP $code"
                        loc.isEmpty() -> "trace без loc"
                        else -> "выход RU"
                    })
                }
                "title" -> {
                    // Gemini/Grok are large SPAs: the <title> sits around 0.84 MB into the page (after the
                    // inline scripts), so a small cap misclassified working DNS providers as "no title".
                    skipHeaders(input)
                    val body = readUntil(input, 2 * 1024 * 1024, "</title>", bodyDeadline)
                    val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                        .find(body)?.groupValues?.getOrNull(1)?.let(::cleanTitle).orEmpty()
                    val ok = code == 200 && (expect.isBlank() || title.contains(expect, ignoreCase = true))
                    ProbeReply(ok, ttfb, error = when {
                        code != 200 -> "HTTP $code"
                        ok -> ""
                        else -> if (title.isEmpty()) "нет заголовка" else "заголовок: ${title.take(40)}"
                    })
                }
                else -> ProbeReply(false, ttfb, error = "неизвестный режим проверки")
            }
        } catch (e: Exception) {
            return ProbeReply(false, (System.nanoTime() - started) / 1_000_000, error = e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { socket?.close() }
        }
    }
}

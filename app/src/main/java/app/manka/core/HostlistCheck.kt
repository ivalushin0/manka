package app.manka.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

/**
 * The bulk check of the effective hostlist: every domain the engine uses is probed and the
 * unreachable ones are reported.
 *
 * The core is plain JVM code on purpose: the lists come from an injected [HostlistSource], the
 * network access from an injected [HostProbe], so the unit tests never touch the network and never
 * need an Android device.
 */

/** How a probe failed. The same set the desktop build reports. */
object FailureKind {
    const val DNS = "dns"
    const val TIMEOUT = "timeout"
    const val TLS = "tls"
    const val CONNECT = "connect"
    const val NETWORK = "network"

    val ALL = listOf(DNS, TIMEOUT, TLS, CONNECT, NETWORK)

    /**
     * The kind of a failure. The exception type decides when it is known, the message is the
     * fallback: the wording of the errors differs between Android versions and JVMs.
     */
    fun classify(error: Throwable?): String = when (error) {
        is UnknownHostException -> DNS
        is SocketTimeoutException -> TIMEOUT
        is SSLException -> TLS
        is ConnectException -> CONNECT
        else -> classify(error?.message.orEmpty())
    }

    /** The kind of a failure described by its message only. */
    fun classify(message: String): String {
        val text = message.lowercase()
        return when {
            text.contains("unknownhost") || text.contains("no such host") ||
                text.contains("name or service not known") || text.contains("nodename nor servname") ||
                text.contains("dns") || text.contains("resolve") || text.contains("lookup") -> DNS
            text.contains("timeout") || text.contains("timed out") -> TIMEOUT
            text.contains("tls") || text.contains("ssl") || text.contains("certificate") ||
                text.contains("handshake") || text.contains("pkix") || text.contains("trust anchor") -> TLS
            text.contains("connection refused") || text.contains("econnrefused") ||
                text.contains("unreachable") || text.contains("network is down") ||
                text.contains("no route to host") || text.contains("ehostunreach") -> CONNECT
            else -> NETWORK
        }
    }
}

/** One domain of a hostlist. [exact] is the zapret `^` marker: only this host, no subdomains. */
data class HostEntry(val domain: String, val exact: Boolean = false)

/**
 * The domains of the effective hostlist and the domains the exclude list protects.
 *
 * @param domains the domains to check, in the order of the list
 * @param skippedExcluded how many domains were left out because the exclude list covers them
 */
data class HostlistSelection(val domains: List<String>, val skippedExcluded: Int = 0)

/**
 * The reading model of the effective hostlist: the text of the list the engine uses and the text
 * of the exclude list. The implementation is injected, so the core never reads files by itself.
 */
interface HostlistSource {
    /** The effective hostlist: one domain per line, comments and junk included. */
    suspend fun effectiveText(): String

    /** The exclude list: the domains that must not be desynced (banks, government services). */
    suspend fun excludeText(): String = ""
}

/** A source that reads plain files. */
class FileHostlistSource(
    private val effective: File,
    private val exclude: File? = null,
) : HostlistSource {
    override suspend fun effectiveText(): String = effective.takeIf { it.isFile }?.readText().orEmpty()

    override suspend fun excludeText(): String = exclude?.takeIf { it.isFile }?.readText().orEmpty()
}

/** A source with the lists already in memory. */
class TextHostlistSource(
    private val effective: String,
    private val exclude: String = "",
) : HostlistSource {
    override suspend fun effectiveText(): String = effective

    override suspend fun excludeText(): String = exclude
}

/**
 * One host probe. It throws when the host is not reachable; the kind of the failure is derived
 * from the exception. The second argument is the timeout in seconds.
 */
typealias HostProbe = suspend (domain: String, timeoutSec: Int) -> Unit

/**
 * The default probe: a TLS handshake plus the HTTP response, without reading the body. A peer that
 * sends the headers and then stalls must not freeze the whole run.
 */
suspend fun defaultHostProbe(domain: String, timeoutSec: Int) {
    val timeout = timeoutSec.coerceAtLeast(1) * 1000
    val connection = URL("https://$domain/").openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = timeout
        connection.readTimeout = timeout
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Connection", "close")
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36",
        )
        connection.responseCode
    } finally {
        connection.disconnect()
    }
}

/** Parsing, filtering and sampling of the hostlists. */
object Hostlist {
    private val COMMENTS = listOf("#", "!", "//")

    /**
     * The lines that look like host names: no comments, no blanks, no spaces. The order is kept and
     * a domain that appears twice is taken only once.
     */
    fun parse(text: String): List<HostEntry> {
        val seen = HashSet<String>()
        val out = ArrayList<HostEntry>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || COMMENTS.any { line.startsWith(it) }) continue
            val exact = line.startsWith("^")
            val domain = normalize(line.removePrefix("^")) ?: continue
            if (seen.add(domain)) out.add(HostEntry(domain, exact))
        }
        return out
    }

    /** The domains of a list text, without the exact markers. */
    fun domains(text: String): List<String> = parse(text).map { it.domain }

    /** True when the exclude list covers the domain. */
    fun covered(domain: String, excluded: List<HostEntry>): Boolean = excluded.any { entry ->
        if (entry.exact) domain == entry.domain
        else domain == entry.domain || domain.endsWith("." + entry.domain)
    }

    /**
     * An evenly spread sample of at most [limit] items: the index of the i-th item is
     * `floor(i * total / limit)`, so the sample covers the whole list instead of its head.
     */
    fun evenSample(items: List<String>, limit: Int): List<String> {
        if (limit <= 0 || items.size <= limit) return items
        val total = items.size
        return (0 until limit).map { items[(it.toLong() * total / limit).toInt()] }
    }

    /**
     * The domains to check: the effective list without the excluded ones, sampled down to [limit]
     * when it is set.
     */
    fun select(
        effectiveText: String,
        excludeText: String = "",
        includeExcluded: Boolean = false,
        limit: Int? = null,
    ): HostlistSelection {
        val excluded = parse(excludeText)
        val kept = ArrayList<String>()
        var skipped = 0
        for (entry in parse(effectiveText)) {
            if (!includeExcluded && covered(entry.domain, excluded)) {
                skipped++
                continue
            }
            kept.add(entry.domain)
        }
        val sampled = limit?.takeIf { it > 0 }?.let { evenSample(kept, it) } ?: kept
        return HostlistSelection(sampled, skipped)
    }

    /** A domain that can be used in a hostlist. */
    private fun normalize(value: String): String? {
        var domain = value.trim()
        if (domain.startsWith("+.")) domain = domain.substring(2)
        if (domain.startsWith("*.")) domain = domain.substring(2)
        domain = domain.lowercase().trimEnd('.')
        if (domain.isEmpty() || domain.length > 253) return null
        if (!domain.contains('.')) return null
        if (domain.any { it.isWhitespace() }) return null
        if (!domain.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return null
        // Numeric dotted strings are IP addresses, not hostnames the TLS hostlist check can use.
        if (domain.split('.').all { it.isNotEmpty() && it.all(Char::isDigit) }) return null
        return domain
    }
}

/** What the check does. */
data class HostlistCheckRequest(
    /** null checks every domain; a number checks an evenly spread sample of that size. */
    val limit: Int? = null,
    /** The timeout of one probe, in seconds. */
    val timeoutSec: Int = 5,
    /** Check the domains of the exclude list too. */
    val includeExcluded: Boolean = false,
    /** How many probes run at the same time. */
    val concurrency: Int = 8,
) {
    companion object {
        /** The quick check: an even sample of at most [FAST_LIMIT] domains. */
        const val FAST_LIMIT = 500

        /** The quick check: an even sample of at most [FAST_LIMIT] domains. */
        fun fast(timeoutSec: Int = 5, includeExcluded: Boolean = false) =
            HostlistCheckRequest(limit = FAST_LIMIT, timeoutSec = timeoutSec, includeExcluded = includeExcluded)

        /** The full check: every domain of the list. */
        fun full(timeoutSec: Int = 5, includeExcluded: Boolean = false) =
            HostlistCheckRequest(limit = null, timeoutSec = timeoutSec, includeExcluded = includeExcluded)
    }
}

/** A domain that did not answer. */
@Serializable
data class HostFailure(
    @SerialName("domain") val domain: String,
    @SerialName("url") val url: String = "",
    /** One of [FailureKind]. */
    @SerialName("kind") val kind: String = FailureKind.NETWORK,
    /** The short reason: the name of the exception. */
    @SerialName("error") val error: String = "",
    /** The detailed reason: the message of the exception. */
    @SerialName("message") val message: String = "",
)

/** The state of a running check. */
@Serializable
data class HostlistCheckProgress(
    @SerialName("checked") val checked: Int = 0,
    @SerialName("total") val total: Int = 0,
    @SerialName("failed") val failed: Int = 0,
    @SerialName("dns_failed") val dnsFailed: Int = 0,
    @SerialName("skipped_excluded") val skippedExcluded: Int = 0,
    /** How much of the list is done, in percent. */
    @SerialName("percent") val percent: Int = 0,
    @SerialName("cancelled") val cancelled: Boolean = false,
)

/** The result of a finished (or cancelled) check. */
@Serializable
data class HostlistCheckReport(
    @SerialName("started_at") val startedAt: Long = 0,
    @SerialName("finished_at") val finishedAt: Long = 0,
    @SerialName("total") val total: Int = 0,
    @SerialName("checked") val checked: Int = 0,
    @SerialName("failed") val failed: Int = 0,
    @SerialName("dns_failed") val dnsFailed: Int = 0,
    @SerialName("skipped_excluded") val skippedExcluded: Int = 0,
    /** The share of the checked domains that answered, in percent. */
    @SerialName("percent") val percent: Int = 0,
    @SerialName("cancelled") val cancelled: Boolean = false,
    @SerialName("failures") val failures: List<HostFailure> = emptyList(),
)

/**
 * Runs the check.
 *
 * The probe and the dispatcher are injected, so the tests run without a network and without a
 * device. [cancel] stops a running check gracefully: the run returns a report with
 * `cancelled = true` and the domains that were already probed.
 */
class HostlistChecker(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val probe: HostProbe = { domain, timeoutSec -> defaultHostProbe(domain, timeoutSec) },
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val cancelFlag = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    /** True while a check is running. */
    val isRunning: Boolean get() = running.get()

    /** Asks the running check to stop. The next [run] starts from scratch. */
    fun cancel() {
        cancelFlag.set(true)
    }

    /**
     * Checks the hostlist of [source]. [onProgress] is called after every batch of probes.
     */
    suspend fun run(
        source: HostlistSource,
        request: HostlistCheckRequest = HostlistCheckRequest(),
        onProgress: (HostlistCheckProgress) -> Unit = {},
    ): HostlistCheckReport {
        cancelFlag.set(false)
        running.set(true)
        try {
            val startedAt = now()
            val selection = withContext(dispatcher) {
                Hostlist.select(
                    source.effectiveText(),
                    source.excludeText(),
                    request.includeExcluded,
                    request.limit,
                )
            }
            val domains = selection.domains
            if (domains.isEmpty()) throw IllegalStateException("the hostlist is empty")
            val total = domains.size
            val concurrency = request.concurrency.coerceAtLeast(1)
            val timeoutSec = request.timeoutSec.coerceAtLeast(1)

            var checked = 0
            var failed = 0
            var dnsFailed = 0
            var cancelled = false
            val failures = ArrayList<HostFailure>()
            onProgress(
                HostlistCheckProgress(total = total, skippedExcluded = selection.skippedExcluded),
            )

            val gate = Semaphore(concurrency)
            var index = 0
            while (index < domains.size) {
                if (cancelFlag.get()) {
                    cancelled = true
                    break
                }
                val size = minOf(concurrency, domains.size - index)
                val batch = domains.subList(index, index + size)
                val results = coroutineScope {
                    batch.map { domain ->
                        async(dispatcher) {
                            gate.withPermit {
                                currentCoroutineContext().ensureActive()
                                probeOne(domain, timeoutSec)
                            }
                        }
                    }.awaitAll()
                }
                for ((domain, failure) in batch.zip(results)) {
                    checked++
                    if (failure != null) {
                        failed++
                        if (failure.kind == FailureKind.DNS) dnsFailed++
                        failures.add(
                            HostFailure(
                                domain = domain,
                                url = "https://$domain/",
                                kind = failure.kind,
                                error = failure.error,
                                message = failure.message,
                            ),
                        )
                    }
                }
                index += size
                onProgress(
                    HostlistCheckProgress(
                        checked = checked,
                        total = total,
                        failed = failed,
                        dnsFailed = dnsFailed,
                        skippedExcluded = selection.skippedExcluded,
                        percent = percentOf(checked, total),
                        cancelled = cancelFlag.get(),
                    ),
                )
            }
            if (cancelFlag.get()) cancelled = true
            return HostlistCheckReport(
                startedAt = startedAt,
                finishedAt = now(),
                total = total,
                checked = checked,
                failed = failed,
                dnsFailed = dnsFailed,
                skippedExcluded = selection.skippedExcluded,
                percent = percentOf(checked - failed, checked),
                cancelled = cancelled,
                failures = failures,
            )
        } finally {
            running.set(false)
        }
    }

    /** One probe: null when the host answered. */
    private suspend fun probeOne(domain: String, timeoutSec: Int): ProbeFailure? = try {
        withTimeout(timeoutSec.toLong() * 1000L) { probe(domain, timeoutSec) }
        null
    } catch (e: TimeoutCancellationException) {
        ProbeFailure(FailureKind.TIMEOUT, "Timeout", "the host did not answer in $timeoutSec s")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ProbeFailure(
            kind = FailureKind.classify(e),
            error = e.javaClass.simpleName,
            message = e.message?.take(240) ?: e.javaClass.simpleName,
        )
    }

    private fun percentOf(part: Int, whole: Int): Int =
        if (whole <= 0) 0 else (part.toLong() * 100 / whole).toInt()

    private data class ProbeFailure(val kind: String, val error: String, val message: String)
}

/**
 * The stored report: `<results>/hostlist-check.json`, the same file the desktop build writes.
 */
object HostlistCheckFile {
    const val NAME = "hostlist-check.json"

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

    /** The report file inside a results directory. */
    fun file(resultsDir: File): File = File(resultsDir, NAME)

    /** The report as JSON. */
    fun encode(report: HostlistCheckReport): String = json.encodeToString(report)

    /** The report from JSON, null when the text is not a report. */
    fun decode(text: String): HostlistCheckReport? = runCatching {
        json.decodeFromString(HostlistCheckReport.serializer(), text)
    }.getOrNull()

    /** Writes the report, replacing the previous one. */
    fun save(resultsDir: File, report: HostlistCheckReport): File {
        val target = file(resultsDir)
        target.parentFile?.mkdirs()
        target.writeText(encode(report))
        return target
    }

    /** Reads the stored report, null when there is none. */
    fun load(resultsDir: File): HostlistCheckReport? {
        val target = file(resultsDir)
        if (!target.isFile) return null
        return decode(target.readText())
    }
}

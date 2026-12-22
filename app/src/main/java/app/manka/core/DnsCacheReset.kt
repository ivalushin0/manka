package app.manka.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android's netd keeps DNS answers per network, independently from dnsproxy's cache. After AI
 * Smart DNS starts or switches its upstream, applications can keep using the old provider's IP
 * until the TTL expires. `ndc resolver flushnet <id>` drops those answers without restarting
 * Wi-Fi, mobile data or netd. Only numeric network ids parsed from the framework dump are used.
 */
object DnsCachePlanner {
    private val ACTIVE_DEFAULT = Regex("""Active default network:\s*(\d+)""")
    private val AGENT = Regex("""NetworkAgentInfo\{network\{(\d+)\}""")

    /** Ids of connected NetworkAgentInfos plus the explicit default network, deduplicated in order. */
    fun parseNetIds(connectivityDump: String): List<Int> {
        val ids = LinkedHashSet<Int>()
        ACTIVE_DEFAULT.find(connectivityDump)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf(::validId)?.let(ids::add)
        for (line in connectivityDump.lineSequence()) {
            val m = AGENT.find(line) ?: continue
            // The summary lines look like: NetworkAgentInfo{network{102} handle{...} ni{WIFI CONNECTED ...}}
            // Word boundaries keep DISCONNECTED from looking like a live network; other dump lines
            // without ni{...} must not make stale networks flush targets.
            if (!line.contains(" ni{") || !Regex("""\bCONNECTED\b""").containsMatchIn(line)) continue
            val id = m.groupValues[1].toIntOrNull() ?: continue
            if (validId(id)) ids.add(id)
        }
        return ids.toList()
    }

    fun validId(id: Int): Boolean = id in 1..99_999

    /** Shell lines for already validated ids. Empty when there is nothing to flush. */
    fun commands(netIds: List<Int>): List<String> = netIds.distinct().sorted().map { id ->
        require(validId(id)) { "invalid network id" }
        "ndc resolver flushnet $id"
    }

    /** True when ndc/its resolver command is absent; this is a safe no-op, not a network failure. */
    fun unavailable(exitCode: Int, output: String): Boolean {
        if (exitCode != 0) return true
        val s = output.lowercase(Locale.US)
        return "not found" in s || "inaccessible" in s || "unknown command" in s || "command not recognized" in s
    }
}

object DnsCacheReset {
    private const val TAG = "MankaAiDns"

    data class Outcome(val ok: Boolean, val netIds: List<Int>, val detail: String)

    /**
     * Drop resolver answers on currently connected networks. Failures never escape: AI DNS apply
     * must not break internet access when an OEM removed/changed the ndc binary.
     */
    suspend fun flush(context: Context, reason: String): Outcome = withContext(Dispatchers.IO) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        try {
            val dump = Root.exec("dumpsys connectivity", 20)
            val ids = if (dump.ok) DnsCachePlanner.parseNetIds(dump.out) else emptyList()
            if (ids.isEmpty()) {
                val msg = "skipped ($reason): no active network ids; connectivity rc=${dump.code}"
                log(context, stamp, msg)
                return@withContext Outcome(false, ids, msg)
            }
            val commands = DnsCachePlanner.commands(ids)
            // Each command is independent and has a bounded timeout through Root.exec.
            val output = StringBuilder()
            var available = false
            for (cmd in commands) {
                val r = Root.exec(cmd, 12)
                output.append(cmd).append(" -> rc=").append(r.code).append(' ').append(r.out.trim()).append('\n')
                if (!DnsCachePlanner.unavailable(r.code, r.out)) available = true
            }
            val msg = "reason=$reason ids=${ids.joinToString(",")} available=$available\n${output.toString().trim()}"
            log(context, stamp, msg)
            Outcome(available, ids, output.toString().trim())
        } catch (e: Exception) {
            val msg = "skipped ($reason): ${e.javaClass.simpleName}: ${e.message?.take(160)}"
            runCatching { log(context, stamp, msg) }
            Outcome(false, emptyList(), msg)
        }
    }

    private fun log(context: Context, stamp: String, message: String) {
        Log.i(TAG, message.replace('\n', ' '))
        runCatching {
            val dir = File(context.filesDir, "results").apply { mkdirs() }
            val f = File(dir, "ai-dns-flush.log")
            // tiny diagnostics file: keep the tail bounded even if every apply switches provider
            if (f.length() > 64 * 1024) f.writeText("")
            f.appendText("[$stamp] $message\n")
        }
    }
}

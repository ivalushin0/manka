package app.manka

import app.manka.core.FailureKind
import app.manka.core.Hostlist
import app.manka.core.HostlistCheckFile
import app.manka.core.HostlistCheckReport
import app.manka.core.HostlistCheckRequest
import app.manka.core.HostlistChecker
import app.manka.core.TextHostlistSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class HostlistCheckTest {
    private fun list(n: Int) = (1..n).joinToString("\n") { "host$it.example" }

    @Test
    fun parseSkipsCommentsJunkAndDeduplicates() {
        val text = """
            # comment
            ! another
            // third
            Example.COM.
            www.example.com
            ^exact.example.net
            +.plus.example
            *.star.example
            bad value with spaces
            localhost
            127.0.0.1
            example.com
            last.example.org
        """.trimIndent()
        val entries = Hostlist.parse(text)
        assertEquals(
            listOf("example.com", "www.example.com", "exact.example.net", "plus.example", "star.example", "last.example.org"),
            entries.map { it.domain },
        )
        assertTrue(entries.first { it.domain == "exact.example.net" }.exact)
        assertFalse(entries.first().exact)
    }

    @Test
    fun fastSelectionIsEvenlySpacedAndCompleteModeIsAll() {
        val source = list(1234)
        val fast = Hostlist.select(source, limit = 500)
        assertEquals(500, fast.domains.size)
        assertEquals(500, fast.domains.distinct().size)
        assertEquals("host1.example", fast.domains.first())
        // floor(i*total/limit): second sample index is floor(1234/500)=2 -> host3
        assertEquals("host3.example", fast.domains[1])
        assertEquals("host1232.example", fast.domains.last()) // index floor(499*1234/500)=1231
        val full = Hostlist.select(source, limit = null)
        assertEquals(1234, full.domains.size)
        assertEquals(10, Hostlist.select(list(10), limit = 500).domains.size)
        assertEquals(500, Hostlist.select(list(500), limit = 500).domains.size)
        assertEquals(HostlistCheckRequest.FAST_LIMIT, HostlistCheckRequest.fast().limit)
        assertNull(HostlistCheckRequest.full().limit)
    }

    @Test
    fun excludedDomainsAreSkippedUnlessRequested() {
        val effective = "www.example.com\nsub.example.com\nsub.keep.org\nquoted.example.net"
        val exclude = "example.com\nquoted.example.net"
        val normal = Hostlist.select(effective, exclude)
        assertEquals(listOf("sub.keep.org"), normal.domains)
        assertEquals(3, normal.skippedExcluded)
        val withExcluded = Hostlist.select(effective, exclude, includeExcluded = true)
        assertEquals(4, withExcluded.domains.size)
        assertEquals(0, withExcluded.skippedExcluded)
    }

    @Test
    fun failuresAreClassifiedByTypeAndMessage() {
        assertEquals(FailureKind.DNS, FailureKind.classify(UnknownHostException("x")))
        assertEquals(FailureKind.TIMEOUT, FailureKind.classify(SocketTimeoutException("x")))
        assertEquals(FailureKind.TLS, FailureKind.classify(SSLHandshakeException("x")))
        assertEquals(FailureKind.CONNECT, FailureKind.classify(ConnectException("x")))
        assertEquals(FailureKind.NETWORK, FailureKind.classify(IOException("connection reset by peer")))
        assertEquals(FailureKind.DNS, FailureKind.classify("Unable to resolve host"))
        assertEquals(FailureKind.TIMEOUT, FailureKind.classify("Read timed out"))
        assertEquals(FailureKind.TLS, FailureKind.classify("TLS handshake aborted"))
        assertEquals(FailureKind.TLS, FailureKind.classify("PKIX path building failed"))
        assertEquals(FailureKind.CONNECT, FailureKind.classify("Connection refused"))
        assertEquals(FailureKind.NETWORK, FailureKind.classify("unexpected end of stream"))
    }

    @Test
    fun checkerReportsProgressFailuresDnsCountAndPersists() = runBlocking {
        val probe: suspend (String, Int) -> Unit = { domain, _ ->
            when {
                domain == "host2.example" -> throw UnknownHostException("no host")
                domain == "host3.example" -> throw SocketTimeoutException("timeout")
                domain == "host5.example" -> throw SSLHandshakeException("certificate")
                else -> Unit
            }
        }
        val progress = ArrayList<Int>()
        val checker = HostlistChecker(probe = probe, now = { 123456L })
        val report = checker.run(
            TextHostlistSource(list(6)),
            HostlistCheckRequest.fast(timeoutSec = 2),
        ) { progress.add(it.checked) }
        assertEquals(6, report.total)
        assertEquals(6, report.checked)
        assertEquals(3, report.failed)
        assertEquals(1, report.dnsFailed)
        assertEquals(50, report.percent)
        assertFalse(report.cancelled)
        assertEquals(123456L, report.finishedAt)
        assertEquals(listOf("host2.example", "host3.example", "host5.example"), report.failures.map { it.domain })
        assertEquals(listOf(FailureKind.DNS, FailureKind.TIMEOUT, FailureKind.TLS), report.failures.map { it.kind })
        assertEquals("https://host2.example/", report.failures.first().url)
        assertEquals(listOf(0, 6), progress) // initial progress, then the single concurrent batch of six

        val dir = File.createTempFile("hostlist", "dir").let { it.delete(); it.mkdirs(); it }
        try {
            val saved = HostlistCheckFile.save(dir, report)
            assertEquals("hostlist-check.json", saved.name)
            val loaded = HostlistCheckFile.load(dir)
            assertNotNull(loaded)
            assertEquals(report, loaded)
            assertTrue(saved.readText().contains("\"dns_failed\": 1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancelStopsAfterCurrentBatchAndMarksReportCancelled() = runBlocking {
        val checker = HostlistChecker(probe = { _, _ -> Unit }, now = { 42L })
        var cancelRequested = false
        val report = checker.run(
            TextHostlistSource(list(30)),
            HostlistCheckRequest(limit = null, concurrency = 2),
        ) { p ->
            if (!cancelRequested && p.checked >= 4) {
                cancelRequested = true
                checker.cancel()
            }
        }
        assertTrue(report.cancelled)
        assertEquals(30, report.total)
        assertTrue("checked only completed batches", report.checked in 4..6)
        assertTrue(report.checked < report.total)
        assertFalse(checker.isRunning)
    }

    @Test
    fun emptyEffectiveListIsRejectedAndStoredReportIsOptional() = runBlocking {
        val checker = HostlistChecker(probe = { _, _ -> Unit })
        var error: Exception? = null
        try {
            checker.run(TextHostlistSource("# only a comment\n"))
        } catch (e: Exception) {
            error = e
        }
        assertTrue(error is IllegalStateException)
        assertFalse(checker.isRunning)
        val dir = File.createTempFile("emptyhostlist", "dir").let { it.delete(); it.mkdirs(); it }
        try {
            assertNull(HostlistCheckFile.load(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}

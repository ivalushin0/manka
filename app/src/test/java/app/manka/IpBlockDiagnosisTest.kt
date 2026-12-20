package app.manka

import app.manka.core.IpBlockDiagnoser
import app.manka.core.IpEndpointObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IpBlockDiagnosisTest {
    @Test
    fun tcpOpenWithBrokenTlsIsReportedAsIpBlock() {
        val info = IpBlockDiagnoser.classify(
            "example.org/page",
            listOf(IpEndpointObservation("203.0.113.7", tcp80 = true, tcp443 = true, tlsHttpOk = false, error = "TLS handshake timeout")),
        )
        assertNotNull(info)
        assertEquals("https://example.org/page", info!!.url)
        assertEquals("example.org", info.host)
        assertEquals("203.0.113.7", info.ip)
        assertEquals(listOf(80, 443), info.ports)
        assertTrue(info.reason.contains("TLS"))
    }

    @Test
    fun closedTcpIsOrdinaryConnectFailureNotIpBlock() {
        assertNull(
            IpBlockDiagnoser.classify("https://example.org/", listOf(IpEndpointObservation("203.0.113.8", error = "TCP timeout"))),
        )
        assertNull(IpBlockDiagnoser.classify("not a url", listOf(IpEndpointObservation("203.0.113.8", tcp443 = true))))
    }

    @Test
    fun workingTlsOrHttpResponseIsNeverIpBlockEvenIfAnotherAddressFails() {
        val good = IpEndpointObservation("203.0.113.9", tcp443 = true, tlsHttpOk = true)
        val bad = IpEndpointObservation("203.0.113.10", tcp443 = true, tlsHttpOk = false, error = "reset")
        assertNull(IpBlockDiagnoser.classify("https://example.org/", listOf(bad, good)))
        assertNull(IpBlockDiagnoser.classify("https://example.org/", listOf(good)))
    }

    @Test
    fun openHttpOnlyPortWithBrokenResponseIsClassifiedWithPort80() {
        val info = IpBlockDiagnoser.classify(
            "http://example.org/",
            listOf(IpEndpointObservation("203.0.113.11", tcp80 = true, tcp443 = false, error = "HTTP reset")),
        )
        assertNotNull(info)
        assertEquals(listOf(80), info!!.ports)
    }

    @Test
    fun urlNormalizationKeepsExistingSchemeAndAddsHttps() {
        assertEquals("https://example.org/a", IpBlockDiagnoser.normalizeUrl("example.org/a"))
        assertEquals("http://example.org/", IpBlockDiagnoser.normalizeUrl(" http://example.org/ "))
        assertEquals("example.org", IpBlockDiagnoser.hostOf("https://EXAMPLE.ORG./path"))
        assertNull(IpBlockDiagnoser.hostOf("ftp://example.org/"))
    }
}

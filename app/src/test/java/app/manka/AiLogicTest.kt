package app.manka

import app.manka.ai.AiCatalog
import app.manka.ai.AiCatalogRepo
import app.manka.ai.AiLogic
import app.manka.ai.AiProvider
import app.manka.ai.AiProviderResult
import app.manka.ai.AiProvidersFile
import app.manka.ai.AiService
import app.manka.ai.AiServicesFile
import app.manka.ai.DnsWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class AiLogicTest {
    @Test
    fun dnsWireBuildsAQueryAndParsesAnAnswer() {
        val q = DnsWire.buildQuery("chatgpt.com", 0x1234)
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        assertEquals(1, q[5].toInt()) // QDCOUNT
        assertEquals(0x00, q[q.size - 4].toInt()) // QTYPE A high byte
        assertEquals(0x01, q[q.size - 3].toInt()) // QTYPE A low byte

        // response: id=0x1234, flags=0x8180, 1 question, 1 answer A 85.137.94.105
        val r = ByteArrayOutputStream()
        r.write(byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00))
        r.write(q, 12, q.size - 12)
        r.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04))
        r.write(byteArrayOf(85, 137.toByte(), 94, 105))
        val p = DnsWire.parse(r.toByteArray(), 0x1234)
        assertEquals(0, p.rcode)
        assertEquals(listOf("85.137.94.105"), p.addresses)

        // wrong id is rejected
        var failed = false
        try {
            DnsWire.parse(r.toByteArray(), 0x9999)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun dnsWireParsesNxdomainAndCnameChain() {
        val r = ByteArrayOutputStream()
        r.write(byteArrayOf(0x00, 0x07, 0x81.toByte(), 0x83.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        val p = DnsWire.parse(r.toByteArray(), 7)
        assertEquals(3, p.rcode)
        assertTrue(p.addresses.isEmpty())

        // question + CNAME answer + A answer; CNAME rdata is a pointer to the question name
        val q = DnsWire.buildQuery("api.openai.com", 0x2222)
        val b = ByteArrayOutputStream()
        b.write(byteArrayOf(0x22, 0x22, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00))
        b.write(q, 12, q.size - 12)
        // answer 1: CNAME -> pointer to offset 12
        b.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x05, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x02, 0xC0.toByte(), 0x0C))
        // answer 2: A 162.159.140.245
        b.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04))
        b.write(byteArrayOf(162.toByte(), 159.toByte(), 140.toByte(), 245.toByte()))
        val parsed = DnsWire.parse(b.toByteArray(), 0x2222)
        assertEquals(listOf("162.159.140.245"), parsed.addresses)
    }

    @Test
    fun coverageRequiresAnAnswerDifferentFromNormalDns() {
        val base = listOf("8.47.69.0", "8.6.112.233")
        assertTrue(AiLogic.isProxyAnswer(listOf("85.137.94.105"), base))
        assertFalse(AiLogic.isProxyAnswer(listOf("8.47.69.0"), base))
        assertFalse(AiLogic.isProxyAnswer(listOf("0.0.0.0"), base))
        assertFalse(AiLogic.isProxyAnswer(emptyList(), base))
        assertFalse(AiLogic.isProxyAnswer(listOf("85.137.94.105"), null))
        assertFalse(AiLogic.isProxyAnswer(listOf("85.137.94.105"), emptyList()))
    }

    @Test
    fun catalogSanitizesDomainsAndDohUrls() {
        val services = AiLogic.sanitizeServices(
            AiServicesFile(
                version = 1,
                services = listOf(
                    AiService(
                        id = "chatgpt", name = "ChatGPT", default = true,
                        domains = listOf("ChatGPT.com.", "bad domain", "0.0.0.0", "api.openai.com"),
                        probeDomains = listOf("chatgpt.com", "bad!"), probeHost = "", probePath = "no-slash", probeMode = "weird",
                    ),
                    AiService(id = "chatgpt", name = "duplicate", domains = listOf("x.com")),
                    AiService(id = "no_domains", name = "empty", domains = listOf("---")),
                    AiService(id = "ok_service", name = "", domains = listOf("a.example.org")),
                ),
            ),
        )
        assertEquals(listOf("chatgpt", "ok_service"), services.map { it.id })
        val cg = services.first()
        assertEquals(listOf("chatgpt.com", "api.openai.com"), cg.domains)
        assertEquals(listOf("chatgpt.com"), cg.probeDomains)
        assertEquals("chatgpt.com", cg.probeHost)
        assertEquals("/", cg.probePath)
        assertEquals("status", cg.probeMode)
        assertEquals("ok_service", services[1].name)

        val providers = AiLogic.sanitizeProviders(
            AiProvidersFile(
                version = 1,
                providers = listOf(
                    AiProvider(id = "good", name = "Good", doh = "https://dns.example.com/dns-query"),
                    AiProvider(id = "bad_http", name = "Bad", doh = "http://dns.example.com/dns-query"),
                    AiProvider(id = "bad_space", name = "Bad", doh = "https://dns.example.com/dns query"),
                    AiProvider(id = "bad_brackets", name = "Bad", doh = "https://x.example/[/a/]"),
                    AiProvider(id = "custom", name = "Reserved", doh = "https://c.example/dns-query"),
                    AiProvider(id = "good", name = "Duplicate", doh = "https://other.example/dns-query"),
                ),
            ),
        )
        assertEquals(listOf("good"), providers.map { it.id })
        assertTrue(AiLogic.validDoh("https://us.geohide.ru/dns-query"))
        assertTrue(AiLogic.validDoh("https://free.pereval.top/dns-query"))
        assertFalse(AiLogic.validDoh("http://1.1.1.1/dns-query"))
        assertFalse(AiLogic.validDoh("https://dns.example.com/dns-query; rm -rf /"))
    }

    @Test
    fun bestProviderIsFastestWorkingWithManualPin() {
        val results = listOf(
            AiProviderResult("slow", ok = true, latencyMs = 500, coverage = 3, total = 3),
            AiProviderResult("dead", ok = false, latencyMs = 10, error = "нет ответа"),
            AiProviderResult("fast", ok = true, latencyMs = 120, coverage = 3, total = 3),
            AiProviderResult("tie", ok = true, latencyMs = 120, coverage = 3, total = 3),
        )
        assertEquals("fast", AiLogic.chooseProvider("gemini", results, null))
        assertEquals("slow", AiLogic.chooseProvider("gemini", results, "slow"))
        assertNull(AiLogic.chooseProvider("gemini", results, "dead"))
        assertNull(AiLogic.chooseProvider("gemini", listOf(results[1]), null))
    }

    @Test
    fun rulesGroupByProviderAndSkipDisabledServices() {
        val services = listOf(
            AiService(id = "chatgpt", name = "ChatGPT", domains = listOf("chatgpt.com", "api.openai.com", "shared.example")),
            AiService(id = "gemini", name = "Gemini", domains = listOf("gemini.google.com", "shared.example")),
            AiService(id = "claude", name = "Claude", domains = listOf("claude.ai")),
        )
        val providers = listOf(
            AiProvider("geohide_us", "GeoHide US", "https://us.geohide.ru/dns-query"),
            AiProvider("dagami", "Dagami", "https://dns.dagami.ru/dns-query"),
            AiProvider("bad", "Bad", "http://bad.example/dns-query"),
        )
        val rules = AiLogic.rules(
            services,
            selected = setOf("chatgpt", "gemini", "claude"),
            chosen = mapOf("chatgpt" to "geohide_us", "gemini" to "dagami", "claude" to "bad"),
            providers = providers,
        )
        val lines = rules.trim().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("[/chatgpt.com/api.openai.com/shared.example/]https://us.geohide.ru/dns-query"))
        assertTrue(lines[1].startsWith("[/gemini.google.com/]https://dns.dagami.ru/dns-query"))
        // disabling a service removes its rule; unknown provider is ignored
        val onlyGemini = AiLogic.rules(services, setOf("gemini"), mapOf("gemini" to "dagami", "chatgpt" to "geohide_us"), providers)
        assertEquals("[/gemini.google.com/shared.example/]https://dns.dagami.ru/dns-query\n", onlyGemini)
        assertEquals("", AiLogic.rules(services, emptySet(), mapOf("chatgpt" to "geohide_us"), providers))
    }

    @Test
    fun plainUdpProviderIsValidAndBecomesPlainRule() {
        assertTrue(AiLogic.validUdp("186.243.168.31"))
        assertTrue(AiLogic.validUdp("186.243.168.31:5353"))
        assertFalse(AiLogic.validUdp("186.243.168.31:0"))
        assertFalse(AiLogic.validUdp("999.1.1.1"))
        assertFalse(AiLogic.validUdp("dns.example.com"))
        val providers = AiLogic.sanitizeProviders(
            AiProvidersFile(providers = listOf(AiProvider(id = "zombiez", name = "Zombiez", doh = "", udp = "186.243.168.31"))),
        )
        assertEquals(listOf("zombiez"), providers.map { it.id })
        val z = providers.single()
        assertEquals("186.243.168.31", AiLogic.endpoint(z))
        assertEquals("186.243.168.31", AiLogic.plainResolverIp(z))
        assertNull(AiLogic.plainResolverIp(AiProvider(id = "doh", name = "DoH", doh = "https://us.geohide.ru/dns-query")))
        val svc = listOf(AiService(id = "gemini", name = "Gemini", domains = listOf("gemini.google.com")))
        assertEquals("[/gemini.google.com/]186.243.168.31\n", AiLogic.rules(svc, setOf("gemini"), mapOf("gemini" to "zombiez"), providers))
    }

    @Test
    fun providerCanBeExcludedFromServicesWhereOnlyTheWebWorks() {
        val providers = AiLogic.sanitizeProviders(
            AiProvidersFile(
                providers = listOf(
                    AiProvider(
                        id = "zombiez", name = "Zombiez", udp = "186.243.168.31",
                        skipServices = listOf(" Gemini ", "bad id", "chatgpt", "gemini", "UPPER"),
                    ),
                ),
            ),
        )
        val z = providers.single()
        // ids are normalized like the rest of the catalog; a syntactically valid unknown id is harmless
        assertEquals(listOf("gemini", "chatgpt", "upper"), z.skipServices)
        assertFalse(AiLogic.supports(z, "gemini"))
        assertFalse(AiLogic.supports(z, "chatgpt"))
        assertTrue(AiLogic.supports(z, "claude"))
        // JSON catalogs omit skipServices: the provider stays usable everywhere until restricted.
        val open = AiProvider(id = "doh", name = "DoH", doh = "https://dns.example/dns-query")
        assertTrue(AiLogic.supports(open, "gemini"))
    }

    @Test
    fun overridesRoundTripAndRejectJunk() {
        val map = mapOf("chatgpt" to "geohide_us", "gemini" to "dagami")
        val text = AiLogic.formatOverrides(map)
        assertEquals(text, AiLogic.formatOverrides(AiLogic.parseOverrides(text)))
        val parsed = AiLogic.parseOverrides("chatgpt=geohide_us\nbad line\ngemini=dagami\n=nan\nX=Y")
        assertEquals(mapOf("chatgpt" to "geohide_us", "gemini" to "dagami"), parsed)
    }

    @Test
    fun builtInCatalogsParse() {
        val services = AiCatalogRepo.parseServices(
            """{"version":1,"services":[{"id":"chatgpt","name":"ChatGPT","default":true,"domains":["chatgpt.com"],"probeHost":"chatgpt.com","probePath":"/cdn-cgi/trace","probeMode":"trace"}]}""",
        )
        assertNotNull(services)
        val parsed = services!!
        assertEquals(1, parsed.size)
        assertEquals(setOf("chatgpt"), AiCatalog(parsed, emptyList()).defaultSelected)
        assertNull(AiCatalogRepo.parseServices("{}"))
        assertNull(AiCatalogRepo.parseServices("not json"))
        assertNull(AiCatalogRepo.parseProviders("""{"version":1,"providers":[{"id":"x","name":"X","doh":"http://bad"}]}"""))
    }
}

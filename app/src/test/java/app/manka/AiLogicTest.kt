package app.manka

import app.manka.ai.AiCatalog
import app.manka.ai.AiCatalogRepo
import app.manka.ai.AiLogic
import app.manka.ai.AiProbe
import app.manka.ai.AiProvider
import app.manka.ai.AiProviderResult
import app.manka.ai.AiProvidersFile
import app.manka.ai.AiService
import app.manka.ai.AiServiceResult
import app.manka.ai.AiServicesFile
import app.manka.ai.AiState
import app.manka.ai.DnsWire
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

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

        // Sticky hysteresis: keeps working current on small jitter, switches on >=35% AND >=350ms win,
        // and immediately fails over when current dies.
        val jitter = listOf(
            AiProviderResult("cur", ok = true, latencyMs = 300, coverage = 3, total = 3),
            AiProviderResult("slightly_faster", ok = true, latencyMs = 220, coverage = 3, total = 3),
        )
        assertEquals("cur", AiLogic.chooseProviderSticky("gemini", jitter, null, "cur"))
        assertEquals("fast", AiLogic.chooseProviderSticky("gemini", results, null, "slow"))
        assertEquals("fast", AiLogic.chooseProviderSticky("gemini", results, null, "dead"))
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

    // ---------------- bundled catalogs (res/raw and the net/ mirrors) ----------------

    private fun repoFile(relative: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        throw AssertionError("$relative not found from ${File("").absolutePath}")
    }

    private fun rawText(name: String): String =
        runCatching { repoFile("app/src/main/res/raw/$name") }.getOrElse { repoFile("src/main/res/raw/$name") }.readText()

    private fun netText(name: String): String = repoFile("net/$name").readText()

    private fun bundledServices(): List<AiService> = AiCatalogRepo.parseServices(rawText("ai_services.json"))!!

    private fun bundledProviders(): List<AiProvider> = AiCatalogRepo.parseProviders(rawText("ai_providers.json"))!!

    @Test
    fun bundledCatalogMatchesDesktopV016() {
        val services = bundledServices()
        val providers = bundledProviders()
        assertEquals(15, services.size)
        assertEquals(16, providers.size)
        val ids = services.map { it.id }
        for (id in listOf(
            "chatgpt", "gemini", "claude", "grok", "copilot", "perplexity", "openrouter", "qwen",
            "cursor", "github_copilot", "adobe_firefly", "midjourney", "suno", "elevenlabs", "notion",
        )) {
            assertTrue("missing service $id", id in ids)
        }
        val byId = providers.associateBy { it.id }
        for ((id, doh) in mapOf(
            "magicinfo" to "https://api.magicinfo.art/dns-query",
            "magicinfo_8443" to "https://api.magicinfo.art:8443/dns-query",
            "dagami_luma" to "https://luma.dagami.ru/dns-query",
            "lunemi" to "https://lunemi.ru/dns-query",
            "xrock_de" to "https://dns2.xrock.cc/dns-query",
            "weave" to "https://dns.weavevpn.com/dns-query",
            "bezmezhau_sync" to "https://sync.bezmezhau.com/dns-query",
        )) {
            assertEquals("provider $id", doh, byId[id]?.doh)
        }
        // MagicDNS stays available for Gemini and Zombiez stays excluded from it.
        assertEquals("https://dns.magicdns.ru/dns-query", byId["magicdns"]?.doh)
        val zombiez = byId.getValue("zombiez")
        assertEquals(listOf("gemini"), zombiez.skipServices)
        assertEquals("186.243.168.31", zombiez.udp)
        assertEquals("", zombiez.doh)
        assertFalse(AiLogic.supports(zombiez, "gemini"))
        assertTrue(AiLogic.supports(zombiez, "chatgpt"))

        val gemini = services.first { it.id == "gemini" }
        assertEquals(63, gemini.domains.size)
        for (key in listOf(
            "ai.studio", "alkalicore-pa.clients6.google.com", "notebooklm.googleapis.com",
            "notebook.google.com", "opal.withgoogle.com", "flowmusic.app",
            "signaler-pa.clients6.google.com", "antigravity-pa.googleapis.com",
        )) {
            assertTrue("missing gemini domain $key", key in gemini.domains)
        }
        for (broad in listOf("google.com", "googleapis.com", "accounts.google.com", "gstatic.com")) {
            assertFalse("broad domain $broad must not be routed", broad in gemini.domains)
        }
        val chatgpt = services.first { it.id == "chatgpt" }
        assertEquals(30, chatgpt.domains.size)
        for (key in listOf(
            "webrtc.chatgpt.com", "operator.chatgpt.com", "sora.chatgpt.com", "tcr9i.chat.openai.com",
            "sora.com", "videos.openai.com", "cdn.auth0.com", "android.apis.google.com",
        )) {
            assertTrue("missing chatgpt domain $key", key in chatgpt.domains)
        }
        for (key in listOf(
            "gemini.google.com", "robinfrontend-pa.googleapis.com", "signaler-pa.googleapis.com",
            "proactivebackend-pa.googleapis.com", "geminiweb-pa.clients6.google.com",
            "appsgenaiserver-pa.clients6.google.com", "generativelanguage.googleapis.com",
        )) {
            assertTrue("missing gemini probe $key", key in gemini.probeDomains)
            assertTrue("missing gemini domain $key", key in gemini.domains)
        }
    }

    @Test
    fun netMirrorsAreIdenticalToTheBundledRawCatalogs() {
        assertEquals(rawText("ai_services.json").trim(), netText("ai-services.json").trim())
        assertEquals(rawText("ai_providers.json").trim(), netText("ai-providers.json").trim())
    }

    // ---------------- catalog version selection ----------------

    @Test
    fun olderCachedCatalogDoesNotHideBundledEntries() {
        val oldServices = """{"version":1,"services":[{"id":"old_only","domains":["old.example"]}]}"""
        val oldProviders = """{"version":3,"providers":[{"id":"old_only","doh":"https://old.example/dns-query"}]}"""
        val services = AiCatalogRepo.selectServices(oldServices, rawText("ai_services.json"))
        val providers = AiCatalogRepo.selectProviders(oldProviders, rawText("ai_providers.json"))
        assertTrue(services.any { it.id == "gemini" })
        assertFalse(services.any { it.id == "old_only" })
        assertTrue(providers.any { it.id == "lunemi" })
        assertTrue(providers.any { it.id == "magicinfo" })
        assertFalse(providers.any { it.id == "old_only" })
        // an equal or newer cached version still wins, so remote updates and retirements keep working
        val newer = """{"version":4,"providers":[{"id":"remote_only","doh":"https://new.example/dns-query"}]}"""
        assertEquals(listOf("remote_only"), AiCatalogRepo.selectProviders(newer, rawText("ai_providers.json")).map { it.id })
        // an invalid or empty cache falls back to the bundled catalog
        assertEquals(services.size, AiCatalogRepo.selectServices("not json", rawText("ai_services.json")).size)
        assertEquals(services.size, AiCatalogRepo.selectServices(null, rawText("ai_services.json")).size)
    }

    @Test
    fun refreshNeverDowngradesTheCatalogVersion() {
        val v2 = AiCatalogRepo.parseServicesFile("""{"version":2,"services":[{"id":"a","domains":["a.example"]}]}""")!!
        val v1 = AiCatalogRepo.parseServicesFile("""{"version":1,"services":[{"id":"b","domains":["b.example"]}]}""")!!
        val v2fixed = AiCatalogRepo.parseServicesFile("""{"version":2,"services":[{"id":"a","domains":["a.example","c.example"]}]}""")!!
        assertFalse(AiCatalogRepo.shouldReplace(v2, v1))
        assertFalse(AiCatalogRepo.shouldReplace(v2, v2))
        assertTrue(AiCatalogRepo.shouldReplace(v2, v2fixed))
        assertTrue(AiCatalogRepo.shouldReplace(v1, v2))
        assertNull(AiCatalogRepo.parseServicesFile(""))
        assertNull(AiCatalogRepo.parseServicesFile(null))
        assertNull(AiCatalogRepo.parseServicesFile("not json"))
        assertNull(AiCatalogRepo.parseServicesFile("""{"version":9,"services":[]}"""))
    }

    // ---------------- check version / effective state ----------------

    @Test
    fun legacySnapshotIsNotCurrentAndSelectsNothing() {
        assertEquals(5, AiLogic.AI_CHECK_VERSION)
        val legacyText = """{"checkedAt":1,"services":[{"serviceId":"chatgpt","results":[{"providerId":"zombiez","ok":true,"latencyMs":1,"coverage":3,"total":3}],"chosen":"zombiez","manual":false}]}"""
        val legacy = Json { ignoreUnknownKeys = true }.decodeFromString(AiState.serializer(), legacyText)
        assertEquals(0, legacy.checkVersion)
        assertFalse(legacy.isCurrent())
        assertFalse(AiLogic.stateIsCurrent(legacy))
        // an old snapshot must not build rules or be shown as a current result
        assertEquals(AiState(), AiLogic.effectiveState(legacy))
        assertTrue(AiLogic.effectiveState(legacy).services.isEmpty())
        // a snapshot of another algorithm version is just as invalid
        assertFalse(AiLogic.stateIsCurrent(legacy.copy(checkVersion = AiLogic.AI_CHECK_VERSION - 1)))
        assertFalse(AiLogic.stateIsCurrent(legacy.copy(checkVersion = AiLogic.AI_CHECK_VERSION + 1)))
        val current = legacy.copy(checkVersion = AiLogic.AI_CHECK_VERSION)
        assertTrue(current.isCurrent())
        assertEquals(current, AiLogic.effectiveState(current))
        val built = AiState(
            checkVersion = AiLogic.AI_CHECK_VERSION,
            checkedAt = 2,
            services = listOf(
                AiServiceResult(
                    serviceId = "chatgpt",
                    results = listOf(AiProviderResult("zombiez", ok = true, latencyMs = 1, coverage = 3, total = 3)),
                    chosen = "zombiez",
                ),
            ),
        )
        assertTrue(built.isCurrent())
        assertEquals("zombiez", built.service("chatgpt")?.chosen)
    }

    // ---------------- auth domains / probe domains ----------------

    @Test
    fun authDomainsFollowTheDesktopRules() {
        assertTrue(AiLogic.isAuthDomain("auth.grok.com"))
        assertTrue(AiLogic.isAuthDomain("prod.authentication.cursor.sh"))
        assertTrue(AiLogic.isAuthDomain("accounts.x.ai"))
        assertTrue(AiLogic.isAuthDomain("login.microsoftonline.com"))
        assertTrue(AiLogic.isAuthDomain("auth0.openai.com"))
        assertTrue(AiLogic.isAuthDomain("auth.openai.com"))
        assertTrue(AiLogic.isAuthDomain("sign-in.example.com"))
        assertTrue(AiLogic.isAuthDomain("auth-eu.example.com"))
        assertTrue(AiLogic.isAuthDomain("login-eu.example.com"))
        assertTrue(AiLogic.isAuthDomain("sso.example.com"))
        assertTrue(AiLogic.isAuthDomain("idp.example.com"))
        assertTrue(AiLogic.isAuthDomain("oauth2.example.com"))
        // static assets of an identity page load directly and must not disqualify a provider
        assertFalse(AiLogic.isAuthDomain("cdn.auth0.com"))
        assertFalse(AiLogic.isAuthDomain("files.oaiusercontent.com"))
        assertFalse(AiLogic.isAuthDomain("static.login.example.com"))
        assertFalse(AiLogic.isAuthDomain("cdn.oaistatic.com"))
        assertFalse(AiLogic.isAuthDomain("assets.grok.com"))
        assertFalse(AiLogic.isAuthDomain("chatgpt.com"))
        assertFalse(AiLogic.isAuthDomain(""))
    }

    @Test
    fun probeDomainsAddAuthEdgesAndDedupe() {
        val byId = bundledServices().associateBy { it.id }
        val chatgpt = AiLogic.probeDomains(byId.getValue("chatgpt"))
        for (key in listOf("chatgpt.com", "api.openai.com", "auth.openai.com", "auth0.openai.com")) {
            assertTrue("missing probe $key", key in chatgpt)
        }
        assertEquals(1, chatgpt.count { it == "chatgpt.com" })
        assertFalse("static auth0 CDN must not be an auth probe", "cdn.auth0.com" in chatgpt)
        assertEquals(5, chatgpt.size)
        val grok = AiLogic.probeDomains(byId.getValue("grok"))
        assertTrue("auth.grok.com" in grok)
        assertEquals(3, grok.size)
        assertTrue("prod.authentication.cursor.sh" in AiLogic.probeDomains(byId.getValue("cursor")))
        assertEquals(7, AiLogic.probeDomains(byId.getValue("gemini")).size)
        // probe host, declared probes and auth aliases of the routing list, normalized and deduplicated
        val custom = AiService(
            id = "x", name = "X",
            domains = listOf("A.Example.", "auth.a.example", "cdn.auth0.com"),
            probeDomains = listOf("a.example"),
            probeHost = "a.example",
        )
        assertEquals(listOf("a.example", "auth.a.example"), AiLogic.probeDomains(custom))
    }

    @Test
    fun proxyIpsSkipSinkholesAndBaselineAnswers() {
        val base = setOf("1.1.1.1")
        assertEquals(
            listOf("2.2.2.2", "3.3.3.3"),
            AiLogic.proxyIps(listOf("0.0.0.0", "1.1.1.1", "2.2.2.2", "2.2.2.2", "::", "3.3.3.3"), base, 3),
        )
        assertEquals(listOf("2.2.2.2"), AiLogic.proxyIps(listOf("2.2.2.2", "3.3.3.3"), base, 1))
        assertTrue(AiLogic.proxyIps(listOf("1.1.1.1", "0.0.0.0"), base, 2).isEmpty())
    }

    @Test
    fun excludedProviderNeverProducesARule() {
        val gemini = listOf(AiService(id = "gemini", name = "Gemini", domains = listOf("gemini.google.com")))
        val zombiez = listOf(AiProvider(id = "zombiez", name = "Zombiez", udp = "186.243.168.31", skipServices = listOf("gemini")))
        assertEquals("", AiLogic.rules(gemini, setOf("gemini"), mapOf("gemini" to "zombiez"), zombiez))
        val chatgpt = listOf(AiService(id = "chatgpt", name = "ChatGPT", domains = listOf("chatgpt.com")))
        assertEquals("[/chatgpt.com/]186.243.168.31\n", AiLogic.rules(chatgpt, setOf("chatgpt"), mapOf("chatgpt" to "zombiez"), zombiez))
    }

    @Test
    fun httpsProbeRejectsInvalidInputWithoutTouchingTheNetwork() {
        assertFalse(AiProbe.httpsProbe("bad domain", "127.0.0.1", "/", "status", "", 50).ok)
        assertFalse(AiProbe.httpsProbe("example.com", "0.0.0.0", "/", "status", "", 50).ok)
        assertFalse(AiProbe.httpsProbe("example.com", "not-an-ip", "/", "status", "", 50).ok)
        assertFalse(AiProbe.httpsProbe("example.com", "1.2.3", "/", "reachable", "", 50).ok)
        assertFalse(AiProbe.httpsProbe("example.com", "999.1.1.1", "/", "reachable", "", 50).ok)
    }
}

package app.manka

import app.manka.autoselect.Fetched
import app.manka.autoselect.SiteDiscovery
import app.manka.autoselect.SiteFetcher
import app.manka.autoselect.SiteScan
import app.manka.autoselect.SiteUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class SiteDiscoveryTest {
    private val base = SiteUrl("https", "example.com", -1, "/", null, null)

    @Test
    fun cleanCandidateHandlesQuotesEntitiesAndUnsafeSchemes() {
        assertEquals("https://cdn.example.com/app.js", SiteScan.cleanCandidate(" 'https://cdn.example.com/app.js',)"))
        assertEquals("/static/app.js", SiteScan.cleanCandidate("/static/app.js\\"))
        assertNull(SiteScan.cleanCandidate("data:image/png;base64,AAAA"))
        assertNull(SiteScan.cleanCandidate("javascript:alert(1)"))
        assertNull(SiteScan.cleanCandidate("mailto:test@example.com"))
        assertNull(SiteScan.cleanCandidate("   "))
    }

    @Test
    fun urlsAreNormalizedAndParsedSafely() {
        assertEquals("https://example.com/path", SiteScan.normalizeUrl("example.com/path#fragment").toString())
        assertEquals("http://example.com/", SiteScan.normalizeUrl("http://example.com/").toString())
        assertFalse(SiteScan.normalizeUrl("example.com").toString().contains("#"))
        var rejected = false
        try { SiteScan.normalizeUrl("javascript:alert(1)") } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        rejected = false
        try { SiteScan.normalizeUrl("   ") } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        assertEquals("/js/app.js", SiteScan.resolve(base, "/js/app.js")?.path)
        assertEquals("https://example.com/static/a.png", SiteScan.resolve(base, "/static/a.png")?.toString()?.replace("/static/a.png", "/static/a.png"))
        assertNull(SiteScan.resolve(base, "data:image/png;base64,AA"))
    }

    @Test
    fun registrableDomainsRespectMultiPartSuffixesAndSharedHosting() {
        assertEquals("example.co.uk", SiteScan.registrableDomain("www.example.co.uk"))
        assertEquals("example.com", SiteScan.registrableDomain("api.example.com"))
        assertEquals("tenant.github.io", SiteScan.registrableDomain("app.tenant.github.io"))
        assertEquals("example.com", SiteScan.broadExternalDomain("cdn.example.com"))
        assertEquals("accounts.google.com", SiteScan.broadExternalDomain("accounts.google.com"))
        assertTrue(SiteScan.sameSite("www.example.com", "example.com"))
        assertFalse(SiteScan.sameSite("notexample.com", "example.com"))
    }

    @Test
    fun trackersAdsAnalyticsAndSchemaUrlsAreIgnored() {
        for (host in listOf(
            "google-analytics.com", "www.google-analytics.com", "stats.g.doubleclick.net", "adsterra.com",
            "www.googletagmanager.com", "static.cloudflareinsights.com", "www.w3.org", "schema.org",
        )) {
            assertTrue("$host must be ignored", SiteScan.ignoredHost(host))
        }
        assertFalse(SiteScan.ignoredHost("example.com"))
        assertTrue(SiteScan.authOrChallengeHost("challenges.cloudflare.com"))
        assertTrue(SiteScan.authOrChallengeHost("login.microsoftonline.com"))
        assertFalse(SiteScan.authOrChallengeHost("example.com"))
    }

    @Test
    fun htmlScanFindsOwnApiAssetsLoginAndSsoButNotTrackersOrForeignAds() {
        val html = """
            <html><head><title> Example &amp; Test </title>
            <script src="https://cdn.example.com/app.js"></script>
            <script src="https://www.googletagmanager.com/gtm.js"></script>
            <script src="https://adsterra.com/pop.js"></script>
            <link rel="stylesheet" href="/assets/site.css">
            <link rel="preload" href="https://example.com/assets/font.woff2">
            <link rel="alternate" href="https://other.example.net/feed">
            <script src="https://accounts.google.com/gsi/client"></script>
            </head><body>
            <img src="https://images.example.com/hero.webp">
            <img src="https://images.example.com/second.webp">
            <iframe src="https://challenges.cloudflare.com/turnstile"></iframe>
            <a href="/account/login?next=/private">Sign in</a>
            <a href="https://accounts.google.com/o/oauth2/v2/auth?client_id=secret">Google</a>
            <a href="https://random-blog.example.org/about">Partner</a>
            <script>window.api = "https:\/\/api.example.com\/v1\/session"; var g = "https://oauth2.googleapis.com/token";</script>
            </body></html>
        """.trimIndent()
        val scan = SiteScan.scanHtml(base, html, "example.com", collectLogins = true)
        assertEquals("Example & Test", SiteScan.titleOf(html))
        val hosts = scan.hostHits.keys
        assertTrue("cdn.example.com" in hosts)
        assertTrue("api.example.com" in hosts)
        assertTrue("images.example.com" in hosts)
        assertTrue("accounts.google.com" in hosts)
        assertTrue("challenges.cloudflare.com" in hosts)
        assertTrue("oauth2.googleapis.com" in hosts)
        assertFalse("www.googletagmanager.com" in hosts)
        assertFalse("adsterra.com" in hosts)
        assertFalse("adsterra.com" in scan.resources.map { it.url.host })
        assertFalse("other.example.net" in hosts)
        assertEquals(listOf("https://example.com/account/login"), scan.loginCandidates.map { it.toString() })
        assertEquals("https://example.com/assets/site.css", scan.resources.first { it.url.path.endsWith("site.css") }.url.toString())
    }

    @Test
    fun scriptScanOnlyKeepsSameSiteAndKnownAuthHosts() {
        val scan = app.manka.autoselect.PageScan()
        SiteScan.scanScriptText(
            """fetch("https://api.example.com/v1"); x("https:\/\/accounts.google.com\/gsi"); y("https://random-tracker.example.net/a"); z("https://doubleclick.net/x")""",
            "example.com", scan,
        )
        assertTrue("api.example.com" in scan.hostHits)
        assertTrue("accounts.google.com" in scan.hostHits)
        assertFalse("random-tracker.example.net" in scan.hostHits)
        assertFalse("doubleclick.net" in scan.hostHits)
    }

    @Test
    fun hostsAndDomainsAreRankedDeduplicatedAndUnrelatedThirdPartiesExcluded() {
        val html = """
            <script src="/app.js"></script><img src="https://images.example.com/a.png">
            <iframe src="https://login.microsoftonline.com/common"></iframe>
            <img src="https://random-foreign.example.org/ad.png">
        """.trimIndent()
        val scan = SiteScan.scanHtml(base, html, "example.com", collectLogins = true)
        val hosts = SiteScan.buildHosts(scan, setOf("www.example.com"), "www.example.com", "example.com")
        assertEquals("www.example.com", hosts.first())
        assertTrue("example.com" in hosts)
        assertTrue("images.example.com" in hosts)
        assertTrue("login.microsoftonline.com" in hosts)
        assertFalse("random-foreign.example.org" in hosts)
        assertEquals(hosts.size, hosts.distinct().size)
        val domains = SiteScan.buildDomains(hosts, "www.example.com", "example.com")
        assertEquals("example.com", domains.first())
        assertEquals(domains.size, domains.distinct().size)
        assertFalse("images.example.com" in domains) // own subdomains are covered by the apex domain
        // A dedicated login parent is normalized to its apex; broad shared platforms stay exact.
        assertTrue("microsoftonline.com" in domains)
        assertFalse("microsoft.com" in domains)
        assertFalse("google.com" in domains)
    }

    @Test
    fun directPageProducesCompleteDiscoveryWithoutArchive() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val html = """
            <html><head><title>Demo Service</title><script src="/static/app.js"></script></head>
            <body><a href="/login">Login</a><img src="https://cdn.example.com/pic.png"></body></html>
        """.trimIndent()
        val fetcher = SiteFetcher { url, _, _ ->
            seen.add(url)
            when {
                url.endsWith("/static/app.js") -> Fetched(url, "fetch('https://api.example.com/v1/me')")
                url.contains("example.com") -> Fetched(url, html)
                else -> null
            }
        }
        val result = SiteDiscovery(fetcher).discoverBlocking("demo.example.com")
        assertTrue(result.isSuccess)
        val site = result.getOrThrow()
        assertFalse(site.partial)
        assertTrue(site.sources.contains("direct"))
        assertFalse(site.sources.contains("archive"))
        assertEquals("Demo Service", site.title)
        assertTrue("demo.example.com" in site.hosts)
        assertTrue("example.com" in site.domains)
        assertTrue("api.example.com" in site.hosts)
        assertEquals(1, site.hosts.count { it == "api.example.com" })
        assertTrue(site.targets.contains("https://demo.example.com/login"))
        assertTrue(site.targets.isNotEmpty())
        assertFalse(site.sources.contains("archive"))
        assertFalse(site.sources.contains("dns"))
        assertFalse(site.sources.contains("ct"))
        assertTrue(seen.any { it == "https://demo.example.com/static/app.js" })
    }

    @Test
    fun archiveFallbackIsPartialAndMarkedWithSource() {
        val archiveHtml = "<html><head><title>Archived</title><script src=\"/app.js\"></script></head><body>archived snapshot</body></html>"
        val fetcher = SiteFetcher { url, _, _ ->
            when {
                url.startsWith("https://web.archive.org/web/20261201000000id_/") -> Fetched(url, archiveHtml)
                url.startsWith("https://archive.org/wayback/available") ->
                    Fetched(url, """{"archived_snapshots":{"closest":{"available":true,"status":"200","timestamp":"20261201000000"}}}""")
                url.startsWith("https://web.archive.org/web/20261201000000id_/https://blocked.example/") -> Fetched(url, archiveHtml)
                else -> null
            }
        }
        val site = SiteDiscovery(fetcher).discoverBlocking("blocked.example", 4).getOrThrow()
        assertTrue(site.partial)
        assertTrue(site.sources.contains("archive"))
        assertFalse(site.sources.contains("direct"))
        assertEquals("Archived", site.title)
        assertTrue("blocked.example" in site.domains)
    }

    @Test
    fun passiveDnsEnrichesBlockedPageAndNeverThrows() {
        val fetcher = SiteFetcher { url, _, _ ->
            when {
                url.startsWith("https://api.hackertarget.com/hostsearch/") ->
                    Fetched(url, "api.blocked.example,203.0.113.1\ncdn.blocked.example,203.0.113.2\nevil.other.example,203.0.113.3\n")
                url.startsWith("https://api.certspotter.com/") -> null
                else -> null
            }
        }
        val site = SiteDiscovery(fetcher).discoverBlocking("blocked.example", 4).getOrThrow()
        assertTrue(site.partial)
        assertTrue("dns" in site.sources)
        assertTrue("blocked.example" in site.hosts)
        assertTrue("api.blocked.example" in site.hosts)
        assertTrue("cdn.blocked.example" in site.hosts)
        assertFalse("evil.other.example" in site.hosts)
        assertNotNull(SiteScan.parseAbsolute("https://blocked.example/"))
        assertTrue(site.targets.all { it.startsWith("https://") })
    }
}

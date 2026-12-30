package app.manka.autoselect

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder

/**
 * The hosts a site actually needs for its page and sign-in flow.
 *
 * A blocked landing page cannot be fetched from the user's ISP, yet the user still needs the full
 * domain set before a service profile can bypass it. Discovery therefore combines several sources:
 *
 * 1. the live page (and same-site login/signup pages) when reachable;
 * 2. the latest Internet Archive snapshot of the page when the live request is blocked, times out
 *    or returns a challenge;
 * 3. scripts/forms of those pages, plus passive DNS/CT names when no page HTML can be read at all.
 *
 * Only resource-bearing URLs are treated as required hosts. Plain navigation links, ad networks and
 * trackers are ignored so one adult/tube page cannot pull dozens of unrelated brands or ad CDNs
 * into a service profile.
 *
 * Port of `manka-core/src/discover.rs` (desktop v0.16.0). The scanning rules are pure functions in
 * [SiteScan] so they can be unit tested without any network; the network itself is the injectable
 * [SiteFetcher].
 */
@Serializable
data class DiscoveredSite(
    val url: String = "",
    val title: String = "",
    val hosts: List<String> = emptyList(),
    val targets: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    /** No live/archive HTML could be read: only the apex/seed host plus passive DNS/CT names. */
    val partial: Boolean = true,
    /** Content sources actually used: direct, archive, login, scripts, dns, ct. */
    val sources: List<String> = emptyList(),
    /** Same-site login/signup/account URLs found on the page (without query). */
    @SerialName("login_urls") val loginUrls: List<String> = emptyList(),
)

/** One successful fetch: the URL the redirects ended at and the (bounded) body as text. */
data class Fetched(val url: String, val text: String)

/**
 * The network behind discovery. Returns null for anything that is not a readable 2xx response
 * (blocked, timeout, challenge, DNS failure); it must never throw for a network problem.
 */
fun interface SiteFetcher {
    fun fetch(url: String, limit: Int, timeoutSec: Int): Fetched?
}

/** Blocking [SiteFetcher] on [HttpURLConnection]: manual redirects, bounded body, no exceptions. */
class HttpSiteFetcher(private val socksPort: Int? = null) : SiteFetcher {

    /**
     * Hosts observed in `Location` redirect headers, including hops whose target subsequently timed
     * out or was blocked (e.g. `www.pornhub.com` -> `301 Location: https://rt.pornhub.org/`).
     */
    val redirectHosts: MutableSet<String> = java.util.Collections.synchronizedSet(linkedSetOf())

    override fun fetch(url: String, limit: Int, timeoutSec: Int): Fetched? {
        var current = url
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            val conn = open(current, timeoutSec) ?: return null
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                    if (location.isNullOrBlank()) return null
                    val base = SiteScan.parseAbsolute(current) ?: return null
                    val next = SiteScan.resolve(base, location) ?: return null
                    if (!SiteScan.ignoredHost(next.host)) redirectHosts.add(next.host)
                    current = next.toString()
                    hops++
                    continue
                }
                if (code !in 200..299) return null
                val text = readLimited(conn, limit) ?: return null
                return Fetched(current, text)
            } catch (e: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun open(url: String, timeoutSec: Int): HttpURLConnection? = try {
        val u = URL(url)
        val c = (if (socksPort != null) {
            u.openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
        } else {
            u.openConnection()
        }) as HttpURLConnection
        c.connectTimeout = timeoutSec * 1000
        c.readTimeout = timeoutSec * 1000
        c.instanceFollowRedirects = false
        c.useCaches = false
        c.setRequestProperty("Connection", "close")
        c.setRequestProperty("Accept-Encoding", "identity")
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("User-Agent", USER_AGENT)
        c
    } catch (e: Exception) {
        null
    }

    private fun readLimited(conn: HttpURLConnection, limit: Int): String? = try {
        val input = conn.inputStream ?: return null
        val out = ByteArrayOutputStream()
        input.use { stream ->
            val buf = ByteArray(16 * 1024)
            var read = 0
            while (read < limit) {
                val n = stream.read(buf, 0, minOf(buf.size, limit - read))
                if (n < 0) break
                out.write(buf, 0, n)
                read += n
            }
        }
        if (out.size() == 0) null else String(out.toByteArray(), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val MAX_REDIRECTS = 8
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    }
}

/**
 * Minimal http(s) URL. No DNS, no `java.net.URL` (deprecated constructors, blocking equals) and
 * tolerant like the desktop `url` crate, so a malformed attribute can never throw.
 */
data class SiteUrl(
    val scheme: String,
    val host: String,
    val port: Int = -1,
    val path: String = "/",
    val query: String? = null,
    val fragment: String? = null,
) {
    fun withoutQuery(): SiteUrl = copy(query = null, fragment = null)

    private val defaultPort: Boolean
        get() = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)

    override fun toString(): String = buildString {
        append(scheme).append("://").append(host)
        if (port != -1 && !defaultPort) append(':').append(port)
        append(if (path.isEmpty()) "/" else path)
        if (query != null) append('?').append(query)
        if (fragment != null) append('#').append(fragment)
    }
}

enum class ResourceKind { Script, High, Low }

data class Resource(val kind: ResourceKind, val url: SiteUrl)

/** What one page contributed: resources, login candidates and host hit counters. */
class PageScan {
    val resources = mutableListOf<Resource>()
    val scripts = mutableListOf<SiteUrl>()
    val loginCandidates = mutableListOf<SiteUrl>()
    val hostHits = sortedMapOf<String, Int>()
    val highHosts = sortedSetOf<String>()

    fun addResource(kind: ResourceKind, url: SiteUrl, apex: String) {
        val host = url.host
        if (SiteScan.ignoredHost(host)) return
        if (!SiteScan.isIpLiteral(host)) {
            hostHits[host] = (hostHits[host] ?: 0) + 1
            if (kind != ResourceKind.Low || SiteScan.sameSite(host, apex) || SiteScan.authOrChallengeHost(host)) {
                highHosts.add(host)
            }
        }
        if (kind == ResourceKind.Script) scripts.add(url)
        resources.add(Resource(kind, url))
    }

    fun addInlineHost(url: SiteUrl, apex: String) {
        val host = url.host
        if (SiteScan.ignoredHost(host)) return
        if (SiteScan.sameSite(host, apex)) {
            // Inline JS often contains locale/share links. Keep the hit count (for a login-related
            // subdomain name) but do not mark every regional alias as a high-signal target host.
            hostHits[host] = (hostHits[host] ?: 0) + 1
        } else if (SiteScan.authOrChallengeHost(host)) {
            hostHits[host] = (hostHits[host] ?: 0) + 1
            highHosts.add(host)
        }
    }

    fun merge(other: PageScan) {
        resources.addAll(other.resources)
        scripts.addAll(other.scripts)
        for (url in other.loginCandidates) {
            if (loginCandidates.none { it.toString() == url.toString() }) loginCandidates.add(url)
        }
        for ((host, n) in other.hostHits) hostHits[host] = (hostHits[host] ?: 0) + n
        highHosts.addAll(other.highHosts)
    }
}

/** Pure, network-free discovery rules: URL handling, HTML scanning, host classification. */
object SiteScan {

    const val HTML_LIMIT = 2_500_000
    const val SCRIPT_LIMIT = 512 * 1024
    const val API_LIMIT = 512 * 1024
    const val MAX_TARGETS = 40
    const val MAX_DOMAINS = 80
    const val MAX_HOSTS = 80
    const val MAX_SCRIPTS = 6
    const val MAX_LOGIN_PAGES = 2
    const val MAX_LOGIN_TARGETS = 8
    const val MIN_TIMEOUT_SEC = 4

    private val SCHEME_RE = Regex("^[a-zA-Z][a-zA-Z0-9+.\\-]*:")
    private val WS_RE = Regex("\\s+")
    private val HOST_RE = Regex("^[A-Za-z0-9.\\-]+$")

    private val TAG_RE = Regex(
        "(?is)<(script|link|img|source|video|audio|iframe|embed|object|form|input)\\b[^>]*>",
    )
    private val ATTR_RE = Regex(
        """(?is)\b(src|href|poster|data-src|data-url|data-original|action|srcset)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
    )
    private val ANCHOR_RE = Regex(
        """(?is)<a\b[^>]*\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))[^>]*>""",
    )
    private val CSS_RE = Regex("""(?is)url\(\s*['"]?([^'")\s]+)""")
    private val SCRIPT_BODY_RE = Regex("(?is)<script\\b[^>]*>(.*?)</script>")
    private val ABS_RE = Regex("""(?i)https?://[^\s"'<>\\]+""")
    private val ESCAPED_RE = Regex("""(?i)https?:\\/\\/[^\s"'<>]+""")
    private val TITLE_RE = Regex("(?is)<title[^>]*>(.*?)</title>")

    private val LINK_SKIP_RELS = listOf(
        "canonical", "alternate", "dns-prefetch", "preconnect", "author", "publisher", "amphtml",
    )

    private val IGNORED_HOSTS = listOf(
        // analytics / error reporting
        "google-analytics.com",
        "googletagmanager.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "hotjar.com",
        "sentry.io",
        "segment.io",
        "cloudflareinsights.com",
        "newrelic.com",
        "bugsnag.com",
        "scorecardresearch.com",
        "quantserve.com",
        "moatads.com",
        "adsafeprotected.com",
        // ad networks / popunders
        "trafficjunky.net",
        "trafficjunky.com",
        "exoclick.com",
        "exosrv.com",
        "juicyads.com",
        "adsterra.com",
        "popads.net",
        "propellerads.com",
        "onclickads.net",
        "mgid.com",
        "taboola.com",
        "outbrain.com",
        "criteo.com",
        "criteo.net",
        "adnxs.com",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "smartadserver.com",
        "amazon-adsystem.com",
        "flffetre.net",
        "stickyadstv.com",
        "yieldmo.com",
        // rating labels and schema URLs are not network dependencies
        "rtalabel.org",
        "w3.org",
        "schema.org",
    )

    private val AUTH_SUFFIXES = listOf(
        "accounts.google.com",
        "accounts.youtube.com",
        "apis.google.com",
        "challenges.cloudflare.com",
        "turnstile.cloudflare.com",
        "hcaptcha.com",
        "recaptcha.net",
        "arkoselabs.com",
        "funcaptcha.com",
        "auth0.com",
        "okta.com",
        "onelogin.com",
        "microsoftonline.com",
        "login.microsoftonline.com",
        "login.live.com",
        "appleid.apple.com",
        "discord.com",
        "discordapp.com",
        "x.com",
        "twitter.com",
        "facebook.com",
        "github.com",
        "gitlab.com",
        "id.twitch.tv",
        "passport.twitch.tv",
        "oauth.telegram.org",
        "oauth2.googleapis.com",
        "telegram.org",
        "steamcommunity.com",
        "accounts.spotify.com",
        "linkedin.com",
        "oauth.vk.com",
        "oauth.yandex.ru",
        "auth.services.adobe.com",
        "adobelogin.com",
    )

    private val TWO_PART_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "com.au", "net.au", "co.jp", "co.kr", "com.br", "com.cn",
        "com.tw", "com.tr", "com.mx", "com.ar", "com.sg", "com.hk", "co.in", "co.nz", "co.za",
        "com.ua", "co.il",
    )

    private val SHARED_HOSTING_SUFFIXES = listOf(
        "github.io",
        "gitlab.io",
        "pages.dev",
        "workers.dev",
        "vercel.app",
        "netlify.app",
        "herokuapp.com",
        "appspot.com",
        "blogspot.com",
        "wordpress.com",
        "wixsite.com",
        "myshopify.com",
        "webflow.io",
        "squarespace.com",
        "cloudfront.net",
        "s3.amazonaws.com",
    )

    private val BROAD_PLATFORMS = setOf(
        "google.com",
        "googleapis.com",
        "gstatic.com",
        "youtube.com",
        "googlevideo.com",
        "googleusercontent.com",
        "facebook.com",
        "fbcdn.net",
        "instagram.com",
        "x.com",
        "twitter.com",
        "discord.com",
        "discordapp.com",
        "discord.gg",
        "microsoft.com",
        "live.com",
        "office.com",
        "apple.com",
        "icloud.com",
        "amazon.com",
        "amazonaws.com",
        "cloudflare.com",
        "akamai.net",
        "akamaized.net",
        "fastly.net",
        "github.com",
        "githubusercontent.com",
        "gitlab.com",
        "jsdelivr.net",
        "unpkg.com",
    )

    private val LOGIN_EXACT = setOf(
        "login", "signin", "sign-in", "sign_in", "signup", "sign-up", "sign_up", "register",
        "registration", "account", "accounts", "authenticate", "authentication", "oauth", "oauth2",
        "authorize", "sso", "auth", "session", "sessions", "forgot", "reset-password",
        "reset_password",
    )

    private val LOGIN_PREFIXES = listOf(
        "login.", "login_", "login-", "signin.", "signin_", "signin-", "signup.", "signup_",
        "signup-", "sign_up", "wp-login", "oauth2", "authorize",
    )

    private val PRIORITY_KEYWORDS = listOf(
        "login", "signin", "sign-in", "signup", "account", "auth", "sso", "oauth", "passport",
        "identity", "secure", "checkout", "pay",
    )

    private val SSO_MARKERS: List<Pair<List<String>, List<String>>> = listOf(
        listOf("accounts.google.com", "ssogoogle", "google_signin", "google signin", "gsi/client")
            to listOf("accounts.google.com", "apis.google.com"),
        listOf("ssodiscord", "discord.com/oauth", "discord.com/api/oauth", "discordapp.com/oauth")
            to listOf("discord.com"),
        listOf("ssoxsignin", "x.com/i/oauth", "twitter.com/i/oauth", "api.twitter.com/oauth")
            to listOf("x.com"),
        listOf("ssofacebook", "connect.facebook.net", "facebook.com/v") to listOf("facebook.com"),
        listOf("appleid.apple.com", "apple_signin") to listOf("appleid.apple.com"),
        listOf(
            "login.microsoftonline.com", "login.live.com", "msal-browser", "msal.min.js", "msal.js",
            "msauth",
        ) to listOf("login.microsoftonline.com", "login.live.com"),
        listOf("github.com/login/oauth", "github.com/apps/") to listOf("github.com"),
        listOf("gitlab.com/oauth") to listOf("gitlab.com"),
        listOf("oauth.telegram.org", "telegram-widget.js", "telegram-login")
            to listOf("oauth.telegram.org", "telegram.org"),
        listOf("steamcommunity.com/openid", "steampowered.com/openid") to listOf("steamcommunity.com"),
        listOf("id.twitch.tv/oauth2", "passport.twitch.tv") to listOf("id.twitch.tv", "passport.twitch.tv"),
        listOf("accounts.spotify.com") to listOf("accounts.spotify.com"),
        listOf("patreon.com/oauth") to listOf("patreon.com"),
        listOf("linkedin.com/oauth") to listOf("linkedin.com"),
        listOf("oauth.vk.com") to listOf("oauth.vk.com"),
        listOf("oauth.yandex.ru") to listOf("oauth.yandex.ru"),
        listOf("challenges.cloudflare.com") to listOf("challenges.cloudflare.com"),
        listOf("hcaptcha.com") to listOf("hcaptcha.com"),
        listOf("recaptcha.net") to listOf("recaptcha.net"),
        listOf("google.com/recaptcha") to listOf("www.google.com"),
        listOf("arkoselabs.com") to listOf("arkoselabs.com"),
        listOf("funcaptcha.com") to listOf("funcaptcha.com"),
    )

    // ---------------------------------------------------------------- URLs

    /** Parses an absolute http(s) URL; null for anything else (bad scheme, no host). */
    fun parseAbsolute(raw: String): SiteUrl? {
        val text = raw.trim()
        val schemeEnd = text.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = text.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return null
        var rest = text.substring(schemeEnd + 3)
        var fragment: String? = null
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            fragment = rest.substring(hash + 1)
            rest = rest.substring(0, hash)
        }
        var query: String? = null
        val q = rest.indexOf('?')
        if (q >= 0) {
            query = rest.substring(q + 1)
            rest = rest.substring(0, q)
        }
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else "/"
        val at = authority.lastIndexOf('@')
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        if (hostPort.isEmpty()) return null
        var host: String
        var port = -1
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            host = hostPort.substring(0, close + 1)
            val after = hostPort.substring(close + 1)
            if (after.startsWith(":")) port = after.substring(1).toIntOrNull() ?: return null
        } else {
            val colon = hostPort.indexOf(':')
            if (colon >= 0) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1).toIntOrNull() ?: return null
            } else {
                host = hostPort
            }
        }
        if (host.isEmpty()) return null
        return SiteUrl(scheme, host.lowercase(), port, normalizePath(path), query, fragment)
    }

    private fun normalizePath(path: String): String {
        if (path.isEmpty()) return "/"
        if (!path.contains("/.")) return if (path.startsWith("/")) path else "/$path"
        val out = ArrayList<String>()
        val trailingSlash = path.endsWith("/") || path.endsWith("/.") || path.endsWith("/..")
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out.add(seg)
            }
        }
        var result = "/" + out.joinToString("/")
        if (trailingSlash && !result.endsWith("/")) result += "/"
        return result
    }

    /** The user input: adds https:// when missing, rejects non-http(s) and hostless input. */
    fun normalizeUrl(raw: String): SiteUrl {
        val text = raw.trim()
        if (text.isEmpty()) throw IllegalArgumentException("Введите адрес сайта")
        val schemeMatch = SCHEME_RE.find(text)
        val withScheme = if (schemeMatch != null && text.startsWith("//", schemeMatch.value.length)) {
            val scheme = schemeMatch.value.dropLast(1).lowercase()
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("Поддерживаются только http и https")
            }
            text
        } else {
            val possible = schemeMatch?.value?.dropLast(1)?.lowercase().orEmpty()
            if (possible in setOf("javascript", "data", "blob", "file", "ftp", "ftps", "mailto", "tel", "about", "view-source")) {
                throw IllegalArgumentException("Поддерживаются только http и https")
            }
            "https://$text"
        }
        val url = parseAbsolute(withScheme) ?: throw IllegalArgumentException("Некорректный адрес: $text")
        val host = url.host
        if (host.isEmpty()) throw IllegalArgumentException("В адресе нет домена")
        if (!host.startsWith("[") && !HOST_RE.matches(host)) {
            throw IllegalArgumentException("Некорректный адрес: $text")
        }
        return url.copy(fragment = null)
    }

    /** Resolves a raw attribute value against [base]; the fragment is always dropped. */
    fun resolve(base: SiteUrl, raw: String): SiteUrl? {
        val candidate = cleanCandidate(raw) ?: return null
        val lower = candidate.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return parseAbsolute(candidate)?.copy(fragment = null)
        }
        if (SCHEME_RE.containsMatchIn(candidate.takeWhile { it != '/' })) return null
        if (candidate.startsWith("//")) {
            return parseAbsolute("${base.scheme}:$candidate")?.copy(fragment = null)
        }
        var rest = candidate
        val hash = rest.indexOf('#')
        if (hash >= 0) rest = rest.substring(0, hash)
        var query: String? = null
        val q = rest.indexOf('?')
        if (q >= 0) {
            query = rest.substring(q + 1)
            rest = rest.substring(0, q)
        }
        val path = when {
            rest.isEmpty() -> base.path
            rest.startsWith("/") -> rest
            else -> {
                val dir = base.path.substringBeforeLast('/', "")
                val prefix = if (dir.isEmpty()) "/" else dir.trimEnd('/')
                "$prefix/$rest"
            }
        }
        return SiteUrl(base.scheme, base.host, base.port, normalizePath(path), query, null)
    }

    /** Start URL plus its www/apex variants; the order is the direct-fetch preference. */
    fun candidateUrls(start: SiteUrl): List<SiteUrl> {
        val host = start.host
        val apex = registrableDomain(host)
        val out = mutableListOf(start)
        fun push(url: SiteUrl?) {
            if (url != null && out.none { it.toString() == url.toString() }) out.add(url)
        }
        val altHost = if (host.startsWith("www.")) host.removePrefix("www.") else "www.$host"
        push(parseAbsolute("https://$altHost/"))
        if (apex != host) push(parseAbsolute("https://$apex/"))
        if (apex != "www.$apex") push(parseAbsolute("https://www.$apex/"))
        while (out.size > 4) out.removeAt(out.size - 1)
        return out
    }

    fun decodeEntities(value: String): String = value
        .replace("&amp;", "&")
        .replace("&#x2F;", "/")
        .replace("&#47;", "/")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#124;", "|")
        .replace("&nbsp;", " ")
        .replace("&laquo;", "«")
        .replace("&raquo;", "»")
        .replace("&ndash;", "–")
        .replace("&mdash;", "—")
        .replace("\\/", "/")

    fun cleanCandidate(value: String): String? {
        var text = decodeEntities(value.trim()).trim()
        while (text.isNotEmpty() && (text[0] == '"' || text[0] == '\'' || text[0] == '\\')) {
            text = text.substring(1)
        }
        while (text.isNotEmpty() && text.last() in TRAILING_JUNK) text = text.dropLast(1)
        text = text.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase()
        if (text.startsWith("#") ||
            lower.startsWith("data:") ||
            lower.startsWith("blob:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("mailto:") ||
            lower.startsWith("tel:") ||
            lower.startsWith("about:")
        ) {
            return null
        }
        return text
    }

    private val TRAILING_JUNK = charArrayOf(')', ']', ',', ';', '"', '\'', '\\')

    // ---------------------------------------------------------------- hosts

    fun ignoredHost(host: String): Boolean = matchesSuffix(host, IGNORED_HOSTS)

    /** Login/captcha/SSO dependencies that stay even when a third-party URL appears only once. */
    fun authOrChallengeHost(host: String): Boolean = matchesSuffix(host, AUTH_SUFFIXES)

    private fun matchesSuffix(host: String, suffixes: List<String>): Boolean {
        if (host.isEmpty()) return false
        return suffixes.any { suffix -> host == suffix || host.endsWith(".$suffix") }
    }

    fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: 999) <= 255
        }
    }

    private fun sharedHostingSuffix(host: String): String? = SHARED_HOSTING_SUFFIXES.firstOrNull { suffix ->
        host.length > suffix.length + 1 && host.endsWith(".$suffix")
    }

    /** The registrable domain (eTLD+1 approximation); shared hosting keeps the tenant label. */
    fun registrableDomain(host: String): String {
        val h = host.trimEnd('.').lowercase()
        if (h.isEmpty()) return h
        if (isIpLiteral(h)) return h
        val shared = sharedHostingSuffix(h)
        if (shared != null) {
            val prefix = h.substring(0, h.length - shared.length - 1)
            val label = prefix.substringAfterLast('.', "")
            return if (label.isNotEmpty()) "$label.$shared" else shared
        }
        val labels = h.split('.').filter { it.isNotEmpty() }
        if (labels.size < 3) return h
        val tail2 = labels[labels.size - 2] + "." + labels[labels.size - 1]
        val take = if (tail2 in TWO_PART_SUFFIXES) 3 else 2
        if (labels.size <= take) return h
        return labels.takeLast(take).joinToString(".")
    }

    /** External platforms where broadening to the registrable domain would swallow unrelated services. */
    fun broadExternalDomain(host: String): String {
        val base = registrableDomain(host)
        return if (base in BROAD_PLATFORMS || sharedHostingSuffix(host) != null) host else base
    }

    fun normalizeHost(raw: String): String? {
        val host = raw.trim().trimEnd('.').lowercase()
        if (host.isEmpty() || host.length > 253 || !host.contains('.')) return null
        if (isIpLiteral(host)) return null
        if (!host.all { (it in 'a'..'z') || (it in '0'..'9') || it == '.' || it == '-' }) return null
        val labels = host.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 || it.startsWith('-') || it.endsWith('-') }) return null
        return host
    }

    fun sameSite(host: String, apex: String): Boolean = host == apex || host.endsWith(".$apex")

    fun hostPriority(host: String, seedHost: String, apex: String): Int = when {
        host == seedHost -> 0
        host == apex -> 1
        host == "www.$apex" -> 2
        authOrChallengeHost(host) -> 3
        PRIORITY_KEYWORDS.any { host.contains(it) } -> 4
        sameSite(host, apex) -> 5
        else -> 6
    }

    fun loginPath(path: String): Boolean {
        val segments = path.lowercase().split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        if (segments.any { it.contains("logout") || it.contains("signout") || it.contains("sign-out") }) {
            return false
        }
        return segments.any { seg ->
            seg in LOGIN_EXACT || LOGIN_PREFIXES.any { prefix -> seg.startsWith(prefix) }
        }
    }

    fun titleOf(html: String): String {
        val raw = TITLE_RE.find(html)?.groupValues?.getOrNull(1) ?: return ""
        val text = decodeEntities(raw).split(WS_RE).filter { it.isNotEmpty() }.joinToString(" ")
        return if (text.isEmpty()) "" else text.take(120)
    }

    // ---------------------------------------------------------------- scanning

    fun scanHtml(base: SiteUrl, html: String, apex: String, collectLogins: Boolean): PageScan {
        val scan = PageScan()
        for (tagMatch in TAG_RE.findAll(html)) {
            val full = tagMatch.value
            val tag = tagMatch.groupValues[1].lowercase()
            if (tag == "link") {
                val lower = full.lowercase()
                if (LINK_SKIP_RELS.any { rel ->
                        lower.contains("rel=\"$rel\"") ||
                            lower.contains("rel='$rel'") ||
                            lower.contains("rel=$rel")
                    }
                ) {
                    continue
                }
            }
            for (attr in ATTR_RE.findAll(full)) {
                val name = attr.groupValues[1].lowercase()
                val raw = attr.groupValues[2]
                    .ifEmpty { attr.groupValues[3].ifEmpty { attr.groupValues[4] } }
                val candidates: List<String> = if (name == "srcset") {
                    raw.split(',').mapNotNull { part ->
                        part.trim().split(WS_RE).firstOrNull { token -> token.isNotEmpty() }
                    }
                } else {
                    listOf(raw)
                }
                for (candidate in candidates) {
                    val url = resolve(base, candidate) ?: continue
                    if (collectLogins && tag == "form" && name == "action" &&
                        loginPath(url.path) && sameSite(url.host, apex)
                    ) {
                        addLoginCandidate(scan, url)
                    }
                    val kind = when {
                        tag == "script" && name == "src" -> ResourceKind.Script
                        tag == "script" -> ResourceKind.Low
                        tag == "form" && name == "action" -> ResourceKind.High
                        tag == "iframe" && name == "src" -> ResourceKind.High
                        tag == "embed" && name == "src" -> ResourceKind.High
                        tag == "object" && name == "data" -> ResourceKind.High
                        tag == "link" -> ResourceKind.High
                        tag == "img" && (name == "src" || name == "srcset" || name == "data-src") ->
                            ResourceKind.Low
                        else -> ResourceKind.Low
                    }
                    scan.addResource(kind, url, apex)
                }
            }
        }

        for (css in CSS_RE.findAll(html)) {
            val url = resolve(base, css.groupValues[1]) ?: continue
            scan.addResource(ResourceKind.Low, url, apex)
        }

        for (script in SCRIPT_BODY_RE.findAll(html)) {
            val body = script.groupValues[1]
            for (m in ABS_RE.findAll(body)) {
                val url = resolve(base, m.value) ?: continue
                scan.addInlineHost(url, apex)
            }
            for (m in ESCAPED_RE.findAll(body)) {
                val url = resolve(base, m.value.replace("\\/", "/")) ?: continue
                scan.addInlineHost(url, apex)
            }
        }

        if (collectLogins) {
            for (anchor in ANCHOR_RE.findAll(html)) {
                val raw = anchor.groupValues[1]
                    .ifEmpty { anchor.groupValues[2].ifEmpty { anchor.groupValues[3] } }
                val url = resolve(base, raw) ?: continue
                if (!loginPath(url.path)) continue
                val host = url.host
                if (sameSite(host, apex)) {
                    addLoginCandidate(scan, url)
                } else if (authOrChallengeHost(host) || !ignoredHost(host)) {
                    // External OAuth link: remember the provider host, never probe it as a login
                    // page (its URL carries one-time query params).
                    if (scan.hostHits[host] == null) scan.hostHits[host] = 1
                    scan.highHosts.add(host)
                }
            }
        }

        detectSsoHosts(html.lowercase(), scan)
        return scan
    }

    private fun addLoginCandidate(scan: PageScan, url: SiteUrl) {
        val clean = url.withoutQuery()
        if (scan.loginCandidates.none { it.toString() == clean.toString() }) {
            scan.loginCandidates.add(clean)
        }
    }

    /** Third-party identity SDKs/widgets that never appear as a plain `<a href>`. */
    fun detectSsoHosts(htmlLower: String, scan: PageScan) {
        fun push(host: String) {
            val normalized = normalizeHost(host) ?: return
            if (ignoredHost(normalized)) return
            if (scan.hostHits[normalized] == null) scan.hostHits[normalized] = 1
            scan.highHosts.add(normalized)
        }
        for ((markers, hosts) in SSO_MARKERS) {
            if (markers.any { htmlLower.contains(it) }) hosts.forEach(::push)
        }
    }

    /** Script bodies: same-site hosts and auth/captcha hosts only, never trackers. */
    fun scanScriptText(text: String, apex: String, scan: PageScan) {
        fun handle(raw: String) {
            val url = parseAbsolute(raw) ?: return
            val host = url.host
            if (ignoredHost(host)) return
            if (sameSite(host, apex)) {
                scan.hostHits[host] = (scan.hostHits[host] ?: 0) + 1
            } else if (authOrChallengeHost(host)) {
                scan.hostHits[host] = (scan.hostHits[host] ?: 0) + 1
                scan.highHosts.add(host)
            }
        }
        for (m in ABS_RE.findAll(text)) handle(m.value)
        for (m in ESCAPED_RE.findAll(text)) handle(m.value.replace("\\/", "/"))
    }

    // ---------------------------------------------------------------- assembly

    /** Ranks the discovered hosts: own site first, then auth/CDN dependencies. */
    fun buildHosts(
        scan: PageScan,
        hostsExtra: Set<String>,
        seedHost: String,
        apex: String,
    ): List<String> {
        val hosts = mutableListOf<String>()
        fun pushHost(host: String) {
            if (hosts.size < MAX_HOSTS && normalizeHost(host) != null && hosts.none { it == host }) {
                hosts.add(host)
            }
        }
        val ownCandidates = mutableListOf<String>()
        ownCandidates.addAll(hostsExtra.filter { sameSite(it, apex) })
        for ((host, hits) in scan.hostHits) {
            // Same-site API/CDN hosts occur in inline scripts and fetched bundles. Keep them even
            // when their name is neutral (api./cdn./etc) so a custom service also bypasses its API.
            if (sameSite(host, apex) && (host in scan.highHosts || hostPriority(host, seedHost, apex) <= 4 || hits >= 1)) {
                ownCandidates.add(host)
            }
        }
        ownCandidates.sortWith(compareBy({ hostPriority(it, seedHost, apex) }, { it }))
        ownCandidates.forEach(::pushHost)

        val external = scan.hostHits.entries
            .filter { (host, _) -> !sameSite(host, apex) && !ignoredHost(host) }
            .filter { (host, hits) -> host in scan.highHosts || authOrChallengeHost(host) || hits >= 2 }
            .map { (host, hits) -> hits to host }
        external.sortedWith(
            compareBy<Pair<Int, String>> { hostPriority(it.second, seedHost, apex) }
                .thenByDescending { it.first }
                .thenBy { it.second },
        ).forEach { pushHost(it.second) }

        if (hosts.none { it == apex }) hosts.add(apex)
        val www = "www.$apex"
        if (hostPriority(www, seedHost, apex) <= 3 && hosts.none { it == www }) hosts.add(www)
        return hosts
    }

    fun buildDomains(hosts: List<String>, seedHost: String, apex: String): List<String> {
        val domainSet = sortedSetOf<String>()
        for (host in hosts) {
            if (sameSite(host, apex)) {
                domainSet.add(apex)
            } else if (!ignoredHost(host)) {
                domainSet.add(broadExternalDomain(host))
            }
        }
        domainSet.add(apex)
        return domainSet.sortedWith(
            compareBy { domain -> if (domain == apex) 0 else if (domain == seedHost) 1 else 2 },
        ).take(MAX_DOMAINS)
    }

    fun loginUrlsOf(scan: PageScan, apex: String): List<String> {
        val out = mutableListOf<String>()
        for (url in scan.loginCandidates) {
            if (!sameSite(url.host, apex)) continue
            val clean = url.withoutQuery().toString()
            if (out.none { it == clean }) out.add(clean)
        }
        return out.take(MAX_LOGIN_TARGETS)
    }

    /**
     * Known mirror/CDN bundles for sites that redirect across TLDs (e.g. `.com` -> `.org`) or load
     * media from sibling domains that cannot be seen when the ISP blocks the initial redirect.
     * Used only when the user explicitly adds such a site via "Add site".
     */
    data class CompanionBundle(val hosts: List<String>, val targets: List<String>)

    fun companionBundle(seedHost: String, apex: String): CompanionBundle? = when {
        apex in setOf("pornhub.com", "pornhub.org", "phncdn.com", "phprcdn.com") -> CompanionBundle(
            hosts = listOf("pornhub.com", "www.pornhub.com", "pornhub.org", "rt.pornhub.org", "di.phncdn.com", "phncdn.com", "phprcdn.com"),
            targets = listOf("https://www.pornhub.com/", "https://rt.pornhub.org/", "https://di.phncdn.com/"),
        )
        seedHost == "play.google.com" || apex == "gvt1.com" -> CompanionBundle(
            hosts = listOf("gvt1.com", "redirector.gvt1.com", "play.googleapis.com", "android.clients.google.com"),
            targets = listOf("https://redirector.gvt1.com/", "https://play.googleapis.com/"),
        )
        seedHost == "photos.google.com" -> CompanionBundle(
            hosts = listOf("photos.google.com", "photos.fife.usercontent.google.com", "lh3.googleusercontent.com", "video-downloads.googleusercontent.com"),
            targets = listOf("https://photos.fife.usercontent.google.com/", "https://lh3.googleusercontent.com/", "https://video-downloads.googleusercontent.com/"),
        )
        else -> null
    }

    fun buildTargets(
        resultUrl: String,
        start: SiteUrl,
        loginUrls: List<String>,
        hosts: List<String>,
        scan: PageScan,
        apex: String,
        partial: Boolean,
    ): List<String> {
        val targets = mutableListOf<String>()
        fun pushTarget(raw: String) {
            if (targets.size >= MAX_TARGETS) return
            val url = parseAbsolute(raw) ?: return
            if (url.scheme != "http" && url.scheme != "https") return
            if (ignoredHost(url.host)) return
            val clean = url.toString()
            if (targets.none { it == clean }) targets.add(clean)
        }
        pushTarget(resultUrl)
        pushTarget(start.toString())
        loginUrls.forEach(::pushTarget)
        // Same-site roots (seed, apex, www, login subdomains).
        for (host in hosts) {
            if (!sameSite(host, apex)) continue
            pushTarget("https://$host/")
        }
        // Same-site/high-signal resource URLs in discovery order.
        for (resource in scan.resources) {
            if (resource.kind == ResourceKind.Low && !sameSite(resource.url.host, apex)) continue
            pushTarget(resource.url.toString())
        }
        // Roots/representative resources of external dependency hosts.
        for (host in hosts) {
            if (sameSite(host, apex)) continue
            val first = scan.resources.firstOrNull { it.url.host.equals(host, ignoreCase = true) }
            pushTarget(first?.url?.toString() ?: "https://$host/")
        }
        if (partial) {
            for (host in hosts) pushTarget("https://$host/")
        }
        return targets.take(MAX_TARGETS)
    }
}

/** Discovery over an injectable [SiteFetcher]; never throws for a network problem. */
class SiteDiscovery(private val fetcher: SiteFetcher = HttpSiteFetcher()) {

    /**
     * Fetches a site and returns the URLs worth probing plus the domains a service profile should
     * cover. Only an unusable input address fails the [Result]; an unreachable site still returns a
     * (possibly `partial`) result so the UI can show what passive sources know.
     */
    suspend fun discover(raw: String, timeoutSec: Int = DEFAULT_TIMEOUT_SEC): Result<DiscoveredSite> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(run(raw, timeoutSec))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** Blocking variant for callers that already run on a worker thread (and for unit tests). */
    fun discoverBlocking(raw: String, timeoutSec: Int = DEFAULT_TIMEOUT_SEC): Result<DiscoveredSite> =
        kotlinx.coroutines.runBlocking { discover(raw, timeoutSec) }

    private suspend fun run(raw: String, timeoutSec: Int): DiscoveredSite {
        val start = SiteScan.normalizeUrl(raw)
        val seedHost = start.host
        val apex = SiteScan.registrableDomain(seedHost)
        val timeout = maxOf(timeoutSec, SiteScan.MIN_TIMEOUT_SEC).coerceIn(2, 20)
        val candidates = SiteScan.candidateUrls(start)

        // Direct and archive start together: a reachable direct page wins immediately, while a
        // blocked page lets the Wayback snapshot finish without waiting for the direct timeout.
        val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val primary: Triple<SiteUrl, String, String>? = try {
            val archive = background.async { fetchFirstArchive(candidates) }
            val direct = fetchFirstDirect(candidates, timeout)
            val picked = direct ?: archive.await()
            if (picked != null) {
                val source = if (direct != null) SOURCE_DIRECT else SOURCE_ARCHIVE
                Triple(picked.first, picked.second, source)
            } else {
                null
            }
        } finally {
            background.cancel()
        }

        val sources = mutableListOf<String>()
        val hostsExtra = sortedSetOf<String>()
        val scan = PageScan()
        var title = ""
        var resultUrl = start.toString()
        var partial = true
        val hasPrimary = primary != null

        if (primary != null) {
            val (finalUrl, html, source) = primary
            // Direct live HTML is a complete discovery. An archived page is still a fallback
            // source and keeps the partial flag (UI warns that live links may be outdated).
            partial = source != SOURCE_DIRECT
            sources.add(source)
            val base = if (source == SOURCE_ARCHIVE) start else finalUrl
            if (source != SOURCE_ARCHIVE) {
                resultUrl = finalUrl.toString()
                // Cross-TLD landing host (e.g. www.pornhub.com -> rt.pornhub.org) must enter the
                // discovered domains even if all links inside the HTML are relative.
                if (!SiteScan.sameSite(finalUrl.host, apex) && !SiteScan.ignoredHost(finalUrl.host)) {
                    scan.hostHits[finalUrl.host] = (scan.hostHits[finalUrl.host] ?: 0) + 1
                    scan.highHosts.add(finalUrl.host)
                }
            }
            title = SiteScan.titleOf(html)
            scan.merge(SiteScan.scanHtml(base, html, apex, collectLogins = true))

            // Follow same-site login/signup pages to catch SSO/captcha hosts that only appear there.
            val loginFetchUrls = scan.loginCandidates.take(SiteScan.MAX_LOGIN_PAGES)
            val preferArchive = source == SOURCE_ARCHIVE
            val loginResults = mapConcurrent(loginFetchUrls) { url ->
                fetchSecondary(url, SiteScan.HTML_LIMIT, preferArchive)
            }
            var gotLogin = false
            for (item in loginResults) {
                if (item == null) continue
                gotLogin = true
                scan.merge(SiteScan.scanHtml(item.first, item.second, apex, collectLogins = false))
            }
            if (gotLogin) sources.add(SOURCE_LOGIN)

            // Scripts referenced by the root/login HTML often carry API and auth endpoint hostnames.
            val scripts = mutableListOf<SiteUrl>()
            for (url in scan.scripts) {
                if (scripts.none { it.toString() == url.toString() }) scripts.add(url)
            }
            scripts.sortBy { url ->
                val host = url.host
                when {
                    SiteScan.sameSite(host, apex) -> 0
                    SiteScan.registrableDomain(host) == apex -> 1
                    SiteScan.ignoredHost(host) -> 3
                    else -> 2
                }
            }
            // For an archived (blocked) page the resource tags and SSO markers already carry the
            // cross-domain signal: do not spend more seconds on blocked CDN scripts.
            val scriptUrls = if (source == SOURCE_ARCHIVE) emptyList() else scripts.take(SiteScan.MAX_SCRIPTS)
            val scriptResults = mapConcurrent(scriptUrls) { url ->
                fetchSecondary(url, SiteScan.SCRIPT_LIMIT, preferArchive = false)?.second
            }
            var gotScripts = false
            for (text in scriptResults) {
                if (text == null) continue
                gotScripts = true
                SiteScan.scanScriptText(text, apex, scan)
            }
            if (gotScripts) sources.add(SOURCE_SCRIPTS)
        }

        // Passive DNS/CT enrichment when the page could not be read, or when the readable page
        // yielded almost nothing beyond its own host (JS-only app).
        val contentHosts = scan.hostHits.keys.count { !SiteScan.sameSite(it, apex) }
        if (!hasPrimary || contentHosts == 0) {
            val (names, gotDns, gotCt) = passiveNames(apex)
            hostsExtra.addAll(names)
            if (gotDns) sources.add(SOURCE_DNS)
            if (gotCt) sources.add(SOURCE_CT)
        }
        hostsExtra.add(seedHost)
        hostsExtra.add(apex)

        // Include hosts seen in 3xx Location headers even when the redirected host itself failed
        // to connect (typical when only the landing domain is bypassed and the mirror TLD is not).
        if (fetcher is HttpSiteFetcher) {
            val hops = synchronized(fetcher.redirectHosts) { fetcher.redirectHosts.toList() }
            for (h in hops) {
                val clean = SiteScan.normalizeHost(h) ?: continue
                if (SiteScan.ignoredHost(clean)) continue
                hostsExtra.add(clean)
                if (!SiteScan.sameSite(clean, apex)) {
                    scan.hostHits[clean] = (scan.hostHits[clean] ?: 0) + 1
                    scan.highHosts.add(clean)
                }
            }
        }

        // Enrich sites with known cross-TLD mirrors/CDNs when the user explicitly adds them.
        val companion = SiteScan.companionBundle(seedHost, apex)
        if (companion != null) {
            for (h in companion.hosts) {
                val clean = SiteScan.normalizeHost(h) ?: continue
                hostsExtra.add(clean)
                if (!SiteScan.sameSite(clean, apex)) {
                    scan.hostHits[clean] = (scan.hostHits[clean] ?: 0) + 1
                    scan.highHosts.add(clean)
                }
            }
        }

        val hosts = SiteScan.buildHosts(scan, hostsExtra, seedHost, apex)
        val domains = SiteScan.buildDomains(hosts, seedHost, apex)
        val loginUrls = SiteScan.loginUrlsOf(scan, apex)
        val builtTargets = SiteScan.buildTargets(resultUrl, start, loginUrls, hosts, scan, apex, partial)
        val targets = if (companion != null) {
            (companion.targets + builtTargets).distinct().take(SiteScan.MAX_TARGETS)
        } else builtTargets

        val seenSources = mutableSetOf<String>()
        return DiscoveredSite(
            url = resultUrl,
            title = title,
            hosts = hosts,
            targets = targets,
            domains = domains,
            partial = partial,
            sources = sources.filter { seenSources.add(it) },
            loginUrls = loginUrls,
        )
    }

    private suspend fun fetchText(url: SiteUrl, limit: Int, timeoutSec: Int): Fetched? {
        val fetched = fetcher.fetch(url.toString(), limit, timeoutSec) ?: return null
        return if (fetched.text.isEmpty()) null else fetched
    }

    /** All candidates in parallel, the earliest one in list order wins. */
    private suspend fun fetchFirstDirect(candidates: List<SiteUrl>, timeoutSec: Int): Pair<SiteUrl, String>? =
        firstOf(candidates) { url ->
            val fetched = fetchText(url, SiteScan.HTML_LIMIT, timeoutSec) ?: return@firstOf null
            val finalUrl = SiteScan.parseAbsolute(fetched.url) ?: url
            finalUrl to fetched.text
        }

    private suspend fun fetchFirstArchive(candidates: List<SiteUrl>): Pair<SiteUrl, String>? =
        firstOf(candidates) { url -> fetchArchiveOne(url) }

    private suspend fun fetchArchiveOne(url: SiteUrl): Pair<SiteUrl, String>? {
        val ts = archiveSnapshotMeta(url) ?: return null
        val raw = "https://web.archive.org/web/${ts}id_/${url}"
        val fetched = fetcher.fetch(raw, SiteScan.HTML_LIMIT, ARCHIVE_TIMEOUT_SEC) ?: return null
        if (fetched.text.isEmpty()) return null
        // The original URL stays the base so relative links resolve to the site, not to archive.org.
        return url to fetched.text
    }

    private fun archiveSnapshotMeta(url: SiteUrl): String? {
        val api = "https://archive.org/wayback/available?url=" + encode(url.toString())
        val fetched = fetcher.fetch(api, SiteScan.API_LIMIT, ARCHIVE_META_TIMEOUT_SEC) ?: return null
        val root = runCatching { json.parseToJsonElement(fetched.text) }.getOrNull() as? JsonObject
            ?: return null
        val closest = (root["archived_snapshots"] as? JsonObject)?.get("closest") as? JsonObject ?: return null
        val available = (closest["available"] as? JsonPrimitive)?.booleanOrNull
        val status = (closest["status"] as? JsonPrimitive)?.content
        if (available != true || status != "200") return null
        val ts = (closest["timestamp"] as? JsonPrimitive)?.content ?: return null
        if (ts.length < 4 || !ts.all { it.isDigit() }) return null
        return ts
    }

    private suspend fun fetchSecondary(
        url: SiteUrl,
        limit: Int,
        preferArchive: Boolean,
    ): Pair<SiteUrl, String>? {
        if (preferArchive) {
            fetchArchiveOne(url)?.let { return it }
            return fetchQuick(url, limit)
        }
        fetchQuick(url, limit)?.let { return it }
        return fetchArchiveOne(url)
    }

    private suspend fun fetchQuick(url: SiteUrl, limit: Int): Pair<SiteUrl, String>? {
        val fetched = fetchText(url, limit, QUICK_TIMEOUT_SEC) ?: return null
        val finalUrl = SiteScan.parseAbsolute(fetched.url) ?: url
        return finalUrl to fetched.text
    }

    /** HackerTarget host search + Cert Spotter issuances; both are best-effort and never throw. */
    private suspend fun passiveNames(apex: String): Triple<List<String>, Boolean, Boolean> {
        val hackertargetUrl = "https://api.hackertarget.com/hostsearch/?q=" + encode(apex)
        val certspotterUrl = "https://api.certspotter.com/v1/issuances?domain=" + encode(apex) +
            "&include_subdomains=true&expand=dns_names"
        val results = mapConcurrent(listOf(hackertargetUrl, certspotterUrl)) { url ->
            fetcher.fetch(url, SiteScan.API_LIMIT, PASSIVE_TIMEOUT_SEC)?.text
        }
        val hackertarget = mutableListOf<String>()
        val certspotter = mutableListOf<String>()
        var gotDns = false
        var gotCt = false

        val htText = results.getOrNull(0)
        if (htText != null && !htText.trimStart().startsWith("<") && !htText.lowercase().contains("error")) {
            for (line in htText.lines()) {
                val host = SiteScan.normalizeHost(line.substringBefore(',')) ?: continue
                if (SiteScan.sameSite(host, apex) && host !in hackertarget) hackertarget.add(host)
            }
            if (hackertarget.isNotEmpty()) gotDns = true
        }

        val csText = results.getOrNull(1)
        if (csText != null) {
            val items = (runCatching { json.parseToJsonElement(csText) }.getOrNull() as? JsonArray)
            if (items != null) {
                for (item in items) {
                    val names = ((item as? JsonObject)?.get("dns_names") as? JsonArray) ?: continue
                    for (name in names) {
                        val raw = ((name as? JsonPrimitive)?.content ?: continue).trim().removePrefix("*.")
                        val host = SiteScan.normalizeHost(raw) ?: continue
                        if (SiteScan.sameSite(host, apex) && host !in certspotter) certspotter.add(host)
                    }
                }
                if (certspotter.isNotEmpty()) gotCt = true
            }
        }

        hackertarget.sort()
        val ht = hackertarget.take(SiteScan.MAX_HOSTS)
        certspotter.sort()
        val cs = certspotter.take(SiteScan.MAX_HOSTS)
        return Triple(cs + ht, gotDns, gotCt)
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /** Runs every item concurrently and keeps the list order in the result. */
    private suspend fun <T, R> mapConcurrent(items: List<T>, block: suspend (T) -> R?): List<R?> =
        coroutineScope { items.map { item -> async { block(item) } }.awaitAll() }

    /** Starts every item at once and takes the first non-null in list order. */
    private suspend fun <T, R : Any> firstOf(items: List<T>, block: suspend (T) -> R?): R? = coroutineScope {
        val deferred = items.map { item -> async { block(item) } }
        var result: R? = null
        for (d in deferred) {
            val value = d.await()
            if (value != null) {
                result = value
                break
            }
        }
        deferred.forEach { it.cancel() }
        result
    }

    companion object {
        const val DEFAULT_TIMEOUT_SEC = 10
        private const val QUICK_TIMEOUT_SEC = 4
        private const val ARCHIVE_TIMEOUT_SEC = 18
        private const val ARCHIVE_META_TIMEOUT_SEC = 5
        private const val PASSIVE_TIMEOUT_SEC = 8

        const val SOURCE_DIRECT = "direct"
        const val SOURCE_ARCHIVE = "archive"
        const val SOURCE_LOGIN = "login"
        const val SOURCE_SCRIPTS = "scripts"
        const val SOURCE_DNS = "dns"
        const val SOURCE_CT = "ct"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}

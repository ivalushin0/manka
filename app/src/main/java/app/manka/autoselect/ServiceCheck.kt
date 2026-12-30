package app.manka.autoselect

import app.manka.MankaApp
import app.manka.core.Applier
import app.manka.core.Module
import app.manka.core.Root
import app.manka.core.Service
import app.manka.core.Services
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Quick availability check for the home screen: a few hosts of every app through the running
 * bypass, plus the services Manka reaches another way (WhatsApp through its remapped address,
 * Telegram through TG WS Proxy, Gemini through the user's server).
 */
object ServiceCheck {
    /** Groups checked through the bypass (they have own strategies), in this order. */
    val GROUPS = listOf("youtube", "instagram", "facebook", "tiktok", "discord")

    /** The other services, each shown only while its feature is on. */
    const val WHATSAPP = "whatsapp"
    const val TELEGRAM = "telegram"
    const val GEMINI = "gemini"
    val EXTRA = listOf(WHATSAPP, TELEGRAM, GEMINI)

    private const val HOSTS_PER_GROUP = 3
    private val WHATSAPP_URLS = listOf("https://web.whatsapp.com/", "https://mmg.whatsapp.net/", "https://g.whatsapp.net/")

    /**
     * Hosts the apps themselves use, chosen by measurement on two networks (TrapHata, Tele2 LTE): a
     * host belongs here only if it is dead without the bypass and answers through it. A site that no
     * strategy opens anywhere (i.ytimg.com, scontent.cdninstagram.com on these networks) is not a
     * measure of the bypass — it kept the home screen yellow while everything worked.
     */
    private val STATUS_HOSTS = mapOf(
        // measured on TrapHata and Tele2 LTE: these answer through the bypass and are dead without it
        "youtube" to listOf(
            "https://youtubei.googleapis.com/",
            "https://www.youtube.com/",
            "https://yt3.ggpht.com/",
        ),
        // i.instagram.com is the app's API host: when no strategy opens it (Tele2 blocks it by address)
        // the feed really does not refresh, so it belongs here even though it drags the rate down
        "instagram" to listOf(
            "https://www.instagram.com/",
            "https://i.instagram.com/",
            "https://b-graph.facebook.com/",
        ),
        "facebook" to listOf(
            "https://graph.facebook.com/",
            "https://static.xx.fbcdn.net/",
            "https://scontent.xx.fbcdn.net/",
        ),
        "tiktok" to listOf(
            "https://api16-normal-c-useast1a.tiktokv.com/",
            "https://p16-sign-va.tiktokcdn.com/",
            "https://v16m.tiktokcdn.com/",
        ),
        "discord" to listOf(
            "https://gateway.discord.gg/",
            "https://cdn.discordapp.com/",
            "https://media.discordapp.net/",
        ),
    )

    /** App hosts of [id] when known, else the first [HOSTS_PER_GROUP] of its target group. */
    private fun statusHosts(id: String, fallback: List<String>): List<String> =
        STATUS_HOSTS[id]?.takeIf { it.isNotEmpty() } ?: fallback.take(HOSTS_PER_GROUP)

    /** Checks everything and stores the shares of hosts that opened and the failing hosts. */
    suspend fun run(app: MankaApp, timeoutSec: Int): Map<String, Int> {
        val prefs = app.prefs
        val status = Module.status()
        val rates = LinkedHashMap<String, Int>()
        val failed = LinkedHashMap<String, List<String>>()

        val groups = Targets.groups.filter { it.id in GROUPS }
        val urls = groups.associate { g -> g.id to statusHosts(g.id, g.urls) }.toMutableMap()
        // a user service has no curated app hosts: its own domains are the targets
        prefs.services.filter { Services.isCustom(it) }.forEach { s ->
            val list = Targets.forService(s)
            if (list.isNotEmpty()) urls[s.id] = list
        }

        // the checks are independent and each may wait for its own timeout: run them together, so a
        // dead proxy server does not add its 8 s to the site check and the other way round
        coroutineScope {
            // two requests per host: one timeout swings a service by 33 points, and a slow CDN host
            // made YouTube and Instagram look broken when the next check gives them 100 %
            val sites = async {
                val results = Checks.sites(urls.values.flatten().distinct(), 2, timeoutSec).associateBy { it.url }
                urls.mapValues { (_, list) ->
                    val bad = list.filter { (results[it]?.ok ?: 0) == 0 }
                    (list.size - bad.size) * 100 / list.size.coerceAtLeast(1) to bad.map(::host)
                }
            }
            val whatsapp = async<Pair<String, Pair<Int, List<String>>>?> {
                if (app.applier.uidsOf(Applier.WHATSAPP).isEmpty() || !RootChecker.available()) null
                else {
                    val connectTo = status.metaIp?.let { "--connect-to ::$it:" }.orEmpty()
                    val r = RootChecker.check(WHATSAPP_URLS, 2, timeoutSec, extraArgs = connectTo)
                    val bad = r.filter { it.ok == 0 }
                    WHATSAPP to ((r.size - bad.size) * 100 / r.size.coerceAtLeast(1) to bad.map { host(it.url) })
                }
            }
            val telegram = async<Pair<String, Pair<Int, List<String>>>?> {
                if (!prefs.tgws) null else {
                    // tgws-probe prints "ok: pid ..., port ..., uptime ..." (and route lines), not just "ok"
                    val ok = status.tgwsRunning && Module.run("tgws-probe", 60).out.lines().any { it.trim().startsWith("ok") }
                    val rate = if (ok) 100 else 0
                    TELEGRAM to (rate to emptyList())
                }
            }
            val geminiCheck = async {
                if (prefs.proxy && status.proxyRunning) gemini(app) else null
            }

            sites.await().forEach { (id, v) -> rates[id] = v.first; failed[id] = v.second }
            whatsapp.await()?.let { (id, v) -> rates[id] = v.first; failed[id] = v.second }
            telegram.await()?.let { (id, v) -> rates[id] = v.first; failed[id] = v.second }
            geminiCheck.await()?.let { (ok, country) ->
                // null: the check could not run at all (that app had no network right now), keep the
                // last result instead of reporting a false outage
                rates[GEMINI] = when (ok) {
                    null -> prefs.serviceStatus[GEMINI] ?: 0
                    true -> 100
                    false -> 0
                }
                failed[GEMINI] = emptyList()
                if (country != null) prefs.proxyCountry = country
            }
        }

        prefs.serviceStatus = rates
        prefs.serviceFailed = failed
        prefs.serviceStatusTime = System.currentTimeMillis()
        return rates
    }

    /**
     * Checks one service only: the app hosts of its target groups, or the roots of the domains of
     * a user-added service. Keeps the rates of the other services untouched.
     */
    suspend fun check(app: MankaApp, service: Service, timeoutSec: Int): Int {
        val prefs = app.prefs
        val groups = Targets.groups.filter { it.id in service.targetGroups }
        val urls = if (groups.isNotEmpty()) groups.associate { it.id to statusHosts(it.id, it.urls) }
        else mapOf(service.id to Targets.forService(service))
        val allUrls = urls.values.flatten().distinct()
        // Package-backed services routed via per-service ByeDPI (`playdpi`) must be probed as an
        // active `MANKA_PLAY` UID so the check actually traverses `playdpi` instead of `nfqws2`.
        // Prefer `com.android.providers.downloads` when it is in the active play UID set because
        // Android's cached-app freezer never blocks its network.
        val playProbeUid = if (service.packages.isNotEmpty() && RootChecker.available()) {
            val profile = Module.status().ownProfile
            val playUids = app.applier.playConfig(profile).uids
            val svcUids = app.applier.uidsOf(service.packages)
            if (svcUids.any { it in playUids }) {
                val dlUid = app.applier.uidsOf(setOf("com.android.providers.downloads")).firstOrNull()
                dlUid?.takeIf { it in playUids } ?: svcUids.firstOrNull { it in playUids }
            } else null
        } else null
        val results = (
            if (playProbeUid != null) RootChecker.check(allUrls, 2, timeoutSec, uid = playProbeUid)
            else Checks.sites(allUrls, 2, timeoutSec)
            ).associateBy { it.url }
        val rates = LinkedHashMap<String, Int>()
        val failed = LinkedHashMap<String, List<String>>()
        for ((id, list) in urls) {
            if (list.isEmpty()) continue
            val bad = list.filter { (results[it]?.ok ?: 0) == 0 }
            rates[id] = (list.size - bad.size) * 100 / list.size
            failed[id] = bad.map(::host)
        }
        prefs.serviceStatus = prefs.serviceStatus + rates
        prefs.serviceFailed = prefs.serviceFailed + failed
        prefs.serviceStatusTime = System.currentTimeMillis()
        return rates.values.minOrNull() ?: 0
    }

    /**
     * As a proxied app (the Google app if it is one): Gemini answers and the exit is not Russian.
     * Returns the check (null: no answer at all, the app had no network at that moment) and the
     * exit country.
     */
    private suspend fun gemini(app: MankaApp): Pair<Boolean?, String?> {
        val apps = app.prefs.proxyApps
        val google = "com.google.android.googlequicksearchbox"
        val uid = app.applier.uidsOf(if (google in apps) setOf(google) else apps).firstOrNull() ?: return null to null
        // both requests in parallel: a dead server costs one 8 s timeout instead of two. No temp
        // files: the app uid cannot write /data/local/tmp, and each echo is a single short line.
        val out = Root.exec(
            "su $uid -G 3003 -c " + Root.q(
                "echo country=\$(curl -s -m 8 https://ipinfo.io/country) & " +
                    "echo code=\$(curl -s -o /dev/null -m 8 -w '%{http_code}' https://gemini.google.com/app) & " +
                    "wait",
            ),
            25,
        ).out
        val country = Regex("country=([A-Z]{2})").find(out)?.groupValues?.get(1)
        val code = Regex("code=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
        // curl itself failed (no network for this uid, DNS broken): not an outage of the server
        if (country == null && code == null) return null to null
        return (code != null && code in 200..399 && country != null && country != "RU") to country
    }

    private fun host(url: String) = url.substringAfter("://").substringBefore('/')
}

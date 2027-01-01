package app.manka.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import app.manka.ai.AiProbe
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Turns app settings + presets into the files the module reads, then (re)starts it. */
class Applier(
    private val context: Context,
    private val prefs: Prefs,
    private val presets: PresetRepository,
    /** Per-domain upstream rules of the AI Smart DNS (empty when it is off). */
    private val aiRules: () -> String = { "" },
    /** Plain UDP resolver IPs used by AI Smart DNS providers (exempted from the :53 redirect). */
    private val aiPlain: () -> String = { "" },
    /** Materialised AI rules per network key (wifi base, mobile, each remembered SSID). */
    private val aiProfiles: () -> Map<String, String> = { emptyMap() },
) {
    data class EngineConfig(val args: List<String>, val tcpPorts: String, val udpPorts: String)

    /** Installed domain subscriptions, for allowlist-first routing. */
    @Volatile private var listsOnlyTargets: List<String> = emptyList()

    private suspend fun refreshListsOnly() {
        if (!prefs.listOnly) { listsOnlyTargets = emptyList(); return }
        // `find` on the phone: installed subscriptions live in lists/. Generated helpers are not
        // subscriptions. Auto-selection targets (`custom_sites`) are deliberately NOT a bypass
        // allowlist: that field is a strategy-test form and must not silently route a working site
        // through DPI. A user bypasses a particular site by adding a custom service for it.
        val found = Root.exec(
            "find ${Paths.LISTS} -maxdepth 1 -type f -name '*.txt' " +
                "! -name 'manka-exclude.txt' ! -name 'manka-subscriptions.txt' ! -name 'svc-*' " +
                "! -name '$CUSTOM_LIST' ! -name '$LEGACY_NONE_LIST' ! -name '$BUILTIN_LIST' 2>/dev/null",
        ).out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // Only activate allowlist-only mode once at least one subscription list is installed.
        // Restricting all bypass to the 1-domain built-in list on a fresh install silently broke
        // YouTube/Discord/Instagram until a store subscription was manually downloaded.
        listsOnlyTargets = if (found.isEmpty()) emptyList()
        else (found + "${Paths.LISTS}/$BUILTIN_LIST").distinct().sorted()
    }

    fun engineConfig(engine: Engine, preset: Preset): EngineConfig {
        val rendered = PresetRenderer.render(preset, prefs)
        val args = Args.resolve(
            rendered.args,
            kitDir = preset.kitId?.let { "${Paths.KITS}/$it" },
            fakeSni = prefs.fakeSni,
        )
        val tcp = Args.ports(rendered.tcpPorts ?: prefs.tcpPorts).ifEmpty { "80,443" }
        var udp = Args.ports(rendered.udpPorts ?: prefs.udpPorts)
        if (prefs.blockQuic) udp = udp.split(',').filter { it != "443" && it.isNotBlank() }.joinToString(",")
        return EngineConfig(args, tcp, udp)
    }

    /**
     * UIDs for APP_UIDS; in whitelist mode Manka itself and the shell user (background checks, see
     * RootChecker) are included so the checks see the bypass.
     */
    fun appUids(): List<Int> =
        if (prefs.appsOnly) (excludedUids() + android.os.Process.myUid() + app.manka.autoselect.RootChecker.UID).distinct()
        else excludedUids()

    fun excludedUids(): List<Int> = uidsOf(prefs.excludedPackages)

    /** UIDs of the installed packages among [packages]. */
    fun uidsOf(packages: Set<String>): List<Int> {
        val pm = context.packageManager
        return packages.mapNotNull { pkg ->
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).uid
                } else {
                    @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0).uid
                }
            }.getOrNull()
        }.distinct().sorted()
    }

    /**
     * Runtime tokens of the Go proxy core (vendor/tgws), the engine of the TgWsProxy app: the DC
     * map it opens TCP tunnels to, then Cloudflare-only routing over plaintext ws:// on port 80.
     * On this network the ISP cuts Telegram's own WebSocket front by SNI and address, so the
     * Cloudflare proxy tier is the working path; the TLS-based one and the direct front are off.
     */
    fun tgwsRuntime(): String {
        val domains = NetLists.current(prefs).tgwsCfDomains.ifEmpty { NetLists.DEFAULT.tgwsCfDomains }
        return buildString {
            append("1:149.154.175.50,2:149.154.167.51,3:149.154.175.100,4:149.154.167.91,5:149.171.5,203:91.105.192.100")
            append(",@connection_mode=cf_only,@cfproxy=1,@cfproxy_only=1,@cfproxy_no_tls=1")
            append(",@route_order=cf_proxy_ws,@route_direct_ws=0,@route_worker_ws=0,@route_cf_proxy_ws=1")
            append(",@route_awg_warp=0,@route_tcp_fallback=0,@preferred_route=cf_proxy_ws,@route_fallback=0")
            append(",@auto_strategy=cf_preferred")
            append(",@cf_cached_domains=").append(domains.joinToString("|"))
        }
    }

    private fun profileConf(key: String, cfg: EngineConfig) = buildString {
        appendLine("ENGINE=${prefs.engine(key).id}")
        appendLine("TCP_PORTS=${cfg.tcpPorts}")
        appendLine("UDP_PORTS=${cfg.udpPorts}")
    }

    private fun settingsConf(uids: List<Int>): String = buildString {
        fun kv(k: String, v: Any) = appendLine("$k=$v")
        kv("ENABLED", if (prefs.enabled) 1 else 0)
        kv("TGWS", if (prefs.tgws) 1 else 0)
        kv("TGWS_PORT", prefs.tgwsPort)
        kv("BYEDPI_PORTS", Args.ports(prefs.byedpiPorts).ifEmpty { "80,443" })
        kv("BLOCK_QUIC", if (prefs.blockQuic) 1 else 0)
        kv("IPV6", if (prefs.ipv6) 1 else 0)
        kv("APPS_MODE", if (prefs.appsOnly) "only" else "exclude")
        kv("APP_UIDS", "\"" + uids.joinToString(" ") + "\"")
        kv("DEBUG", if (prefs.debugLogs) 1 else 0)
        kv("HOTSPOT", if (prefs.hotspot) 1 else 0)
        kv("META_FIX", if (prefs.metaFix) 1 else 0)
        kv("META_UIDS", "\"" + uidsOf(WHATSAPP).joinToString(" ") + "\"")
        kv("PLAY_UIDS", "\"" + playConfig(Profiles.WIFI).uids.joinToString(" ") + "\"")
        val net = NetLists.current(prefs)
        kv("META_NETS", "\"" + net.metaNets.joinToString(" ") + "\"")
        kv("META_EDGES", "\"" + net.metaEdges.joinToString(" ") + "\"")
        val dns = prefs.dnsServer.trim()
        val doh = DOH[dns]
        kv("DNS_MODE", if (doh != null) "doh" else if (IPV4.matches(dns)) "plain" else "system")
        // for doh: the plain server of the same provider, used if dnsproxy cannot start
        kv("DNS_SERVER", doh?.plain ?: dns.takeIf { IPV4.matches(it) }.orEmpty())
        kv("DNS_DOH", "\"" + doh?.urls.orEmpty().joinToString(" ") + "\"")
        val proxyUids = if (proxyServer() != null) uidsOf(prefs.proxyApps) else emptyList()
        kv("PROXY", if (proxyUids.isNotEmpty()) 1 else 0)
        kv("PROXY_UIDS", "\"" + proxyUids.joinToString(" ") + "\"")
        kv("PROXY_PORT", ProxyConfig.PORT)
        // AI Smart DNS: a second dnsproxy; system :53 is redirected to it only while it is running.
        // Rules are per network profile. AI_DNS=1 whenever Smart DNS is enabled OR any profile has
        // usable rules, so ordinary dns:10853 is started for baseline probing even on first enable
        // under DNS_MODE=system/plain (aidns itself starts only when the active rules file is non-empty).
        val profileRules = aiProfiles()
        val aiOn = prefs.aiEnabled || profileRules.values.any { it.isNotBlank() }
        kv("AI_DNS", if (aiOn) 1 else 0)
        kv("AI_DNS_PORT", AiProbe.AI_RESOLVER_PORT)
        // the app probes UDP DNS providers with raw sockets from its own uid; those queries and
        // aidns queries to plain-UDP resolvers bypass the local :53 redirect
        kv("APP_UID", android.os.Process.myUid())
        kv("AI_PLAIN", "\"" + (if (aiOn) aiPlain().trim() else "") + "\"")
    }

    /** The proxy server if the proxy is on and its key is valid. */
    fun proxyServer(): ProxyConfig.Server? =
        if (!prefs.proxy) null else runCatching { ProxyConfig.parse(prefs.proxyKey) }.getOrNull()

    private fun tmp(name: String, content: String): File =
        File(context.cacheDir, name).apply { writeText(content) }

    private fun argsFile(name: String, args: List<String>) = tmp(name, args.joinToString("\n", postfix = "\n"))

    /** Writes the configuration and restarts the module. */
    /** Applies from the UI, the worker, the tile and the notification never overlap. */
    private val lock = Mutex()
    /** Exact AI rules last applied in this process; null when AI is off or apply did not succeed. */
    private var appliedAiRules: String? = null

    suspend fun apply(): ModuleStatus = lock.withLock {
        // Corrupt settings are read-only until the explicit recovery decision; never apply defaults over them.
        if (prefs.recoveryPending) return@withLock Module.status()
        refreshListsOnly()
        writeConfigLocked()
        val status = Module.start()
        // netd caches the old provider's answer separately from dnsproxy. Flush connected networks
        // only when the AI upstream rules actually changed and the module reports a usable start;
        // a failed/absent ndc is logged as a no-op by DnsCacheReset and never fails configuration.
        val activeRules = if (prefs.aiEnabled && status.usable) aiRules().trim().takeIf { it.isNotEmpty() } else null
        if (activeRules != null && activeRules != appliedAiRules) {
            appliedAiRules = activeRules
            runCatching { DnsCacheReset.flush(context, "ai-provider-or-rules") }
        } else if (activeRules == null) {
            appliedAiRules = null
        }
        status
    }

    /**
     * Per-service ByeDPI (`playdpi`) UIDs and `ciadpi` args for a network profile.
     * Any package-backed service (Google Play, Google Photos) whose effective strategy is a ByeDPI
     * preset is routed here; services with identical strategies share one `-H` hostlist group, and
     * distinct strategies are joined with `-An` in the same lightweight `ciadpi` daemon.
     */
    data class PlayConfig(val uids: List<Int>, val args: List<String>)

    fun playConfig(key: String): PlayConfig {
        val engine = prefs.engine(key)
        val packages = LinkedHashSet<String>()
        // Group hosts by resolved ByeDPI strategy args so identical presets merge cleanly
        val groups = LinkedHashMap<List<String>, LinkedHashSet<String>>()
        for (s in prefs.services) {
            if (s.packages.isEmpty()) continue
            val presetId = prefs.effectiveServicePreset(engine, key, s) ?: continue
            if (presetId == Services.OFF) continue
            val preset = presets.byId(presetId)?.takeIf { it.engine == Engine.BYEDPI } ?: continue
            val cfg = engineConfig(Engine.BYEDPI, preset)
            if (cfg.args.isEmpty()) continue
            packages += s.packages
            val hosts = groups.getOrPut(cfg.args) { LinkedHashSet() }
            hosts += s.playHosts.ifEmpty { s.domains }
        }
        val uids = uidsOf(packages)
        if (uids.isEmpty() || groups.isEmpty()) return PlayConfig(emptyList(), emptyList())
        val args = mutableListOf<String>()
        var first = true
        for ((desyncArgs, hosts) in groups) {
            if (!first) args += "-An"
            first = false
            args += "-H"
            args += ":" + hosts.joinToString(" ")
            args += desyncArgs
        }
        return PlayConfig(uids, args)
    }

    /**
     * Engine + active strategy of a network profile (inherited from the parent profile if not set),
     * with the per-service strategies and the Discord voice profile merged in for zapret / zapret2.
     */
    fun profileConfig(key: String): EngineConfig {
        val engine = prefs.engine(key)
        val main = engineConfig(engine, presets.active(engine, key))
        if (engine == Engine.BYEDPI) return main
        val overrides = prefs.services.mapNotNull { s ->
            val id = prefs.effectiveServicePreset(engine, key, s) ?: return@mapNotNull null
            // Package-backed services with a ByeDPI preset are handled by `playdpi` (and their UIDs
            // are skipped from mangle OUTPUT in rules.sh); do not also exclude their domains globally
            // so browser traffic (e.g. photos.google.com in Chrome) keeps using the main strategy.
            if (s.packages.isNotEmpty() && id != Services.OFF && presets.byId(id)?.engine == Engine.BYEDPI) {
                return@mapNotNull null
            }
            s to id
        }
        val voice = prefs.discordVoice
        // With safe allowlist routing the general strategy must be merged even when there are no
        // service overrides: Services.merge adds the subscription hostlist(s) to every main block.
        if (!prefs.listOnly && overrides.isEmpty() && !voice) return main

        val scoped = overrides.mapNotNull { (s, id) ->
            if (id == Services.OFF) return@mapNotNull null
            val p = presets.byId(id)?.takeIf { it.engine == engine } ?: return@mapNotNull null
            val cfg = engineConfig(engine, p)
            Services.Scoped(Services.listPath(s.id), Services.Part(cfg.args, cfg.tcpPorts, cfg.udpPorts), s.keepVoice)
        }
        val merged = Services.merge(
            main = Services.Part(main.args, main.tcpPorts, main.udpPorts),
            services = scoped,
            // a service with its own strategy (or switched off) is taken out of the main strategy
            excluded = overrides.map { Services.listPath(it.first.id) },
            extra = if (voice) listOf(Services.voiceArgs(engine)) else emptyList(),
            off = overrides.filter { it.second == Services.OFF }.map { Services.listPath(it.first.id) },
            listOnly = listsOnlyTargets,
        )
        val udp = if (voice) Args.ports(merged.udpPorts + "," + Services.VOICE_PORTS) else merged.udpPorts
        return EngineConfig(merged.args, merged.tcpPorts.ifEmpty { "80,443" }, udp)
    }

    fun profileKeys(): List<String> = listOf(Profiles.WIFI, Profiles.MOBILE) + prefs.knownWifi.keys.sorted()

    suspend fun writeConfig() = lock.withLock { if (!prefs.recoveryPending) { refreshListsOnly(); writeConfigLocked() } }

    private suspend fun writeConfigLocked() {
        presets.awaitLoaded()
        val files = linkedMapOf(
            "${Paths.DATA}/settings.conf" to tmp("settings.conf", settingsConf(appUids())),
            "${Paths.ARGS}/tgws.runtime" to tmp("tgws.runtime", tgwsRuntime()),
            "${Paths.ARGS}/tgws.secret" to tmp("tgws.secret", prefs.tgwsSecret),
        )
        for (s in prefs.services) {
            files[Services.listPath(s.id)] = tmp("svc-${s.id}.txt", Services.listContent(s))
        }
        // Safe allowlist routing. `manka-custom.txt` and `manka-none.txt` from older builds are
        // removed after the swap. The built-in list is small, explicit and survives subscription updates.
        if (prefs.listOnly) {
            files["${Paths.LISTS}/$BUILTIN_LIST"] = tmp(BUILTIN_LIST, DEFAULT_BYPASS)
        }
        for (key in profileKeys()) {
            val cfg = profileConfig(key)
            files["$NEW_PROFILES/$key.conf"] = tmp("$key.conf", profileConf(key, cfg))
            files["$NEW_PROFILES/$key.args"] = argsFile("$key.args", cfg.args)
            val play = playConfig(key)
            files["$NEW_PROFILES/$key.play.uids"] = tmp("$key.play.uids", if (play.uids.isEmpty()) "" else play.uids.joinToString(" ") + "\n")
            files["$NEW_PROFILES/$key.play.args"] = if (play.args.isEmpty()) tmp("$key.play.args", "") else argsFile("$key.play.args", play.args)
        }
        // the proxy config holds the server key: readable by root only, gone when the proxy is off
        val proxy = proxyServer()?.let { s ->
            val only = if (prefs.proxyWholeApps) null else ProxyConfig.domains(prefs.proxyDomains)
            tmp("proxy.json", ProxyConfig.build(s, only))
        }
        if (proxy != null) files[PROXY_CONFIG] = proxy
        val proxyScript = if (proxy != null) "chmod 0600 $PROXY_CONFIG" else "rm -f $PROXY_CONFIG"
        // AI Smart DNS rules: the module reads them only with AI_DNS=1 and a non-empty file
        val rules = if (prefs.aiEnabled) aiRules().trim() else ""
        files["${Paths.DATA}/ai/upstreams.txt"] = tmp("ai-upstreams.txt", if (rules.isEmpty()) "" else rules + "\n")
        // Complete daemon-side mapping for automatic switching in netwatch while the GUI is closed.
        for ((key, profileRules) in aiProfiles()) {
            if (!AI_PROFILE_KEY.matches(key)) continue
            val text = profileRules.trim()
            files["$AI_PROFILES_NEW/$key.txt"] = tmp("ai-rules-$key.txt", if (text.isEmpty()) "" else text + "\n")
        }
        // hostlists of deleted services would make nfqws refuse to start, so they are removed — but
        // only after the new files landed, otherwise a failed transfer leaves the profiles pointing
        // at missing lists. An empty keep-list removes all svc-*.txt.
        val keep = files.keys.filter { it.startsWith("${Paths.LISTS}/svc-") }.joinToString(" ") { it.substringAfterLast('/') }
        val cleanServiceLists =
            "for f in ${Paths.LISTS}/svc-*.txt; do [ -e \"\$f\" ] || continue; " +
                "case \" $keep \" in *\" \$(basename \"\$f\") \"*) ;; *) rm -f \"\$f\";; esac; done"
        // profiles are swapped in at once (forgotten networks disappear, a running net-apply never
        // sees a half-written folder); one root call for everything
        val r = try {
            Module.copyIn(
                files,
                before = "rm -rf $NEW_PROFILES",
                after = "rm -rf ${Paths.PROFILES} && mv $NEW_PROFILES ${Paths.PROFILES}\n$proxyScript\n" +
                    "rm -rf $AI_PROFILES && mv $AI_PROFILES_NEW $AI_PROFILES 2>/dev/null || true\n" +
                    "$cleanServiceLists\nrm -f ${Paths.LISTS}/$CUSTOM_LIST ${Paths.LISTS}/$LEGACY_NONE_LIST\n${excludeListScript()}",
            )
        } finally {
            proxy?.delete()
        }
        if (!r.ok) throw java.io.IOException(r.out.lines().lastOrNull { it.isNotBlank() } ?: "cannot write the configuration")
    }

    /**
     * nfqws refuses to start when a referenced hostlist is missing. Existing installs keep their
     * additions, but locally accessible Russian sites added in later builds are merged in once.
     */
    private fun excludeListScript(): String = buildString {
        append("[ -f ${Paths.EXCLUDE_LIST} ] || { mkdir -p ${Paths.LISTS}; cat ${Root.q(tmp("exclude.txt", DEFAULT_EXCLUDE).absolutePath)} > ${Paths.EXCLUDE_LIST}; }; ")
        // habr.com and Samsung FOTA CDNs work directly in Russia; aggressive general bypass broke
        // Habr TLS and can throttle large Samsung firmware downloads when allowlist mode is off.
        for (host in listOf("habr.com", "habr.ru", "ospserver.net", "samsungdm.com", "samsungdms.net")) {
            append("grep -qxF ${Root.q(host)} ${Paths.EXCLUDE_LIST} || echo ${Root.q(host)} >> ${Paths.EXCLUDE_LIST}; ")
        }
    }

    suspend fun writeTestArgs(args: List<String>): String {
        val dest = "${Paths.ARGS}/test.args"
        Module.copyIn(mapOf(dest to argsFile("test.args", args)))
        return dest
    }

    companion object {
        private const val NEW_PROFILES = "${Paths.PROFILES}.new"
        private const val PROXY_CONFIG = "${Paths.DATA}/proxy.json"
        private const val CUSTOM_LIST = "manka-custom.txt"
        private const val BUILTIN_LIST = "manka-builtin.txt"
        private const val LEGACY_NONE_LIST = "manka-none.txt"
        /** Domains proven to need bypass here but missing from community subscriptions. */
        private const val DEFAULT_BYPASS = "workers.dev\npornhub.org\npornhub.com\nphncdn.com\nphprcdn.com\n"
        private const val AI_PROFILES = "${Paths.DATA}/ai/profiles"
        private const val AI_PROFILES_NEW = "${Paths.DATA}/ai/profiles.new"
        private val AI_PROFILE_KEY = Regex("""^(wifi|mobile|wifi_[0-9a-f]{8})$""")

        /** Apps the Meta remap applies to (module META_UIDS): its edges serve WhatsApp only. */
        val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
        /** Google Play Store, DownloadManager & Google Photos: CDN domains use playdpi (-o2). */
        val PLAY_STORE = setOf(
            "com.android.vending",
            "com.android.providers.downloads",
            "com.google.android.apps.photos",
        )
        data class Doh(val plain: String, val urls: List<String>)

        /** DNS-over-HTTPS by IP address: no bootstrap DNS needed, the certificates cover the IPs. */
        val DOH = mapOf(
            "doh:google" to Doh("8.8.8.8", listOf("https://8.8.8.8/dns-query", "https://8.8.4.4/dns-query")),
            "doh:cloudflare" to Doh("1.1.1.1", listOf("https://1.1.1.1/dns-query", "https://1.0.0.1/dns-query")),
            "doh:quad9" to Doh("9.9.9.9", listOf("https://9.9.9.9/dns-query", "https://149.112.112.112/dns-query")),
        )

        val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$""")

        val DEFAULT_EXCLUDE = listOf(
            "gosuslugi.ru", "nalog.gov.ru", "mos.ru", "sberbank.ru", "sber.ru", "tbank.ru", "tinkoff.ru",
            "vtb.ru", "alfabank.ru", "gazprombank.ru", "raiffeisen.ru", "psbank.ru", "sovcombank.ru",
            "yandex.ru", "ya.ru", "yandex.net", "yastatic.net", "vk.com", "vk.ru", "userapi.com", "vkuser.net",
            "mail.ru", "ok.ru", "ozon.ru", "wildberries.ru", "wb.ru", "avito.ru", "rzd.ru", "kinopoisk.ru",
            "habr.com", "habr.ru", "ospserver.net", "samsungdm.com", "samsungdms.net",
        ).joinToString("\n", postfix = "\n")
    }
}

package app.manka.core

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom

/** App settings. [version] ticks on every change so Compose can observe it. */
class Prefs(context: Context) {
    private val applicationContext: Context = context.applicationContext ?: context
    /** Inspect and quarantine the raw XML before the framework can reset a corrupt file to defaults. */
    private val recovery = SettingsRecovery.inspectAndQuarantine(applicationContext)
    private val blocked = java.util.concurrent.atomic.AtomicBoolean(recovery.corrupt)
    private val guarded = GuardedSharedPreferences(
        applicationContext.getSharedPreferences(SettingsSchema.PREFS_NAME, Context.MODE_PRIVATE), blocked,
    )
    private val sp: SharedPreferences = guarded
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    /** True after a damaged file was found until the user explicitly restores or resets settings. */
    val recoveryPending: Boolean get() = blocked.get()
    val recoveryReason: String get() = recovery.reason
    val recoverySnapshot: String? get() = recovery.snapshot?.absolutePath

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> _version.value++ }

    init {
        sp.registerOnSharedPreferenceChangeListener(listener)
        if (!recoveryPending) {
            // Before per-network AI results there was one global ai_state. It was measured on then
            // current Wi-Fi/mobile and must not become the generic wifi result for other networks.
            if (!sp.getBoolean("ai_profile_state_v1", false)) {
                sp.edit {
                    remove("ai_state")
                    putBoolean("ai_profile_state_v1", true)
                }
            }
            // Android bypass used to be exclusion-only: the general engine profile processed every
            // TCP flow except a short exclude list. That broke ordinary sites (Habr, VK VC, BeatSaver)
            // and stalled Google Play. Safe routing is allowlist-first: only store subscriptions and
            // explicit service lists are processed; everything else goes direct with QUIC untouched.
            if (!sp.getBoolean("allowlist_routing_v1", false)) {
                sp.edit {
                    putBoolean("list_only", true)
                    putBoolean("block_quic", false)
                    putBoolean("allowlist_routing_v1", true)
                }
            }
            // Google Play/GMS sustain long downloads and keep-alive connections over IPv4/IPv6.
            // Applying an aggressive DPI strategy to their TLS made Finsky stall with ERR_TIMED_OUT;
            // they are already reachable, so exclude them from the bypass once (user may change it).
            if (!sp.getBoolean("direct_google_v1", false)) {
                val current = sp.getStringSet("excluded", null) ?: emptySet()
                sp.edit {
                    putStringSet("excluded", current + DEFAULT_DIRECT_PACKAGES)
                    putBoolean("direct_google_v1", true)
                }
            }
            // plain DNS to public servers is intercepted by some ISPs: the presets became DNS-over-HTTPS
            if (!sp.getBoolean("dns_v2", false)) {
                val old = sp.getString("dns_server", null)
                sp.edit {
                    when (old) {
                        "8.8.8.8" -> putString("dns_server", "doh:google")
                        "1.1.1.1" -> putString("dns_server", "doh:cloudflare")
                        "9.9.9.9" -> putString("dns_server", "doh:quad9")
                    }
                    putBoolean("dns_v2", true)
                }
            }
            // A healthy read + completed migration is the only automatic moment the good copy is promoted.
            runCatching { Backup.saveLastGood(applicationContext, this) }
        }
    }

    fun touch() {
        _version.value = _version.value + 1
    }

    /** Explicitly accepts the restored settings: unlock writes and promote the now-healthy copy. */
    fun completeRecovery() {
        blocked.set(false)
        touch()
        runCatching { Backup.saveLastGood(applicationContext, this, force = true) }
    }

    /** Explicit Reset after confirmation: journaled clean defaults replace damaged in-memory values. */
    fun resetCorruptedToDefaults() {
        guarded.privileged {
            clear()
            putBoolean("dns_v2", true)
        }
        blocked.set(false)
        touch()
        runCatching { Backup.saveLastGood(applicationContext, this, force = true) }
    }

    private fun str(key: String, def: String) = sp.getString(key, def) ?: def

    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) = sp.edit { putBoolean("enabled", v) }

    // ---- network profiles (see Profiles). A profile without own settings inherits its parent's.
    private fun sfx(key: String) = if (key == Profiles.WIFI) "" else "_$key"

    fun hasOwnEngine(key: String) = sp.contains("engine${sfx(key)}")

    fun engine(key: String): Engine = Engine.of(sp.getString("engine${sfx(key)}", null))
        ?: Profiles.parent(key)?.let { engine(it) }
        ?: Engine.BYEDPI

    fun setEngine(key: String, engine: Engine) = sp.edit { putString("engine${sfx(key)}", engine.id) }

    fun activePreset(engine: Engine, key: String): String? =
        sp.getString("active_${engine.id}${sfx(key)}", null)
            ?: Profiles.parent(key)?.let { activePreset(engine, it) }

    fun setActivePreset(engine: Engine, key: String, id: String) =
        sp.edit { putString("active_${engine.id}${sfx(key)}", id) }

    fun baselineRate(key: String): Int = sp.getInt("baseline_rate${sfx(key)}", -1)
    fun setBaselineRate(key: String, rate: Int) = sp.edit { putInt("baseline_rate${sfx(key)}", rate) }

    /** Strategy of a service in a profile (see Services): preset id, Services.OFF or null = main strategy. */
    fun servicePreset(engine: Engine, key: String, service: String): String? =
        when (val v = sp.getString("svc_${engine.id}_$service${sfx(key)}", null)) {
            // explicitly "main strategy" in a profile whose parent has a service strategy
            MAIN -> null
            null -> Profiles.parent(key)?.let { servicePreset(engine, it, service) }
            else -> v
        }

    /** Effective strategy of [service], falling back to [Service.defaultPresetId] if never overridden. */
    fun effectiveServicePreset(engine: Engine, key: String, service: Service): String? {
        var cur: String? = key
        while (cur != null) {
            when (val v = sp.getString("svc_${engine.id}_${service.id}${sfx(cur)}", null)) {
                MAIN -> return null
                null -> cur = Profiles.parent(cur)
                else -> return v
            }
        }
        return service.defaultPresetId
    }

    fun setServicePreset(engine: Engine, key: String, service: String, id: String?) = sp.edit {
        val k = "svc_${engine.id}_$service${sfx(key)}"
        val hasDefault = Services.byId(service, customServices)?.defaultPresetId != null
        when {
            id != null -> putString(k, id)
            Profiles.parent(key) != null || hasDefault -> putString(k, MAIN)
            else -> remove(k)
        }
    }

    /** User services of the Services screen (see Services.parseCustom); built-in ones live in code. */
    var customServices: String
        get() = str("custom_services", "")
        set(v) = sp.edit { putString("custom_services", v) }

    /** Built-in services plus the user's own ones. */
    val services: List<Service> get() = Services.withCustom(customServices)

    /** Drops every per-service strategy of a removed service, in all profiles and engines. */
    fun removeService(service: String) {
        sp.edit {
            // keys are svc_<engine>_<service>[_<profile>]; engine ids have no underscore, so the
            // second segment is the service itself and a prefix collision cannot match
            sp.all.keys.filter { key ->
                val parts = key.removePrefix("svc_").split('_')
                parts.size >= 2 && parts[1] == service
            }.forEach { remove(it) }
        }
        serviceStatus = serviceStatus - service
        serviceFailed = serviceFailed - service
    }

    /** Wi-Fi networks that have their own profile: key -> SSID. */
    var knownWifi: Map<String, String>
        get() = (sp.getStringSet("known_wifi", emptySet()) ?: emptySet())
            .mapNotNull { e -> e.indexOf('\t').takeIf { it > 0 }?.let { e.substring(0, it) to e.substring(it + 1) } }
            .toMap()
        set(v) = sp.edit { putStringSet("known_wifi", v.map { (k, s) -> "$k\t$s" }.toSet()) }

    fun rememberWifi(ssid: String) {
        knownWifi = knownWifi + (Profiles.wifiKey(ssid) to ssid)
    }

    /** Drops the own settings of a Wi-Fi network, it falls back to the common Wi-Fi profile. */
    fun forgetWifi(key: String) {
        if (!Profiles.isSsid(key)) return
        knownWifi = knownWifi - key
        sp.edit {
            sp.all.keys.filter { it.endsWith("_$key") }.forEach { remove(it) }
        }
    }

    /** Selected value index of a store preset option (-1 = value from the preset itself). */
    fun presetOption(presetId: String, variable: String): Int = sp.getInt("opt_${presetId}_$variable", -1)
    fun setPresetOption(presetId: String, variable: String, index: Int) =
        sp.edit { putInt("opt_${presetId}_$variable", index) }

    fun presetFlag(presetId: String, flag: String, def: Boolean): Boolean = sp.getBoolean("flag_${presetId}_$flag", def)
    fun setPresetFlag(presetId: String, flag: String, value: Boolean) =
        sp.edit { putBoolean("flag_${presetId}_$flag", value) }

    // ---- Telegram
    var tgws: Boolean
        get() = sp.getBoolean("tgws", false)
        set(v) = sp.edit { putBoolean("tgws", v) }
    var tgwsPort: Int
        get() = sp.getInt("tgws_port", 1443)
        set(v) = sp.edit { putInt("tgws_port", v) }
    val tgwsSecret: String
        get() = sp.getString("tgws_secret", null) ?: newSecret().also { s -> sp.edit { putString("tgws_secret", s) } }
    fun regenerateTgwsSecret() = sp.edit { putString("tgws_secret", newSecret()) }
    var tgwsPoolSize: Int
        get() = sp.getInt("tgws_pool", 0)
        set(v) = sp.edit { putInt("tgws_pool", v) }
    var tgwsCloudflare: Boolean
        get() = sp.getBoolean("tgws_cf", true)
        set(v) = sp.edit { putBoolean("tgws_cf", v) }
    var tgwsDcIps: String
        get() = str("tgws_dc_ips", "")
        set(v) = sp.edit { putString("tgws_dc_ips", v) }
    var tgwsExtraArgs: String
        get() = str("tgws_extra", "")
        set(v) = sp.edit { putString("tgws_extra", v) }

    // ---- proxy for apps (see ProxyConfig)
    var proxy: Boolean
        get() = sp.getBoolean("proxy", false)
        set(v) = sp.edit { putBoolean("proxy", v) }
    /** The user's server key (vless://, vpn://, ...). A secret: not part of backups. */
    var proxyKey: String
        get() = str("proxy_key", "")
        set(v) = sp.edit { putString("proxy_key", v) }
    var proxyApps: Set<String>
        get() = sp.getStringSet("proxy_apps", null) ?: DEFAULT_PROXY_APPS
        set(v) = sp.edit { putStringSet("proxy_apps", v) }
    /** false: only [proxyDomains] of these apps go to the server, the rest as before (bypass). */
    var proxyWholeApps: Boolean
        get() = sp.getBoolean("proxy_whole_apps", false)
        set(v) = sp.edit { putBoolean("proxy_whole_apps", v) }
    var proxyDomains: String
        get() = str("proxy_domains", NetLists.current(this).geminiDomains.joinToString("\n"))
        set(v) = sp.edit { putString("proxy_domains", v) }

    // ---- AI Smart DNS (see app.manka.ai): separate from the Xray proxy above.
    // Like engine strategies, AI settings belong to the network profile: generic wifi is the base,
    // mobile and each Wi-Fi SSID inherit it until they have their own value. Probe results are never
    // inherited: a provider measured on one network must not silently be treated as checked on another.
    @Volatile
    var aiProfileKey: String = Profiles.currentType(applicationContext)
        private set

    private val aiProfilePattern = Regex("""^(wifi|mobile|wifi_[0-9a-f]{8})$""")

    /** Switches the AI settings scope to the module's current network key. True when it changed. */
    fun setAiProfile(key: String): Boolean {
        val clean = key.trim().lowercase()
        if (!aiProfilePattern.matches(clean) || clean == aiProfileKey) return false
        aiProfileKey = clean
        touch()
        return true
    }

    fun aiProfileKeys(): Set<String> {
        val out = LinkedHashSet<String>()
        out += "wifi"
        out += "mobile"
        out += knownWifi.keys
        out += aiProfileKey
        val suffix = "(?:enabled|services|overrides|auto_check|state|custom_name|custom_doh)"
        val re = Regex("""^ai_((?:wifi_[0-9a-f]{8})|mobile)_$suffix$""")
        for (k in sp.all.keys) re.matchEntire(k)?.groupValues?.getOrNull(1)?.let(out::add)
        return out
    }

    private fun aiKey(field: String, key: String = aiProfileKey) =
        if (key == "wifi") "ai_$field" else "ai_${key}_$field"

    private fun aiBoolAt(key: String, field: String, def: Boolean): Boolean {
        var k = key
        repeat(4) {
            val pk = aiKey(field, k)
            if (sp.contains(pk)) return sp.getBoolean(pk, def)
            k = Profiles.parent(k) ?: return def
        }
        return def
    }

    private fun aiStringAt(key: String, field: String, def: String): String {
        var k = key
        repeat(4) {
            val pk = aiKey(field, k)
            if (sp.contains(pk)) return sp.getString(pk, def) ?: def
            k = Profiles.parent(k) ?: return def
        }
        return def
    }

    private fun aiServicesAt(key: String): Set<String> {
        var k = key
        repeat(4) {
            val pk = aiKey("services", k)
            if (sp.contains(pk)) return sp.getStringSet(pk, null) ?: emptySet()
            k = Profiles.parent(k) ?: return setOf("chatgpt", "gemini", "claude")
        }
        return setOf("chatgpt", "gemini", "claude")
    }

    fun aiEnabledAt(key: String = aiProfileKey): Boolean = aiBoolAt(key, "enabled", false)
    fun aiServicesAtKey(key: String = aiProfileKey): Set<String> = aiServicesAt(key)
    fun aiOverridesAt(key: String = aiProfileKey): String = aiStringAt(key, "overrides", "")
    fun aiAutoCheckAt(key: String = aiProfileKey): Boolean = aiBoolAt(key, "auto_check", true)
    fun aiCustomNameAt(key: String = aiProfileKey): String = aiStringAt(key, "custom_name", "")
    fun aiCustomDohAt(key: String = aiProfileKey): String = aiStringAt(key, "custom_doh", "")

    /** Only this network's own snapshot; never inherited from a parent profile. */
    fun aiStateAt(key: String = aiProfileKey): String = sp.getString(aiKey("state", key), "") ?: ""

    fun setAiStateAt(key: String, value: String) {
        if (key == aiProfileKey) aiState = value else sp.edit { putString(aiKey("state", key), value) }
    }

    /** Smart DNS for the current network profile is on. */
    var aiEnabled: Boolean
        get() = aiEnabledAt(aiProfileKey)
        set(v) = sp.edit { putBoolean(aiKey("enabled"), v) }
    /** Service ids selected for Smart DNS; inherited from generic Wi-Fi unless overridden on this network. */
    var aiServices: Set<String>
        get() = aiServicesAt(aiProfileKey)
        set(v) = sp.edit { putStringSet(aiKey("services"), v) }
    /** Manual provider pins: "service=provider\n..."; a missing service is chosen automatically. */
    var aiOverrides: String
        get() = aiOverridesAt(aiProfileKey)
        set(v) = sp.edit { putString(aiKey("overrides"), v) }
    var aiAutoCheck: Boolean
        get() = aiAutoCheckAt(aiProfileKey)
        set(v) = sp.edit { putBoolean(aiKey("auto_check"), v) }
    /** Last check result as JSON for this network only (not backed up/inherited). */
    var aiState: String
        get() = aiStateAt(aiProfileKey)
        set(v) = sp.edit { putString(aiKey("state"), v) }
    var aiCustomName: String
        get() = aiCustomNameAt(aiProfileKey)
        set(v) = sp.edit { putString(aiKey("custom_name"), v) }
    var aiCustomDoh: String
        get() = aiCustomDohAt(aiProfileKey)
        set(v) = sp.edit { putString(aiKey("custom_doh"), v) }
    /** Cached remote catalog texts and the time of the last catalog refresh. */
    var aiCatalogServices: String
        get() = str("ai_catalog_services", "")
        set(v) = sp.edit { putString("ai_catalog_services", v) }
    var aiCatalogProviders: String
        get() = str("ai_catalog_providers", "")
        set(v) = sp.edit { putString("ai_catalog_providers", v) }
    var aiCatalogTime: Long
        get() = sp.getLong("ai_catalog_time", 0)
        set(v) = sp.edit { putLong("ai_catalog_time", v) }

    // ---- NetLists (addresses that change with the blocks)
    var netLists: String
        get() = str("net_lists", "")
        set(v) = sp.edit { putString("net_lists", v) }
    var netListsTime: Long
        get() = sp.getLong("net_lists_time", 0)
        set(v) = sp.edit { putLong("net_lists_time", v) }

    // ---- bypass
    var blockQuic: Boolean
        get() = sp.getBoolean("block_quic", false)
        set(v) = sp.edit { putBoolean("block_quic", v) }
    var ipv6: Boolean
        get() = sp.getBoolean("ipv6", true)
        set(v) = sp.edit { putBoolean("ipv6", v) }
    var tcpPorts: String
        get() = str("tcp_ports", "80,443")
        set(v) = sp.edit { putString("tcp_ports", v) }
    var udpPorts: String
        get() = str("udp_ports", "443")
        set(v) = sp.edit { putString("udp_ports", v) }
    var byedpiPorts: String
        get() = str("byedpi_ports", "80,443")
        set(v) = sp.edit { putString("byedpi_ports", v) }
    var fakeSni: String
        get() = str("fake_sni", "www.google.com")
        set(v) = sp.edit { putString("fake_sni", v) }
    /** true: bypass only for [excludedPackages] (whitelist), false: for every app except them. */
    var appsOnly: Boolean
        get() = sp.getBoolean("apps_only", false)
        set(v) = sp.edit { putBoolean("apps_only", v) }
    var excludedPackages: Set<String>
        get() = sp.getStringSet("excluded", null) ?: DEFAULT_DIRECT_PACKAGES
        set(v) = sp.edit { putStringSet("excluded", v) }
    /** DNS while bypass is on: "" = system, "doh:<provider>" (see Applier.DOH) or a plain IPv4 server. */
    var dnsServer: String
        get() = str("dns_server", "doh:google")
        set(v) = sp.edit { putString("dns_server", v) }
    var debugLogs: Boolean
        get() = sp.getBoolean("debug", false)
        set(v) = sp.edit { putBoolean("debug", v) }

    // ---- health check / auto re-selection
    var checkIntervalHours: Int
        get() = sp.getInt("check_interval", 3)
        set(v) = sp.edit { putInt("check_interval", v) }
    var autoReselect: Boolean
        get() = sp.getBoolean("auto_reselect", true)
        set(v) = sp.edit { putBoolean("auto_reselect", v) }
    var healthTargets: List<String>
        get() = str("health_targets", "").split('\n').filter { it.isNotBlank() }
        set(v) = sp.edit { putString("health_targets", v.joinToString("\n")) }
    var lastCheckTime: Long
        get() = sp.getLong("last_check_time", 0)
        set(v) = sp.edit { putLong("last_check_time", v) }
    var lastCheckRate: Int
        get() = sp.getInt("last_check_rate", -1)
        set(v) = sp.edit { putInt("last_check_rate", v) }

    // ---- auto selection form
    var autoGroups: Set<String>
        get() = sp.getStringSet("auto_groups", setOf("youtube", "discord", "general")) ?: emptySet()
        set(v) = sp.edit { putStringSet("auto_groups", v) }
    var customSites: String
        get() = str("custom_sites", "")
        set(v) = sp.edit { putString("custom_sites", v) }
    /**
     * Safe default: only hosts from installed domain lists are processed by the general strategy;
     * the rest goes direct. Services with their own hostlists are independent of this switch.
     */
    var listOnly: Boolean
        get() = sp.getBoolean("list_only", true)
        set(v) = sp.edit { putBoolean("list_only", v) }
    var autoFullMode: Boolean
        get() = sp.getBoolean("auto_full", false)
        set(v) = sp.edit { putBoolean("auto_full", v) }
    var autoIncludeStore: Boolean
        get() = sp.getBoolean("auto_store", true)
        set(v) = sp.edit { putBoolean("auto_store", v) }
    var autoByeByeDpi: Boolean
        get() = sp.getBoolean("auto_byebyedpi", true)
        set(v) = sp.edit { putBoolean("auto_byebyedpi", v) }
    var autoRequests: Int
        get() = sp.getInt("auto_requests", 1)
        set(v) = sp.edit { putInt("auto_requests", v) }
    var autoTimeoutSec: Int
        get() = sp.getInt("auto_timeout", 5)
        set(v) = sp.edit { putInt("auto_timeout", v) }

    /** zapret / zapret2: extra profile for Discord voice (UDP). */
    var discordVoice: Boolean
        get() = sp.getBoolean("discord_voice", false)
        set(v) = sp.edit { putBoolean("discord_voice", v) }
    /** Blocked Meta addresses (WhatsApp, Instagram, Facebook) are sent to a reachable Meta edge (module META_FIX). */
    var metaFix: Boolean
        get() = sp.getBoolean("meta_fix", true)
        set(v) = sp.edit { putBoolean("meta_fix", v) }
    /** Bypass and DNS for devices connected to the phone's hotspot / USB / Bluetooth tethering. */
    var hotspot: Boolean
        get() = sp.getBoolean("hotspot", false)
        set(v) = sp.edit { putBoolean("hotspot", v) }
    /** Ongoing notification with the bypass state and an on/off action. */
    var statusNotification: Boolean
        get() = sp.getBoolean("status_notification", false)
        set(v) = sp.edit { putBoolean("status_notification", v) }

    // ---- service status (home screen)
    /** Target group id -> share of hosts that opened, from the last check. */
    var serviceStatus: Map<String, Int>
        get() = str("service_status", "").split(';').mapNotNull { e ->
            val k = e.substringBefore('=', "")
            val v = e.substringAfter('=', "").toIntOrNull()
            if (k.isEmpty() || v == null) null else k to v
        }.toMap()
        set(v) = sp.edit { putString("service_status", v.entries.joinToString(";") { "${it.key}=${it.value}" }) }
    /** Group id -> hosts that did not open in the last check. */
    var serviceFailed: Map<String, List<String>>
        get() = str("service_failed", "").split(';').mapNotNull { e ->
            val k = e.substringBefore('=', "")
            if (k.isEmpty()) null else k to e.substringAfter('=').split(',').filter { it.isNotBlank() }
        }.toMap()
        set(v) = sp.edit { putString("service_failed", v.entries.joinToString(";") { "${it.key}=${it.value.joinToString(",")}" }) }
    /** Hosts of the background check (lastCheckRate) that did not open. */
    var lastCheckFailed: List<String>
        get() = str("last_check_failed", "").split(',').filter { it.isNotBlank() }
        set(v) = sp.edit { putString("last_check_failed", v.joinToString(",")) }
    /** Exit country of the proxy server, from the last check ("KZ"). */
    var proxyCountry: String
        get() = str("proxy_country", "")
        set(v) = sp.edit { putString("proxy_country", v) }
    var serviceStatusTime: Long
        get() = sp.getLong("service_status_time", 0)
        set(v) = sp.edit { putLong("service_status_time", v) }

    // ---- store auto update
    var autoStoreUpdate: Boolean
        get() = sp.getBoolean("auto_store_update", true)
        set(v) = sp.edit { putBoolean("auto_store_update", v) }
    var storeCheckTime: Long
        get() = sp.getLong("store_check_time", 0)
        set(v) = sp.edit { putLong("store_check_time", v) }

    // ---- backup
    /** Every setting with its type, for the backup file. */
    fun exportAll(): Map<String, Any?> = sp.all.filterKeys { backedUp(it) }

    fun importAll(values: Map<String, Any?>) {
        val recovering = recoveryPending
        guarded.privileged {
            if (recovering) clear() else sp.all.keys.filter { backedUp(it) }.forEach { remove(it) }
            values.forEach { (k, v) ->
                if (!backedUp(k)) return@forEach
                @Suppress("UNCHECKED_CAST")
                when (v) {
                    is Boolean -> putBoolean(k, v)
                    is Int -> putInt(k, v)
                    is Long -> putLong(k, v)
                    is Float -> putFloat(k, v)
                    is String -> putString(k, v)
                    is Set<*> -> putStringSet(k, (v as Set<Any?>).map { it.toString() }.toSet())
                }
            }
        }
        touch()
    }

    // ---- self update
    var lastUpdateCheck: Long
        get() = sp.getLong("update_check", 0)
        set(v) = sp.edit { putLong("update_check", v) }
    /** Set before installing a new APK: the new version then updates the module by itself. */
    var moduleUpdatePending: Boolean
        get() = sp.getBoolean("module_update_pending", false)
        set(v) = sp.edit { putBoolean("module_update_pending", v) }

    // ---- store
    fun kitVersion(storeId: String): String? = sp.getString("kit_$storeId", null)
    fun setKitVersion(storeId: String, version: String?) = sp.edit {
        if (version == null) remove("kit_$storeId") else putString("kit_$storeId", version)
    }
    /** Kits of older versions were cleaned and the app's full copies dropped (StoreRepository.compactKits). */
    var kitsCompacted: Boolean
        get() = sp.getBoolean("kits_compacted", false)
        set(v) = sp.edit { putBoolean("kits_compacted", v) }
    var bundledKitsImported: String
        get() = str("bundled_kits", "")
        set(v) = sp.edit { putString("bundled_kits", v) }

    companion object {
        private const val MAIN = "main"
        /**
         * Google app (Assistant / Gemini), the Gemini app and the watch companions: a watch on
         * Bluetooth goes online through them (Gemini on a Galaxy Watch6 was seen doing so).
         */
        /** Reachable system Google services that must bypass the aggressive DPI engine. */
        val DEFAULT_DIRECT_PACKAGES = setOf(
            "com.google.android.gms", "com.google.android.gsf",
        )

        val DEFAULT_PROXY_APPS = setOf(
            "com.google.android.googlequicksearchbox", "com.google.android.apps.bard",
            "com.samsung.wearable.watch4plugin", "com.samsung.wearable.watch5plugin",
            "com.samsung.wearable.watch6plugin", "com.samsung.wearable.watch7plugin",
            "com.google.android.apps.wear.companion",
        )
    }

    /** Device state and secrets that must not travel with a backup: install markers, update bookkeeping, the proxy key. */
    private fun backedUp(key: String) = !key.startsWith("kit_") && !Regex("""^ai_(?:wifi_[0-9a-f]{8}|mobile)_state$""").matches(key) && key !in setOf(
        "bundled_kits", "update_check", "module_update_pending", "store_check_time", "service_status", "service_status_time",
        "last_check_time", "last_check_rate", "dns_v2", "proxy_key", "tgws_secret", "kits_compacted", "net_lists", "net_lists_time", "service_failed", "last_check_failed", "proxy_country",
        "ai_state", "ai_catalog_services", "ai_catalog_providers", "ai_catalog_time",
    )

    private fun newSecret(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

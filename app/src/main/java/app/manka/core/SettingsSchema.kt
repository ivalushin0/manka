package app.manka.core

/** The type a stored preferences value must have; anything else is corruption, not a default. */
enum class PrefType {
    BOOL, INT, LONG, FLOAT, STRING, SET;

    companion object {
        fun of(value: Any?): PrefType? = when (value) {
            is Boolean -> BOOL
            is Int -> INT
            is Long -> LONG
            is Float -> FLOAT
            is String -> STRING
            is Set<*> -> SET
            else -> null
        }
    }
}

/**
 * Every key [Prefs] reads with a typed getter and the type it expects there.
 *
 * Keys are only checked, never rewritten: an unknown key (a newer build, a value another
 * component stores) is left alone, so no existing key and no migration is invalidated.
 */
object SettingsSchema {
    const val PREFS_NAME = "manka"

    private val exact: Map<String, PrefType> = mapOf(
        "enabled" to PrefType.BOOL,
        "custom_services" to PrefType.STRING,
        "known_wifi" to PrefType.SET,
        "tgws" to PrefType.BOOL,
        "tgws_port" to PrefType.INT,
        "tgws_secret" to PrefType.STRING,
        "tgws_pool" to PrefType.INT,
        "tgws_cf" to PrefType.BOOL,
        "tgws_dc_ips" to PrefType.STRING,
        "tgws_extra" to PrefType.STRING,
        "proxy" to PrefType.BOOL,
        "proxy_key" to PrefType.STRING,
        "proxy_apps" to PrefType.SET,
        "proxy_whole_apps" to PrefType.BOOL,
        "proxy_domains" to PrefType.STRING,
        "ai_enabled" to PrefType.BOOL,
        "ai_services" to PrefType.SET,
        "ai_overrides" to PrefType.STRING,
        "ai_auto_check" to PrefType.BOOL,
        "ai_state" to PrefType.STRING,
        "ai_custom_name" to PrefType.STRING,
        "ai_custom_doh" to PrefType.STRING,
        "ai_catalog_services" to PrefType.STRING,
        "ai_catalog_providers" to PrefType.STRING,
        "ai_catalog_time" to PrefType.LONG,
        "net_lists" to PrefType.STRING,
        "net_lists_time" to PrefType.LONG,
        "block_quic" to PrefType.BOOL,
        "allowlist_routing_v1" to PrefType.BOOL,
        "ai_profile_state_v1" to PrefType.BOOL,
        "direct_google_v1" to PrefType.BOOL,
        "ipv6" to PrefType.BOOL,
        "tcp_ports" to PrefType.STRING,
        "udp_ports" to PrefType.STRING,
        "byedpi_ports" to PrefType.STRING,
        "fake_sni" to PrefType.STRING,
        "apps_only" to PrefType.BOOL,
        "excluded" to PrefType.SET,
        "dns_server" to PrefType.STRING,
        "dns_v2" to PrefType.BOOL,
        "debug" to PrefType.BOOL,
        "check_interval" to PrefType.INT,
        "auto_reselect" to PrefType.BOOL,
        "health_targets" to PrefType.STRING,
        "last_check_time" to PrefType.LONG,
        "last_check_rate" to PrefType.INT,
        "auto_groups" to PrefType.SET,
        "custom_sites" to PrefType.STRING,
        "list_only" to PrefType.BOOL,
        "auto_full" to PrefType.BOOL,
        "auto_store" to PrefType.BOOL,
        "auto_byebyedpi" to PrefType.BOOL,
        "auto_requests" to PrefType.INT,
        "auto_timeout" to PrefType.INT,
        "discord_voice" to PrefType.BOOL,
        "meta_fix" to PrefType.BOOL,
        "hotspot" to PrefType.BOOL,
        "status_notification" to PrefType.BOOL,
        "service_status" to PrefType.STRING,
        "service_failed" to PrefType.STRING,
        "last_check_failed" to PrefType.STRING,
        "proxy_country" to PrefType.STRING,
        "service_status_time" to PrefType.LONG,
        "auto_store_update" to PrefType.BOOL,
        "store_check_time" to PrefType.LONG,
        "update_check" to PrefType.LONG,
        "module_update_pending" to PrefType.BOOL,
        "kits_compacted" to PrefType.BOOL,
        "bundled_kits" to PrefType.STRING,
    )

    /** Keys with a per-profile / per-preset / per-service suffix. */
    private val prefixes: List<Pair<String, PrefType>> = listOf(
        "engine" to PrefType.STRING,
        "active_" to PrefType.STRING,
        "svc_" to PrefType.STRING,
        "opt_" to PrefType.INT,
        "flag_" to PrefType.BOOL,
        "baseline_rate" to PrefType.INT,
        "kit_" to PrefType.STRING,
    )

    /** The type [key] is read with, or null when nothing in this build reads it with a typed getter. */
    fun expected(key: String): PrefType? {
        exact[key]?.let { return it }
        prefixes.firstOrNull { key.startsWith(it.first) }?.let { return it.second }
        val m = AI_PROFILE.matchEntire(key) ?: return null
        return when (m.groupValues[2]) {
            "enabled", "auto_check" -> PrefType.BOOL
            "services" -> PrefType.SET
            "overrides", "state", "custom_name", "custom_doh" -> PrefType.STRING
            else -> null
        }
    }

    private val AI_PROFILE = Regex("""^ai_((?:wifi_[0-9a-f]{8})|mobile)_(enabled|auto_check|services|overrides|state|custom_name|custom_doh)$""")

    /** Human readable problems of the stored values; empty means every known key has the right type. */
    fun problems(entries: Map<String, Any?>): List<String> = entries.mapNotNull { (key, value) ->
        val want = expected(key) ?: return@mapNotNull null
        val got = PrefType.of(value) ?: return@mapNotNull "ключ $key: неизвестный тип значения"
        if (got == want) null else "ключ $key: ожидался $want, получено $got"
    }
}

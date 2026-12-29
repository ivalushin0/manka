package app.manka.ai

/** Pure rules of the AI Smart DNS feature: catalog validation, coverage, selection and dnsproxy rules. */
object AiLogic {
    /**
     * Version of the provider verification algorithm. Version 2 added sign-in domain checks; later
     * bumps invalidate snapshots after expanding the AI domain catalogue, static-CDN probe rules and
     * DNS provider generation. A snapshot produced by another version must not build rules.
     */
    const val AI_CHECK_VERSION = 5

    private val DOMAIN = Regex("""^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$""")
    private val ID = Regex("""^[a-z0-9_]{1,32}$""")
    private val DOH = Regex("""^https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?(/[a-zA-Z0-9._~%/=+-]*)?$""")

    /** A snapshot is current only when it was produced by [AI_CHECK_VERSION]. */
    fun stateIsCurrent(state: AiState): Boolean = state.checkVersion == AI_CHECK_VERSION

    /** Snapshot that may be used for rules/UI: a legacy one is replaced by an empty state. */
    fun effectiveState(state: AiState): AiState = if (stateIsCurrent(state)) state else AiState()

    fun cleanDomain(value: String): String? {
        val d = value.trim().trimEnd('.').lowercase()
        if (d.length > 253 || !DOMAIN.matches(d)) return null
        // a numeric last label is an IP address, not a host name
        if (d.substringAfterLast('.').all { it.isDigit() }) return null
        return d
    }

    fun validDoh(url: String): Boolean = DOH.matches(url.trim()) && url.trim().length <= 300

    private fun validIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && (p.toIntOrNull() ?: 256) in 0..255 }
    }

    /** Plain UDP upstream: IPv4 or IPv4:port (port 13-65535). */
    fun validUdp(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty() || v.length > 21) return false
        val parts = v.split(':')
        if (parts.size > 2 || !validIpv4(parts[0])) return false
        if (parts.size == 2) {
            val p = parts[1].toIntOrNull() ?: return false
            if (p !in 1..65535) return false
        }
        return true
    }

    /** Endpoint string for dnsproxy: DoH URL or plain UDP address. */
    fun endpoint(p: AiProvider): String? = when {
        validDoh(p.doh) -> p.doh.trim()
        validUdp(p.udp) -> p.udp.trim()
        else -> null
    }

    /** Resolver IP to exempt from our own :53 redirect when [endpoint] is plain UDP. */
    fun plainResolverIp(p: AiProvider): String? =
        if (validDoh(p.doh)) null else if (validUdp(p.udp)) p.udp.trim().substringBefore(':') else null

    /** Normalizes services from a JSON catalog; rejects malformed entries instead of passing them to dnsproxy. */
    fun sanitizeServices(file: AiServicesFile): List<AiService> {
        val seen = HashSet<String>()
        return file.services.mapNotNull { raw ->
            val id = raw.id.trim().lowercase()
            if (!ID.matches(id) || !seen.add(id)) return@mapNotNull null
            val domains = raw.domains.mapNotNull { cleanDomain(it) }.distinct()
            if (domains.isEmpty()) return@mapNotNull null
            val probeHost = cleanDomain(raw.probeHost) ?: domains.first()
            val probeDomains = (raw.probeDomains.mapNotNull { cleanDomain(it) } + probeHost).distinct()
                .ifEmpty { listOf(probeHost) }
            val mode = raw.probeMode.trim().lowercase().takeIf { it in setOf("trace", "title", "status") } ?: "status"
            val path = raw.probePath.trim().takeIf { it.startsWith("/") && it.length <= 200 && ' ' !in it } ?: "/"
            val name = raw.name.trim().ifEmpty { id }
            AiService(
                id = id,
                name = name,
                vendor = raw.vendor.trim(),
                default = raw.default,
                domains = (domains + probeHost).distinct(),
                probeDomains = probeDomains,
                probeHost = probeHost,
                probePath = path,
                probeMode = mode,
                expect = raw.expect.trim(),
            )
        }
    }

    fun sanitizeProviders(file: AiProvidersFile): List<AiProvider> {
        val seen = HashSet<String>()
        return file.providers.mapNotNull { raw ->
            val id = raw.id.trim().lowercase()
            val doh = raw.doh.trim()
            val udp = raw.udp.trim()
            if (!ID.matches(id) || id == CUSTOM_ID || !seen.add(id)) return@mapNotNull null
            if (!validDoh(doh) && !validUdp(udp)) return@mapNotNull null
            AiProvider(
                id = id,
                name = raw.name.trim().ifEmpty { id },
                doh = if (validDoh(doh)) doh else "",
                note = raw.note.trim(),
                udp = if (validUdp(udp)) udp else "",
                skipServices = raw.skipServices.map { it.trim().lowercase() }.filter { ID.matches(it) }.distinct(),
            )
        }
    }

    const val CUSTOM_ID = "custom"

    /** Whether this provider is allowed to be used for [serviceId] (catches app-only restrictions). */
    fun supports(provider: AiProvider, serviceId: String): Boolean = serviceId !in provider.skipServices

    private val STATIC_LABELS = setOf("cdn", "static", "assets", "img", "js", "files")
    private val AUTH_LABELS = setOf(
        "auth", "auth0", "accounts", "account", "login", "signin", "sign-in", "sso",
        "oauth", "oauth2", "authentication", "identity", "idp",
    )
    private val AUTH_PREFIXES = listOf("auth-", "auth0-", "login-", "signin-")

    /**
     * Labels that identify a sign-in/account edge rather than a static asset. Providers sometimes route
     * the landing page correctly while their shared IP only has a certificate for that one hostname;
     * login then dies on TLS, so these domains are checked over HTTPS, not only over DNS.
     *
     * Static assets used by an identity page (cdn.auth0.com, static.*) load directly even when the
     * provider does not hijack that CDN: they belong in the routing list but must not disqualify a
     * provider from signing in.
     */
    fun isAuthDomain(domain: String): Boolean {
        val labels = domain.trim().trimEnd('.').lowercase().split('.').filter { it.isNotEmpty() }
        if (labels.isEmpty()) return false
        val first = labels.first()
        if (first in STATIC_LABELS) return false
        return labels.any { label ->
            label in AUTH_LABELS || AUTH_PREFIXES.any { label.startsWith(it) }
        }
    }

    /**
     * Domains that must both be proxied by DNS and answer over HTTPS through the provider's edge:
     * the declared probe domains, the primary probe host and every sign-in domain of the service.
     */
    fun probeDomains(service: AiService): List<String> {
        val out = ArrayList<String>()
        val all = service.probeDomains + service.probeHost + service.domains.filter { isAuthDomain(it) }
        for (d in all) {
            val clean = cleanDomain(d) ?: continue
            if (clean !in out) out.add(clean)
        }
        return out
    }

    /** Proxy IPs worth probing: not a sinkhole, not part of the baseline answer, deduplicated. */
    fun proxyIps(answers: List<String>, baseline: Set<String>, limit: Int): List<String> {
        val out = ArrayList<String>()
        for (ip in answers) {
            if (ip == "0.0.0.0" || ip == "::" || ip in baseline || ip in out) continue
            out.add(ip)
            if (out.size == limit) break
        }
        return out
    }

    /** Provider's answer really points somewhere other than normal DNS: non-empty, not 0.0.0.0, differs from baseline. */
    fun isProxyAnswer(answers: List<String>?, baseline: List<String>?): Boolean {
        if (answers.isNullOrEmpty() || baseline.isNullOrEmpty()) return false
        if (answers.any { it == "0.0.0.0" || it == "::" }) return false
        val base = baseline.toSet()
        return answers.any { it !in base }
    }

    /**
     * Best provider for a service: a manual pin wins if it is among the working results; otherwise the
     * working provider with the lowest latency (the catalog order breaks ties).
     */
    fun chooseProvider(serviceId: String, results: List<AiProviderResult>, override: String?): String? =
        chooseProviderSticky(serviceId, results, override, null)

    /**
     * Hysteresis-aware provider selection matching PC Manka:
     * keeps [current] while it is still working unless the fastest challenger is BOTH at least 35%
     * faster and at least 350 ms faster. Eliminates 30-minute dnsproxy restart churn on normal jitter
     * while failing over immediately when the current provider drops.
     */
    fun chooseProviderSticky(
        serviceId: String,
        results: List<AiProviderResult>,
        override: String?,
        current: String?,
    ): String? {
        val working = results.filter { it.ok }.sortedBy { it.latencyMs }
        if (override != null) {
            return working.firstOrNull { it.providerId == override }?.providerId
        }
        val best = working.firstOrNull() ?: return null
        if (!current.isNullOrBlank()) {
            val cur = working.firstOrNull { it.providerId == current }
            if (cur != null) {
                val muchFaster = best.latencyMs * 100L <= cur.latencyMs * 65L &&
                    cur.latencyMs - best.latencyMs >= 350L
                return if (muchFaster) best.providerId else cur.providerId
            }
        }
        return best.providerId
    }

    /** One dnsproxy rule per selected service that has a working/manual provider. */
    fun rules(
        services: List<AiService>,
        selected: Set<String>,
        chosen: Map<String, String>,
        providers: List<AiProvider>,
    ): String {
        val byId = providers.associateBy { it.id }
        val groups = LinkedHashMap<String, MutableList<String>>()
        val used = HashSet<String>()
        for (s in services) {
            if (s.id !in selected) continue
            val pid = chosen[s.id] ?: continue
            val p = byId[pid] ?: continue
            // a provider excluded for this service never gets a rule, whatever the stored state says
            if (!supports(p, s.id)) continue
            val ep = endpoint(p) ?: continue
            val list = groups.getOrPut(pid) { ArrayList() }
            for (d in s.domains) if (used.add(d)) list.add(d)
        }
        return buildString {
            for ((pid, domains) in groups) {
                val p = byId[pid] ?: continue
                val ep = endpoint(p) ?: continue
                if (domains.isEmpty()) continue
                append("[/").append(domains.joinToString("/")).append("/]").append(ep).append('\n')
            }
        }
    }

    /** Parses "svc=provider" lines into a map; unknown junk is ignored. */
    fun parseOverrides(text: String): Map<String, String> = text.lineSequence()
        .mapNotNull { line -> line.indexOf('=').takeIf { it > 0 }?.let { line.substring(0, it).trim() to line.substring(it + 1).trim() } }
        .filter { (k, v) -> ID.matches(k) && ID.matches(v) }
        .toMap()

    fun formatOverrides(map: Map<String, String>): String =
        map.filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }.entries.joinToString("\n") { "${it.key}=${it.value}" }
}

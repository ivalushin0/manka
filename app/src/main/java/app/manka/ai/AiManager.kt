package app.manka.ai

import android.content.Context
import app.manka.R
import app.manka.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Smart DNS for AI services, separate from the Xray proxy:
 * probes DoH providers once, picks the lowest-latency working provider per service and turns the
 * choice into per-domain dnsproxy upstream rules (see docs/PLAN-AI.md).
 */
class AiManager(private val context: Context, private val prefs: Prefs) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    // UI observes these explicit flows instead of re-reading SharedPreferences through a timing-
    // dependent remember(version): the fresh report must appear immediately when check() finishes,
    // and clearing a pin must relabel its chip without restarting the app.
    private val _state = MutableStateFlow(readState())
    val state: StateFlow<AiState> = _state
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision
    private val _catalog = MutableStateFlow(AiCatalogRepo.load(context, prefs))
    val catalog: StateFlow<AiCatalog> = _catalog
    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking
    private val _progress = MutableStateFlow("")
    val progress: StateFlow<String> = _progress
    private val mutex = Mutex()

    fun readState(): AiState = readStateAt(prefs.aiProfileKey)

    /** Snapshot of exactly this network profile; results are never inherited from another network. */
    fun readStateAt(profile: String): AiState =
        AiLogic.effectiveState(
            runCatching { json.decodeFromString(AiState.serializer(), prefs.aiStateAt(profile)) }.getOrDefault(AiState()),
        )

    private fun saveState(state: AiState, profile: String) {
        val encoded = json.encodeToString(AiState.serializer(), state)
        // A check can finish just after Android switched network. It still belongs to the network
        // it measured, not to the newly connected one.
        prefs.setAiStateAt(profile, encoded)
        if (profile == prefs.aiProfileKey) _state.value = state
        touch()
    }

    /** Signals a change of AI preferences that lives outside [AiState] (enabled, selection, auto-check). */
    fun touch() {
        _revision.value = _revision.value + 1
    }

    /** Called by UI/workers after the active network profile key changed: show that network's own state. */
    fun profileChanged() {
        _state.value = readState()
        touch()
    }

    fun reloadCatalog() {
        _catalog.value = AiCatalogRepo.load(context, prefs)
        touch()
    }

    suspend fun refreshCatalog(force: Boolean = false): Boolean {
        val changed = AiCatalogRepo.refresh(context, prefs, force)
        reloadCatalog()
        return changed
    }

    fun selected(cat: AiCatalog = _catalog.value): Set<String> = selectedAt(prefs.aiProfileKey, cat)

    fun selectedAt(profile: String, cat: AiCatalog = _catalog.value): Set<String> {
        val known = cat.services.map { it.id }.toSet()
        return prefs.aiServicesAtKey(profile).filter { it in known }.toSet()
    }

    fun overrides(): Map<String, String> = overridesAt(prefs.aiProfileKey)

    fun overridesAt(profile: String): Map<String, String> = AiLogic.parseOverrides(prefs.aiOverridesAt(profile))

    fun customProvider(): AiProvider? = customProviderAt(prefs.aiProfileKey)

    fun customProviderAt(profile: String): AiProvider? {
        val doh = prefs.aiCustomDohAt(profile).trim()
        if (!AiLogic.validDoh(doh)) return null
        return AiProvider(
            id = AiLogic.CUSTOM_ID,
            name = prefs.aiCustomNameAt(profile).trim().ifEmpty { "Custom DoH" },
            doh = doh,
        )
    }

    fun providers(cat: AiCatalog = _catalog.value): List<AiProvider> = providersAt(prefs.aiProfileKey, cat)

    fun providersAt(profile: String, cat: AiCatalog = _catalog.value): List<AiProvider> =
        cat.providers + listOfNotNull(customProviderAt(profile))

    /**
     * Effective provider for a service on the current network: a manual pin only counts when its
     * result on this network was successful. Legacy/foreign snapshots never select anything.
     */
    fun chosenFor(serviceId: String, state: AiState = readState(), cat: AiCatalog = _catalog.value): String? =
        chosenForProfile(prefs.aiProfileKey, serviceId, state, cat)

    private fun chosenForProfile(profile: String, serviceId: String, state: AiState, cat: AiCatalog): String? {
        if (!AiLogic.stateIsCurrent(state)) return null
        val ov = overridesAt(profile)[serviceId]
        val pid = if (ov != null) {
            state.result(serviceId, ov)?.takeIf { it.ok }?.providerId
        } else {
            state.service(serviceId)?.chosen?.takeIf { chosen -> state.result(serviceId, chosen)?.ok == true }
        } ?: return null
        val provider = providersAt(profile, cat).firstOrNull { it.id == pid } ?: return null
        return if (AiLogic.supports(provider, serviceId)) pid else null
    }

    /** Rules for the module's AI dnsproxy for the current network profile. */
    fun rules(cat: AiCatalog = _catalog.value, state: AiState = readState()): String =
        rulesForProfile(prefs.aiProfileKey, cat, state)

    private fun rulesForProfile(
        profile: String,
        cat: AiCatalog = _catalog.value,
        state: AiState = readStateAt(profile),
    ): String {
        if (!prefs.aiEnabledAt(profile)) return ""
        val selected = selectedAt(profile, cat)
        if (selected.isEmpty()) return ""
        val chosen = selected.mapNotNull { id -> chosenForProfile(profile, id, state, cat)?.let { id to it } }.toMap()
        return AiLogic.rules(cat.services, selected, chosen, providersAt(profile, cat))
    }

    /**
     * Materialised rules for every known network: wifi base, mobile, remembered SSIDs and profiles
     * with stored AI settings. Empty values are explicit disable markers (module must not inherit wifi).
     */
    fun rulesByProfile(cat: AiCatalog = _catalog.value): Map<String, String> =
        prefs.aiProfileKeys().sorted().associateWith { key -> rulesForProfile(key, cat, readStateAt(key)) }

    fun selectService(serviceId: String, on: Boolean) {
        prefs.aiServices = if (on) prefs.aiServices + serviceId else prefs.aiServices - serviceId
        touch()
    }

    fun setOverride(serviceId: String, providerId: String?) {
        val map = overrides().toMutableMap()
        if (providerId == null) map.remove(serviceId) else map[serviceId] = providerId
        prefs.aiOverrides = AiLogic.formatOverrides(map)
        touch()
    }

    fun setCustomProvider(name: String, doh: String) {
        prefs.aiCustomName = name.trim()
        prefs.aiCustomDoh = doh.trim()
        touch()
    }

    fun clearCustomProvider() {
        prefs.aiCustomName = ""
        prefs.aiCustomDoh = ""
        // pins to the removed provider no longer make sense
        val map = overrides().toMutableMap()
        if (map.values.any { it == AiLogic.CUSTOM_ID }) {
            map.entries.removeAll { it.value == AiLogic.CUSTOM_ID }
            prefs.aiOverrides = AiLogic.formatOverrides(map)
        }
        touch()
    }

    private fun baseline(domain: String, cache: ConcurrentHashMap<String, List<String>>): List<String>? {
        cache[domain]?.let { if (it.isNotEmpty()) return it }
        val r = AiProbe.localBaseline(domain, 4500) ?: return null
        if (r.rcode != 0 || r.addresses.isEmpty()) return null
        cache[domain] = r.addresses
        return r.addresses
    }

    private suspend fun queryProvider(provider: AiProvider, domain: String): DnsAnswer {
        val ep = AiLogic.endpoint(provider) ?: throw java.io.IOException("провайдер без адреса")
        return if (AiLogic.validDoh(provider.doh)) AiProbe.doh(provider.doh, domain, DOH_TIMEOUT)
        else AiProbe.udp(provider.udp, domain, DOH_TIMEOUT)
    }

    /**
     * Plain-UDP resolver IPs from the catalog (module exemptions). They are advertised for every
     * profile, so switching network cannot leave a newly selected plain resolver trapped by our
     * own :53 redirect. Only real built-in endpoints can appear here, never user-supplied strings.
     */
    fun plainUpstreams(cat: AiCatalog = _catalog.value, state: AiState = readState()): String =
        (cat.providers + listOfNotNull(customProviderAt(prefs.aiProfileKey))).mapNotNull { AiLogic.plainResolverIp(it) }
            .distinct().joinToString(" ")

    /**
     * Verifies that the provider edge for one extra domain completes TLS with a certificate valid for
     * that exact hostname. Auth domains must also answer HTTP 2xx/3xx; API/CDN aliases may return 4xx
     * for "/" (their transport and certificate are what matter).
     */
    private suspend fun secondaryProbe(domain: String, ips: List<String>): Result<Long> {
        if (ips.isEmpty()) return Result.failure(java.io.IOException("нет IP для проверки TLS"))
        val mode = if (AiLogic.isAuthDomain(domain)) "status" else "reachable"
        val replies = coroutineScope {
            ips.map { ip ->
                async(Dispatchers.IO) { AiProbe.httpsProbe(domain, ip, "/", mode, "", HTTPS_TIMEOUT) }
            }.awaitAll()
        }
        val best = replies.filter { it.ok }.minByOrNull { it.ttfbMs }
        if (best != null) return Result.success(best.ttfbMs)
        val error = replies.firstOrNull { it.error.isNotBlank() }?.error ?: "HTTPS не ответил"
        return Result.failure(java.io.IOException(error))
    }

    private suspend fun probePair(service: AiService, provider: AiProvider, cache: ConcurrentHashMap<String, List<String>>): AiProviderResult {
        val domains = AiLogic.probeDomains(service)
        val total = domains.size
        if (total == 0) return AiProviderResult(providerId = provider.id, error = "нет доменов для проверки")
        // Not every resolver that opens the website runs the native app (country check, app APIs).
        // Known provider+service exclusions come from the refreshable catalog, so no latency score
        // can make Manka auto-pick a provider that fails the real app.
        if (!AiLogic.supports(provider, service.id)) {
            return AiProviderResult(providerId = provider.id, ok = false, total = total, error = "не подходит для приложения")
        }
        if (AiLogic.endpoint(provider) == null) {
            return AiProviderResult(providerId = provider.id, ok = false, total = total, error = "неподдерживаемый endpoint")
        }
        val replies = coroutineScope {
            domains.map { d ->
                async(Dispatchers.IO) { d to runCatching { queryProvider(provider, d) } }
            }.awaitAll()
        }
        var covered = 0
        var dnsMs = 0L
        var lastError = ""
        val missing = ArrayList<String>()
        val answers = HashMap<String, List<String>>()
        val baselines = HashMap<String, List<String>>()
        for ((domain, result) in replies) {
            val reply = result.getOrNull()
            if (reply == null) {
                missing.add(domain)
                lastError = "DoH не ответил"
                continue
            }
            dnsMs = maxOf(dnsMs, reply.elapsedMs)
            if (reply.rcode != 0) {
                missing.add(domain)
                lastError = "rcode ${reply.rcode}"
                continue
            }
            val base = baseline(domain, cache)
            if (base == null) {
                missing.add(domain)
                lastError = "обычный DNS 10853 недоступен"
                continue
            }
            if (AiLogic.isProxyAnswer(reply.addresses, base)) {
                covered++
                answers[domain] = reply.addresses
                baselines[domain] = base
            } else {
                missing.add(domain)
                lastError = if (reply.addresses.isEmpty()) "нет A-записи" else "DNS не подменяется"
            }
        }
        if (covered < total) {
            return AiProviderResult(
                providerId = provider.id,
                ok = false,
                coverage = covered,
                total = total,
                error = if (covered == 0) lastError.ifBlank { "нет покрытия" } else "частично $covered/$total: ${missing.joinToString(", ")}",
            )
        }
        val hostAnswers = answers[service.probeHost] ?: return AiProviderResult(
            providerId = provider.id, ok = false, coverage = covered, total = total, error = "нет ответа для ${service.probeHost}",
        )
        val hostBase = baselines[service.probeHost].orEmpty().toSet()
        val ips = AiLogic.proxyIps(hostAnswers, hostBase, 3)
        if (ips.isEmpty()) {
            return AiProviderResult(providerId = provider.id, ok = false, coverage = covered, total = total, error = "нет подходящих IP")
        }
        // Verify API/CDN/auth aliases concurrently with the landing-page probe. DNS alone is not enough:
        // one popular provider maps every domain to the same edge IP, which serves chatgpt.com but
        // presents the wrong TLS certificate for auth.openai.com/api.openai.com.
        val extraDomains = domains.filter { it != service.probeHost }
        val (hostProbes, extraResults) = coroutineScope {
            val primary = ips.map { ip ->
                async(Dispatchers.IO) {
                    AiProbe.httpsProbe(service.probeHost, ip, service.probePath, service.probeMode, service.expect, HTTPS_TIMEOUT)
                }
            }
            val secondary = extraDomains.map { domain ->
                async(Dispatchers.IO) {
                    val base = baselines[domain].orEmpty().toSet()
                    domain to secondaryProbe(domain, AiLogic.proxyIps(answers[domain].orEmpty(), base, 2))
                }
            }
            primary.awaitAll() to secondary.awaitAll()
        }
        // a single broken alias disqualifies the provider: the app would fail at sign-in or in the API
        val failedExtra = extraResults.firstOrNull { it.second.isFailure }
        if (failedExtra != null) {
            val reason = failedExtra.second.exceptionOrNull()?.message ?: "HTTPS не ответил"
            return AiProviderResult(
                providerId = provider.id,
                ok = false,
                coverage = covered,
                total = total,
                error = "${failedExtra.first}: $reason",
            )
        }
        val good = hostProbes.filter { it.ok }.minByOrNull { it.ttfbMs }
        if (good != null) {
            val extraMs = extraResults.mapNotNull { it.second.getOrNull() }.maxOrNull() ?: 0L
            return AiProviderResult(
                providerId = provider.id,
                ok = true,
                latencyMs = dnsMs + maxOf(good.ttfbMs, extraMs),
                coverage = covered,
                total = total,
                exitCountry = good.exitCountry,
            )
        }
        val lastProbe = hostProbes.mapNotNull { it.error.takeIf { e -> e.isNotBlank() } }.firstOrNull().orEmpty()
        return AiProviderResult(
            providerId = provider.id,
            ok = false,
            latencyMs = dnsMs,
            coverage = covered,
            total = total,
            error = lastProbe.ifBlank { "HTTPS не отвечает" },
        )
    }

    private suspend fun probePairSafe(service: AiService, provider: AiProvider, cache: ConcurrentHashMap<String, List<String>>): AiProviderResult =
        runCatching { probePair(service, provider, cache) }.getOrElse { e ->
            AiProviderResult(
                providerId = provider.id,
                ok = false,
                total = AiLogic.probeDomains(service).size,
                error = e.message ?: e.javaClass.simpleName,
            )
        }

    /** Outcome of a lightweight active-provider liveness check + immediate failover. */
    data class HealthResult(
        val checked: Boolean = false,
        val changed: Boolean = false,
        val baselineDown: Boolean = false,
        val needsFullCheck: Boolean = false,
        val working: Int = 0,
        val total: Int = 0,
    )

    /**
     * Lightweight liveness probe of only the currently active Smart DNS provider(s), matching PC
     * Manka's active health/failover loop:
     * - If the ordinary baseline resolver is unavailable, aborts without overwriting healthy state.
     * - If all active providers are still healthy, makes 0 rule changes and does not restart aidns.
     * - If any active provider failed (or a selected service has no chosen provider), tests cached
     *   backup providers sorted by latency first, then remaining catalog providers, and fails over
     *   immediately.
     */
    suspend fun healthCheckAndFailover(): HealthResult {
        if (!mutex.tryLock()) return HealthResult(checked = false)
        try {
            val profile = prefs.aiProfileKey
            val cat = _catalog.value
            val selectedIds = selectedAt(profile, cat)
            val services = cat.services.filter { it.id in selectedIds }
            if (services.isEmpty()) return HealthResult(checked = true, total = 0)

            val prev = readStateAt(profile)
            if (!prev.isCurrent() || prev.services.isEmpty()) {
                return HealthResult(checked = false, needsFullCheck = true, total = services.size)
            }
            val baselineOk = withContext(Dispatchers.IO) { AiProbe.localBaseline("example.com", 4500) }
                .let { it != null && it.rcode == 0 && it.addresses.isNotEmpty() }
            if (!baselineOk) {
                return HealthResult(checked = false, baselineDown = true, total = services.size)
            }

            val allProviders = providersAt(profile, cat)
            val byProviderId = allProviders.associateBy { it.id }
            val overrides = overridesAt(profile)
            val cache = ConcurrentHashMap<String, List<String>>()

            // Probe only currently active (service -> chosen provider) pairs in parallel.
            val activeChecks = coroutineScope {
                services.map { s ->
                    val activeId = chosenForProfile(profile, s.id, prev, cat)
                    val provider = activeId?.let { byProviderId[it] }
                    async(Dispatchers.IO) {
                        val res = provider?.let { probePairSafe(s, it, cache) }
                        Triple(s, activeId, res)
                    }
                }.awaitAll()
            }

            val failed = activeChecks.filter { (_, activeId, res) -> activeId == null || res == null || !res.ok }
            if (failed.isEmpty()) {
                // Every active provider is still healthy: keep existing state and avoid aidns restart.
                return HealthResult(checked = true, changed = false, working = services.size, total = services.size)
            }

            val updatedByService = prev.services.associateBy { it.serviceId }.toMutableMap()
            var anyChanged = false

            for ((service, failedId, failedRes) in failed) {
                val oldSvc = updatedByService[service.id]
                val resultsByPid = (oldSvc?.results.orEmpty()).associateBy { it.providerId }.toMutableMap()
                if (failedId != null && failedRes != null) {
                    resultsByPid[failedId] = failedRes
                }

                val manualPin = overrides[service.id]
                var newChosen: String? = null
                if (manualPin == null) {
                    // Failover order: previously-working cached backups (fastest first), then remaining catalog providers.
                    val cachedBackups = oldSvc?.results.orEmpty()
                        .filter { it.ok && it.providerId != failedId }
                        .sortedBy { it.latencyMs }
                        .mapNotNull { byProviderId[it.providerId] }
                        .filter { AiLogic.supports(it, service.id) }
                    val triedIds = HashSet<String>().apply { if (failedId != null) add(failedId) }
                    val rest = allProviders.filter { it.id !in triedIds && cachedBackups.none { b -> b.id == it.id } && AiLogic.supports(it, service.id) }
                    for (candidate in cachedBackups + rest) {
                        val r = withContext(Dispatchers.IO) { probePairSafe(service, candidate, cache) }
                        resultsByPid[candidate.id] = r
                        if (r.ok) {
                            newChosen = candidate.id
                            break
                        }
                    }
                }

                val orderedResults = allProviders.map { p ->
                    resultsByPid[p.id]
                        ?: AiProviderResult(providerId = p.id, ok = false, total = AiLogic.probeDomains(service).size, error = "не проверялся")
                }
                val resolvedChosen = newChosen ?: AiLogic.chooseProviderSticky(service.id, orderedResults, null, oldSvc?.chosen)
                if (resolvedChosen != oldSvc?.chosen || failedRes != null) anyChanged = true
                updatedByService[service.id] = AiServiceResult(
                    serviceId = service.id,
                    results = orderedResults,
                    chosen = resolvedChosen,
                    manual = manualPin != null,
                )
            }

            val mergedServices = services.map { s ->
                updatedByService[s.id] ?: AiServiceResult(serviceId = s.id)
            } + prev.services.filter { ps -> services.none { it.id == ps.serviceId } }
            val nextState = prev.copy(
                checkVersion = AiLogic.AI_CHECK_VERSION,
                checkedAt = System.currentTimeMillis(),
                services = mergedServices,
            )
            saveState(nextState, profile)
            val working = services.count { chosenForProfile(profile, it.id, nextState, cat) != null }
            return HealthResult(
                checked = true,
                changed = anyChanged,
                working = working,
                total = services.size,
            )
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Probes every provider for every selected service, picks the best per service and stores the state.
     * A second call while a check is running returns the previous state instead of starting another run.
     */
    suspend fun check(): AiState {
        if (!mutex.tryLock()) return readState()
        _checking.value = true
        _progress.value = context.getString(R.string.ai_progress_start)
        try {
            // The comparison baseline is served by Manka's ordinary resolver. During a module restart,
            // manual stop or DNS outage it is absent; treating that as "every provider died" would
            // overwrite a healthy per-network snapshot and raise a false "no working DNS" alert.
            val baselineOk = withContext(Dispatchers.IO) { AiProbe.localBaseline("example.com", 4500) }
                .let { it != null && it.rcode == 0 && it.addresses.isNotEmpty() }
            if (!baselineOk) throw java.io.IOException("обычный DNS 10853 недоступен — проверьте, что обход и DNS запущены")
            val profile = prefs.aiProfileKey
            val prevState = readStateAt(profile)
            val cat = _catalog.value
            val allProviders = providersAt(profile, cat)
            val services = cat.services.filter { it.id in selectedAt(profile, cat) }
            if (services.isEmpty() || allProviders.isEmpty()) {
                val empty = AiState(checkVersion = AiLogic.AI_CHECK_VERSION, checkedAt = System.currentTimeMillis(), services = emptyList())
                saveState(empty, profile)
                return empty
            }
            val totalPairs = services.size * allProviders.size
            val done = AtomicInteger(0)
            val resultMap = ConcurrentHashMap<String, MutableList<AiProviderResult>>()
            val cache = ConcurrentHashMap<String, List<String>>()
            coroutineScope {
                // several provider probes run their own DNS/TLS fan-out; a small number of concurrent
                // checks keeps latency measurements representative instead of producing false timeouts
                val semaphore = Semaphore(PROBE_CONCURRENCY)
                services.flatMap { s ->
                    allProviders.map { p ->
                        async(Dispatchers.IO) {
                            val r = semaphore.withPermit { probePairSafe(s, p, cache) }
                            val list = resultMap.computeIfAbsent(s.id) { Collections.synchronizedList(ArrayList<AiProviderResult>()) }
                            synchronized(list) { list.add(r) }
                            val n = done.incrementAndGet()
                            _progress.value = context.getString(R.string.ai_progress, n, totalPairs)
                        }
                    }
                }.awaitAll()
            }
            val svcResults = services.map { s ->
                val list = allProviders.map { p ->
                    resultMap[s.id]?.firstOrNull { it.providerId == p.id }
                        ?: AiProviderResult(providerId = p.id, ok = false, total = AiLogic.probeDomains(s).size, error = "не проверялся")
                }
                val prevChosen = prevState.service(s.id)?.chosen
                AiServiceResult(
                    serviceId = s.id,
                    results = list,
                    // Sticky selection avoids 30-min churn on small latency jitter while failing over on outage.
                    chosen = AiLogic.chooseProviderSticky(s.id, list, null, prevChosen),
                    manual = overridesAt(profile).containsKey(s.id),
                )
            }
            val state = AiState(
                checkVersion = AiLogic.AI_CHECK_VERSION,
                checkedAt = System.currentTimeMillis(),
                services = svcResults,
            )
            saveState(state, profile)
            return state
        } finally {
            _checking.value = false
            _progress.value = ""
            mutex.unlock()
        }
    }

    companion object {
        const val DOH_TIMEOUT = 6000
        const val HTTPS_TIMEOUT = 10000
        /** Concurrent service/provider pairs; each pair fans out its own DNS and TLS probes. */
        const val PROBE_CONCURRENCY = 6
    }
}

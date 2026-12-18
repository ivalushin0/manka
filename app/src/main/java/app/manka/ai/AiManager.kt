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

    fun readState(): AiState =
        runCatching { json.decodeFromString(AiState.serializer(), prefs.aiState) }.getOrDefault(AiState())

    private fun saveState(state: AiState) {
        prefs.aiState = json.encodeToString(AiState.serializer(), state)
        _state.value = state
        touch()
    }

    /** Signals a change of AI preferences that lives outside [AiState] (enabled, selection, auto-check). */
    fun touch() {
        _revision.value = _revision.value + 1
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

    fun selected(cat: AiCatalog = _catalog.value): Set<String> {
        val known = cat.services.map { it.id }.toSet()
        return prefs.aiServices.filter { it in known }.toSet()
    }

    fun overrides(): Map<String, String> = AiLogic.parseOverrides(prefs.aiOverrides)

    fun customProvider(): AiProvider? {
        val doh = prefs.aiCustomDoh.trim()
        if (!AiLogic.validDoh(doh)) return null
        return AiProvider(
            id = AiLogic.CUSTOM_ID,
            name = prefs.aiCustomName.trim().ifEmpty { "Custom DoH" },
            doh = doh,
        )
    }

    fun providers(cat: AiCatalog = _catalog.value): List<AiProvider> =
        cat.providers + listOfNotNull(customProvider())

    /** Effective provider for a service: a manual pin only counts when its last result was successful. */
    fun chosenFor(serviceId: String, state: AiState = readState()): String? {
        val ov = overrides()[serviceId]
        return if (ov != null) state.result(serviceId, ov)?.takeIf { it.ok }?.providerId
        else state.service(serviceId)?.chosen
    }

    /** Rules for the module's AI dnsproxy: one line per provider covering its selected services. */
    fun rules(cat: AiCatalog = _catalog.value, state: AiState = readState()): String {
        if (!prefs.aiEnabled) return ""
        val selected = selected(cat)
        if (selected.isEmpty()) return ""
        val chosen = selected.mapNotNull { id -> chosenFor(id, state)?.let { id to it } }.toMap()
        return AiLogic.rules(cat.services, selected, chosen, providers(cat))
    }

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
        val r = AiProbe.localBaseline(domain, 2000) ?: return null
        if (r.rcode != 0 || r.addresses.isEmpty()) return null
        cache[domain] = r.addresses
        return r.addresses
    }

    private suspend fun queryProvider(provider: AiProvider, domain: String): DnsAnswer {
        val ep = AiLogic.endpoint(provider) ?: throw java.io.IOException("провайдер без адреса")
        return if (AiLogic.validDoh(provider.doh)) AiProbe.doh(provider.doh, domain, DOH_TIMEOUT)
        else AiProbe.udp(provider.udp, domain, DOH_TIMEOUT)
    }

    /** Resolver IPs of plain-UDP providers currently used by selected services (module exemptions). */
    fun plainUpstreams(cat: AiCatalog = _catalog.value, state: AiState = readState()): String {
        if (!prefs.aiEnabled) return ""
        val selected = selected(cat)
        val chosen = selected.mapNotNull { id -> chosenFor(id, state)?.let { id to it } }.toMap()
        val byId = providers(cat).associateBy { it.id }
        return chosen.values.mapNotNull { pid -> byId[pid]?.let { AiLogic.plainResolverIp(it) } }.distinct().joinToString(" ")
    }

    private suspend fun probePair(service: AiService, provider: AiProvider, cache: ConcurrentHashMap<String, List<String>>): AiProviderResult {
        val domains = (service.probeDomains + service.probeHost).distinct().filter { it.isNotBlank() }
        val total = domains.size
        if (total == 0) return AiProviderResult(providerId = provider.id, error = "нет доменов")
        // Not every resolver that opens the website runs the native app (country check, app APIs).
        // Known provider+service exclusions come from the refreshable catalog, so no latency score
        // can make Manka auto-pick a provider that fails the real app.
        if (!AiLogic.supports(provider, service.id)) {
            return AiProviderResult(providerId = provider.id, ok = false, total = total, error = "не подходит для приложения")
        }
        val replies = coroutineScope {
            domains.map { d ->
                async(Dispatchers.IO) { d to runCatching { queryProvider(provider, d) } }
            }.awaitAll()
        }
        var covered = 0
        var dnsMs = 0L
        var lastError = ""
        val answers = HashMap<String, List<String>>()
        val baselines = HashMap<String, List<String>>()
        for ((domain, result) in replies) {
            val reply = result.getOrNull()
            if (reply == null) {
                lastError = "DoH не ответил"
                continue
            }
            dnsMs = maxOf(dnsMs, reply.elapsedMs)
            if (reply.rcode != 0) {
                lastError = "rcode ${reply.rcode}"
                continue
            }
            val base = baseline(domain, cache)
            if (base == null) {
                lastError = "обычный DNS 10853 недоступен"
                continue
            }
            if (AiLogic.isProxyAnswer(reply.addresses, base)) {
                covered++
                answers[domain] = reply.addresses
                baselines[domain] = base
            } else {
                lastError = if (reply.addresses.isEmpty()) "нет A-записи" else "не подменяет"
            }
        }
        if (covered < total) {
            return AiProviderResult(
                providerId = provider.id,
                ok = false,
                coverage = covered,
                total = total,
                error = if (covered == 0) lastError.ifBlank { "не покрывает" } else "частично $covered/$total",
            )
        }
        val hostAnswers = answers[service.probeHost] ?: return AiProviderResult(
            providerId = provider.id, ok = false, coverage = covered, total = total, error = "нет ответа для ${service.probeHost}",
        )
        val base = baselines[service.probeHost].orEmpty().toSet()
        val ips = hostAnswers.filter { it != "0.0.0.0" && it !in base }.distinct().take(3)
        if (ips.isEmpty()) {
            return AiProviderResult(providerId = provider.id, ok = false, coverage = covered, total = total, error = "нет адреса прокси")
        }
        // try the returned proxy IPs concurrently: faster and one slow IP does not hide a live one
        val probes = coroutineScope {
            ips.map { ip ->
                async(Dispatchers.IO) { AiProbe.httpsProbe(service.probeHost, ip, service.probePath, service.probeMode, service.expect, HTTPS_TIMEOUT) }
            }.awaitAll()
        }
        val good = probes.filter { it.ok }.minByOrNull { it.ttfbMs }
        if (good != null) {
            return AiProviderResult(
                providerId = provider.id,
                ok = true,
                latencyMs = dnsMs + good.ttfbMs,
                coverage = covered,
                total = total,
                exitCountry = good.exitCountry,
            )
        }
        val lastProbe = probes.mapNotNull { it.error.takeIf { e -> e.isNotBlank() } }.firstOrNull().orEmpty()
        return AiProviderResult(
            providerId = provider.id,
            ok = false,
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
                total = (service.probeDomains + service.probeHost).distinct().size,
                error = e.message ?: e.javaClass.simpleName,
            )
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
            val cat = _catalog.value
            val allProviders = providers(cat)
            val services = cat.services.filter { it.id in selected(cat) }
            if (services.isEmpty() || allProviders.isEmpty()) {
                val empty = AiState(checkedAt = System.currentTimeMillis(), services = emptyList())
                saveState(empty)
                return empty
            }
            val totalPairs = services.size * allProviders.size
            val done = AtomicInteger(0)
            val resultMap = ConcurrentHashMap<String, MutableList<AiProviderResult>>()
            val cache = ConcurrentHashMap<String, List<String>>()
            coroutineScope {
                val semaphore = Semaphore(12)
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
                        ?: AiProviderResult(providerId = p.id, ok = false, error = "не проверялся")
                }
                AiServiceResult(
                    serviceId = s.id,
                    results = list,
                    // best automatic choice; manual pins are applied by chosenFor()
                    chosen = AiLogic.chooseProvider(s.id, list, null),
                    manual = overrides().containsKey(s.id),
                )
            }
            val state = AiState(checkedAt = System.currentTimeMillis(), services = svcResults)
            saveState(state)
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
    }
}

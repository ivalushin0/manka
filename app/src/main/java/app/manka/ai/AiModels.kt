package app.manka.ai

import kotlinx.serialization.Serializable

@Serializable
data class AiService(
    val id: String = "",
    val name: String = "",
    val vendor: String = "",
    val default: Boolean = false,
    val domains: List<String> = emptyList(),
    val probeDomains: List<String> = emptyList(),
    val probeHost: String = "",
    val probePath: String = "/",
    val probeMode: String = "status",
    val expect: String = "",
)

@Serializable
data class AiServicesFile(
    val version: Int = 0,
    val services: List<AiService> = emptyList(),
)

@Serializable
data class AiProvider(
    val id: String = "",
    val name: String = "",
    val doh: String = "",
    val note: String = "",
    /** Plain UDP resolver (host or host:port), used only when [doh] is empty (e.g. Zombiez). */
    val udp: String = "",
    /**
     * Service ids this provider must not be offered for. A provider can resolve a domain and even
     * serve the website while the native app still rejects the user's country (Zombiez + Gemini
     * Android), so "web opens" is not enough for these services.
     */
    val skipServices: List<String> = emptyList(),
)

@Serializable
data class AiProvidersFile(
    val version: Int = 0,
    val providers: List<AiProvider> = emptyList(),
)

/** Result of DNS + one HTTPS probe for a provider on one service. */
@Serializable
data class AiProviderResult(
    val providerId: String = "",
    val ok: Boolean = false,
    val latencyMs: Long = 0,
    val coverage: Int = 0,
    val total: Int = 0,
    val exitCountry: String = "",
    val error: String = "",
)

@Serializable
data class AiServiceResult(
    val serviceId: String = "",
    val results: List<AiProviderResult> = emptyList(),
    /** Provider selected for this service by the last check (manual override is applied on top). */
    val chosen: String? = null,
    val manual: Boolean = false,
)

@Serializable
data class AiState(
    /**
     * Version of the verification algorithm that produced this snapshot; zero/missing means a legacy
     * snapshot that must never build rules or be shown as a current result (see [AiLogic.AI_CHECK_VERSION]).
     */
    val checkVersion: Int = 0,
    val checkedAt: Long = 0,
    val services: List<AiServiceResult> = emptyList(),
) {
    /** A snapshot is usable only when it was produced by the current verification algorithm. */
    fun isCurrent(): Boolean = AiLogic.stateIsCurrent(this)

    fun service(id: String): AiServiceResult? = services.firstOrNull { it.serviceId == id }
    fun result(serviceId: String, providerId: String): AiProviderResult? =
        service(serviceId)?.results?.firstOrNull { it.providerId == providerId }
}

/** Pure DNS answer returned by DoH or by the module's ordinary resolver. */
data class DnsAnswer(val rcode: Int, val addresses: List<String>, val elapsedMs: Long = 0)

data class ProbeReply(val ok: Boolean, val ttfbMs: Long, val exitCountry: String = "", val error: String = "")

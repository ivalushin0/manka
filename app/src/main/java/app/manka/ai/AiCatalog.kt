package app.manka.ai

import android.content.Context
import app.manka.R
import app.manka.core.Prefs
import app.manka.store.Http
import kotlinx.serialization.json.Json

data class AiCatalog(
    val services: List<AiService> = emptyList(),
    val providers: List<AiProvider> = emptyList(),
) {
    val defaultSelected: Set<String>
        get() = services.filter { it.default }.map { it.id }.toSet().ifEmpty { services.take(3).map { it.id }.toSet() }
}

/** Built-in catalogs (res/raw) plus the remote copies in net/ of the repository, cached in prefs. */
object AiCatalogRepo {
    private const val URL_SERVICES = "https://raw.githubusercontent.com/ivalushin0/manka/main/net/ai-services.json"
    private const val URL_SERVICES2 = "https://github.com/ivalushin0/manka/raw/main/net/ai-services.json"
    private const val URL_PROVIDERS = "https://raw.githubusercontent.com/ivalushin0/manka/main/net/ai-providers.json"
    private const val URL_PROVIDERS2 = "https://github.com/ivalushin0/manka/raw/main/net/ai-providers.json"
    private const val DAY = 24 * 60 * 60 * 1000L
    private val json = Json { ignoreUnknownKeys = true }

    fun parseServices(text: String): List<AiService>? =
        runCatching { json.decodeFromString(AiServicesFile.serializer(), text) }.getOrNull()
            ?.let { AiLogic.sanitizeServices(it) }?.takeIf { it.isNotEmpty() }

    fun parseProviders(text: String): List<AiProvider>? =
        runCatching { json.decodeFromString(AiProvidersFile.serializer(), text) }.getOrNull()
            ?.let { AiLogic.sanitizeProviders(it) }?.takeIf { it.isNotEmpty() }

    fun raw(context: Context, res: Int): String =
        context.resources.openRawResource(res).bufferedReader().use { it.readText() }

    fun load(context: Context, prefs: Prefs): AiCatalog {
        val rawServices = raw(context, R.raw.ai_services)
        val rawProviders = raw(context, R.raw.ai_providers)
        val services = parseServices(prefs.aiCatalogServices) ?: parseServices(rawServices).orEmpty()
        val providers = parseProviders(prefs.aiCatalogProviders) ?: parseProviders(rawProviders).orEmpty()
        return AiCatalog(services, providers)
    }

    /** Fetches the remote catalogs at most once a day (or immediately with [force]). true: something changed. */
    suspend fun refresh(context: Context, prefs: Prefs, force: Boolean = false): Boolean {
        if (!force && System.currentTimeMillis() - prefs.aiCatalogTime < DAY) return false
        val oldServices = parseServices(prefs.aiCatalogServices) ?: parseServices(raw(context, R.raw.ai_services)).orEmpty()
        val oldProviders = parseProviders(prefs.aiCatalogProviders) ?: parseProviders(raw(context, R.raw.ai_providers)).orEmpty()
        var got = false
        var changed = false
        val textServices = runCatching { Http.text(URL_SERVICES) }.recoverCatching { Http.text(URL_SERVICES2) }.getOrNull()
        val newServices = textServices?.let { parseServices(it) }
        if (newServices != null) {
            got = true
            if (newServices != oldServices) {
                prefs.aiCatalogServices = textServices!!
                changed = true
            }
        }
        val textProviders = runCatching { Http.text(URL_PROVIDERS) }.recoverCatching { Http.text(URL_PROVIDERS2) }.getOrNull()
        val newProviders = textProviders?.let { parseProviders(it) }
        if (newProviders != null) {
            got = true
            if (newProviders != oldProviders) {
                prefs.aiCatalogProviders = textProviders!!
                changed = true
            }
        }
        if (got) prefs.aiCatalogTime = System.currentTimeMillis()
        return changed
    }
}

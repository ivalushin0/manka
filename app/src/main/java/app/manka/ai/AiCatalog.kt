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

    /** A parsed catalog file: its schema version and the sanitized entries. */
    data class CatalogFile<T>(val version: Int, val items: List<T>)

    fun parseServicesFile(text: String?): CatalogFile<AiService>? {
        if (text.isNullOrBlank()) return null
        val file = runCatching { json.decodeFromString(AiServicesFile.serializer(), text) }.getOrNull() ?: return null
        val items = AiLogic.sanitizeServices(file)
        return if (items.isEmpty()) null else CatalogFile(file.version, items)
    }

    fun parseProvidersFile(text: String?): CatalogFile<AiProvider>? {
        if (text.isNullOrBlank()) return null
        val file = runCatching { json.decodeFromString(AiProvidersFile.serializer(), text) }.getOrNull() ?: return null
        val items = AiLogic.sanitizeProviders(file)
        return if (items.isEmpty()) null else CatalogFile(file.version, items)
    }

    fun parseServices(text: String): List<AiService>? = parseServicesFile(text)?.items

    fun parseProviders(text: String): List<AiProvider>? = parseProvidersFile(text)?.items

    /**
     * A cached remote copy wins only when its schema version is at least the bundled one: otherwise new
     * built-in providers/services shipped by an app update would stay invisible for up to a day (or
     * forever when the remote repository still serves an older version).
     */
    fun <T> pick(cached: CatalogFile<T>?, bundled: CatalogFile<T>?): List<T> {
        val builtin = bundled?.items.orEmpty()
        val cache = cached ?: return builtin
        return if (cache.version >= (bundled?.version ?: 0)) cache.items else builtin
    }

    /**
     * Whether an incoming catalog may replace the effective one. Never downgrade the schema version;
     * the same version is accepted when the sanitized content differs, so upstream typo fixes apply.
     */
    fun <T> shouldReplace(existing: CatalogFile<T>, incoming: CatalogFile<T>): Boolean =
        incoming.version > existing.version ||
            (incoming.version == existing.version && incoming.items != existing.items)

    /** Effective catalog of one kind: cached copy when it is at least as new as the bundled one. */
    fun selectServices(cachedText: String?, bundledText: String?): List<AiService> =
        pick(parseServicesFile(cachedText), parseServicesFile(bundledText))

    fun selectProviders(cachedText: String?, bundledText: String?): List<AiProvider> =
        pick(parseProvidersFile(cachedText), parseProvidersFile(bundledText))

    fun raw(context: Context, res: Int): String =
        context.resources.openRawResource(res).bufferedReader().use { it.readText() }

    fun load(context: Context, prefs: Prefs): AiCatalog {
        val services = selectServices(prefs.aiCatalogServices, raw(context, R.raw.ai_services))
        val providers = selectProviders(prefs.aiCatalogProviders, raw(context, R.raw.ai_providers))
        return AiCatalog(services, providers)
    }

    /** Fetches the remote catalogs at most once a day (or immediately with [force]). true: something changed. */
    suspend fun refresh(context: Context, prefs: Prefs, force: Boolean = false): Boolean {
        if (!force && System.currentTimeMillis() - prefs.aiCatalogTime < DAY) return false
        var got = false
        var changed = false
        val bundledServices = parseServicesFile(raw(context, R.raw.ai_services))
        val bundledProviders = parseProvidersFile(raw(context, R.raw.ai_providers))

        val textServices = runCatching { Http.text(URL_SERVICES) }.recoverCatching { Http.text(URL_SERVICES2) }.getOrNull()
        val newServices = parseServicesFile(textServices)
        if (newServices != null) {
            got = true
            val cached = parseServicesFile(prefs.aiCatalogServices)
            val current = if (cached != null && cached.version >= (bundledServices?.version ?: 0)) cached else bundledServices
            if (current != null && shouldReplace(current, newServices)) {
                prefs.aiCatalogServices = textServices!!
                changed = true
            }
        }
        val textProviders = runCatching { Http.text(URL_PROVIDERS) }.recoverCatching { Http.text(URL_PROVIDERS2) }.getOrNull()
        val newProviders = parseProvidersFile(textProviders)
        if (newProviders != null) {
            got = true
            val cached = parseProvidersFile(prefs.aiCatalogProviders)
            val current = if (cached != null && cached.version >= (bundledProviders?.version ?: 0)) cached else bundledProviders
            if (current != null && shouldReplace(current, newProviders)) {
                prefs.aiCatalogProviders = textProviders!!
                changed = true
            }
        }
        if (got) prefs.aiCatalogTime = System.currentTimeMillis()
        return changed
    }
}

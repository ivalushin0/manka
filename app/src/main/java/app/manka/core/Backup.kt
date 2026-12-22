package app.manka.core

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException

/** Settings + own strategies in one JSON file, to move them to another phone or keep them safe. */
object Backup {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    data class Payload(val prefs: Map<String, Any?>, val presets: JsonElement?)

    fun export(context: Context, prefs: Prefs): String {
        val values = prefs.exportAll().mapNotNull { (k, v) ->
            val typed: Pair<String, JsonElement> = when (v) {
                is Boolean -> "b" to JsonPrimitive(v)
                is Int -> "i" to JsonPrimitive(v)
                is Long -> "l" to JsonPrimitive(v)
                is Float -> "f" to JsonPrimitive(v)
                is String -> "s" to JsonPrimitive(v)
                is Set<*> -> "set" to JsonArray(v.map { JsonPrimitive(it.toString()) })
                else -> return@mapNotNull null
            }
            k to JsonObject(mapOf("t" to JsonPrimitive(typed.first), "v" to typed.second))
        }.toMap()
        val presets = File(context.filesDir, PRESETS).takeIf { it.exists() }
            ?.let { runCatching { json.parseToJsonElement(it.readText()) }.getOrNull() }
            ?: JsonArray(emptyList())
        val root = JsonObject(
            mapOf(
                "app" to JsonPrimitive("manka"),
                "format" to JsonPrimitive(1),
                "prefs" to JsonObject(values),
                "presets" to presets,
            ),
        )
        return json.encodeToString(JsonElement.serializer(), root)
    }

    /**
     * Strict reader shared by manual import and automatic recovery. It never writes anything, so
     * a malformed file cannot modify live settings. Only format 1 of Manka backups is accepted.
     */
    fun parse(text: String): Payload {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw IOException("not a JSON file")
        if (root["app"]?.jsonPrimitive?.contentOrNull != "manka") throw IOException("not a Manka backup")
        val format = root["format"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (format != 1) throw IOException("unsupported backup format")
        val prefsObject = root["prefs"] as? JsonObject ?: throw IOException("no settings in the file")
        val values = LinkedHashMap<String, Any?>()
        for ((k, e) in prefsObject) {
            val o = e as? JsonObject ?: throw IOException("invalid setting $k")
            val v = o["v"] ?: throw IOException("invalid setting $k")
            val value: Any? = when (o["t"]?.jsonPrimitive?.contentOrNull) {
                "b" -> (v as? JsonPrimitive)?.booleanOrNull
                "i" -> (v as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                "l" -> (v as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                "f" -> (v as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
                "s" -> (v as? JsonPrimitive)?.contentOrNull
                "set" -> (v as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
                else -> null
            }
            if (value == null) throw IOException("invalid setting $k")
            values[k] = value
        }
        if (values.isEmpty()) throw IOException("no settings in the file")
        val presets = root["presets"]?.takeIf { p ->
            runCatching { json.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(Preset.serializer()), p) }.isSuccess
        }
        return Payload(values, presets)
    }

    fun import(context: Context, prefs: Prefs, presets: PresetRepository, text: String) {
        val payload = parse(text)
        prefs.importAll(payload.prefs)
        payload.presets?.let { p ->
            File(context.filesDir, PRESETS).writeText(json.encodeToString(JsonElement.serializer(), p))
            presets.reloadUser()
        }
        // The import was explicit and validated: it is now the newest healthy settings copy.
        saveLastGood(context, prefs, force = true)
    }

    /** Atomically keeps the last known-good copy in files/backup/settings.last-good.json. */
    fun saveLastGood(context: Context, prefs: Prefs, force: Boolean = false) {
        if (prefs.recoveryPending && !force) return
        val dir = SettingsRecovery.backupDir(context)
        val target = SettingsRecovery.lastGoodFile(context)
        val tmp = File(dir, "settings.last-good.json.tmp")
        val text = export(context, prefs)
        // Validate before replacing a known-good copy: never promote malformed data.
        parse(text)
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private const val PRESETS = "presets.json"
}

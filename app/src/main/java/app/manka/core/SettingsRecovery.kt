package app.manka.core

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Reads the raw SharedPreferences XML before Android can silently replace it with defaults. */
object SettingsRecovery {
    private const val NAME = "manka"

    data class Inspection(val corrupt: Boolean, val reason: String = "", val snapshot: File? = null)

    fun prefsFile(context: Context): File =
        File(File(context.applicationInfo.dataDir, "shared_prefs"), "$NAME.xml")

    fun backupDir(context: Context): File = File(context.filesDir, "backup").apply { mkdirs() }

    /**
     * Called before the first getSharedPreferences("manka"). If the XML cannot be parsed or a known
     * key has the wrong stored type, the original file is moved (not overwritten) to
     * files/backup/settings.corrupt-<timestamp>.xml. A fresh framework prefs is then opened with
     * writes blocked until the user chooses Restore or Reset.
     */
    fun inspectAndQuarantine(context: Context, now: Long = System.currentTimeMillis()): Inspection {
        val file = prefsFile(context)
        if (!file.isFile) return Inspection(false)
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrElse { e ->
            return quarantine(context, file, "cannot read settings: ${e.message}", now)
        }
        val reason = when (val parsed = SettingsXml.parse(text)) {
            is SettingsXml.Result.Broken -> parsed.error
            is SettingsXml.Result.Ok -> SettingsSchema.problems(parsed.entries).firstOrNull().orEmpty()
        }
        if (reason.isBlank()) return Inspection(false)
        return quarantine(context, file, reason, now)
    }

    private fun quarantine(context: Context, file: File, reason: String, now: Long): Inspection {
        val dir = backupDir(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        var dest = File(dir, "settings.corrupt-$stamp.xml")
        var n = 1
        while (dest.exists()) dest = File(dir, "settings.corrupt-$stamp-${n++}.xml")
        val moved = runCatching { file.renameTo(dest) }.getOrDefault(false)
        if (!moved) runCatching { file.copyTo(dest, overwrite = false) }
        runCatching {
            File(dir, "settings.recovery.log").appendText("${Date(now)} corrupt: $reason; snapshot=${dest.name}; moved=$moved\n")
        }
        return Inspection(true, reason, dest.takeIf { it.isFile })
    }

    fun lastGoodFile(context: Context): File = File(backupDir(context), "settings.last-good.json")

    /** Explicit restore only. Returns null on success or a human-readable error; last-good is validated before import. */
    fun restoreLastGood(context: Context, prefs: Prefs, presets: PresetRepository): String? {
        val file = lastGoodFile(context)
        if (!file.isFile) return "Последняя рабочая копия не найдена"
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return "Не удалось прочитать последнюю копию"
        val err = runCatching { Backup.import(context, prefs, presets, text) }.exceptionOrNull()
        return err?.message ?: "Не удалось восстановить: ${err?.message}".takeIf { err != null }
    }
}

/**
 * SharedPreferences decorator. While [blocked] is true every normal edit is a no-op, so migrations,
 * background apply and UI cannot overwrite the state before an explicit recovery decision. Reads
 * still fall back safely on a wrong type (the API contract of typed getters throws otherwise).
 */
class GuardedSharedPreferences(
    private val delegate: SharedPreferences,
    private val blocked: AtomicBoolean,
) : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = delegate.all
    override fun getString(key: String?, defValue: String?): String? = try { delegate.getString(key, defValue) } catch (_: ClassCastException) { defValue }
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = try { delegate.getStringSet(key, defValues) } catch (_: ClassCastException) { defValues }
    override fun getInt(key: String?, defValue: Int): Int = try { delegate.getInt(key, defValue) } catch (_: ClassCastException) { defValue }
    override fun getLong(key: String?, defValue: Long): Long = try { delegate.getLong(key, defValue) } catch (_: ClassCastException) { defValue }
    override fun getFloat(key: String?, defValue: Float): Float = try { delegate.getFloat(key, defValue) } catch (_: ClassCastException) { defValue }
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = try { delegate.getBoolean(key, defValue) } catch (_: ClassCastException) { defValue }
    override fun contains(key: String?): Boolean = delegate.contains(key)
    override fun edit(): SharedPreferences.Editor = if (blocked.get()) NoOpEditor() else delegate.edit()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        delegate.registerOnSharedPreferenceChangeListener(listener)
    }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        delegate.unregisterOnSharedPreferenceChangeListener(listener)
    }

    /** Writes allowed only from explicit import/restore/reset or initial healthy migration. */
    fun privileged(block: SharedPreferences.Editor.() -> Unit): Boolean {
        val e = delegate.edit()
        e.block()
        return e.commit()
    }

    private class NoOpEditor : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?) = this
        override fun putStringSet(key: String?, values: MutableSet<String>?) = this
        override fun putInt(key: String?, value: Int) = this
        override fun putLong(key: String?, value: Long) = this
        override fun putFloat(key: String?, value: Float) = this
        override fun putBoolean(key: String?, value: Boolean) = this
        override fun remove(key: String?) = this
        override fun clear() = this
        override fun commit(): Boolean = false
        override fun apply() = Unit
    }
}

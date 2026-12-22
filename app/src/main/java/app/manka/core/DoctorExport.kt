package app.manka.core

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import app.manka.BuildConfig
import app.manka.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Builds a shareable, redacted diagnostics bundle: status, probes, settings without secrets and log tails. */
object DoctorExport {
    fun text(status: ModuleStatus, probe: String?, settingsJson: String, logs: String): String = buildString {
        appendLine("Manka ${BuildConfig.VERSION_NAME} · module ${status.version}")
        appendLine("--- status")
        status.values.toSortedMap().forEach { (k, v) -> appendLine("$k=$v") }
        if (!probe.isNullOrBlank()) {
            appendLine("--- tgws-probe")
            appendLine(LogSanitizer.redact(probe))
        }
        appendLine("--- settings (redacted; proxy key and Telegram secret are never exported)")
        appendLine(LogSanitizer.redact(settingsJson))
        appendLine("--- log tails (redacted)")
        appendLine(LogSanitizer.redact(logs.take(240_000)))
    }

    suspend fun share(context: Context, prefs: Prefs, status: ModuleStatus, probe: String?): Intent {
        val logs = runCatching { Module.logs() }.getOrDefault("logs unavailable")
        // Backup.export uses Prefs.backedUp, which excludes proxy_key, tgws_secret and AI secrets.
        val settings = Backup.export(context, prefs)
        val file = File(context.cacheDir, "exports/manka-diagnostics.txt")
        file.parentFile?.mkdirs()
        file.writeText(LogSanitizer.redact(text(status, probe, settings, logs)), Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.doctor_share_subject))
            clipData = ClipData.newRawUri("Manka diagnostics", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, context.getString(R.string.doctor_share))
    }
}

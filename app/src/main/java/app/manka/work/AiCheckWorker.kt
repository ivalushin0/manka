package app.manka.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.core.app.NotificationManagerCompat
import app.manka.MankaApp
import app.manka.R
import app.manka.core.Module
import java.util.concurrent.TimeUnit

/**
 * Background self-healing of AI Smart DNS matching PC Manka:
 * - Every 15 minutes checks whether the active provider(s) are still healthy and immediately fails
 *   over to a working backup if any dropped (without churning healthy providers).
 * - Every 30 minutes (or when no current snapshot exists) runs a full sticky refresh across the
 *   catalog so faster/recovered providers are discovered without 30-min dnsproxy restart churn.
 */
class AiCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = MankaApp.of(applicationContext)
        val prefs = app.prefs
        if (prefs.recoveryPending) return Result.success()
        if (!prefs.enabled) return Result.success()
        // A manual/UI check owns the single probe lock: do not return its partial/old state as our result.
        if (app.ai.checking.value) return Result.success()
        val status = Module.status()
        if (!status.usable || status.values["testing"] == "1") return Result.success()
        // Without the ordinary resolver during a restart/manual stop there is no trustworthy baseline.
        if (status.values["dns_running"] != "1") return Result.success()
        // The worker may wake after Wi-Fi/mobile changed while the GUI was closed: select that profile first.
        if (prefs.setAiProfile(status.ownProfile)) app.ai.profileChanged()
        if (!prefs.aiEnabled || !prefs.aiAutoCheck) return Result.success()
        // pick up a fresh provider/service catalog (at most once a day)
        runCatching { app.ai.refreshCatalog(false) }

        val prev = app.ai.readState()
        val ageMs = System.currentTimeMillis() - prev.checkedAt
        val stale = !prev.isCurrent() || prev.checkedAt <= 0L || ageMs >= FULL_REFRESH_MS
        var shouldApply = false
        if (!stale) {
            val health = runCatching { app.ai.healthCheckAndFailover() }.getOrNull()
            if (health != null) {
                if (health.baselineDown) return Result.success()
                if (health.changed) shouldApply = true
                if (health.needsFullCheck) {
                    val state = runCatching { app.ai.check() }.getOrElse { return Result.success() }
                    if (state.isCurrent()) shouldApply = true
                }
            }
        } else {
            val state = runCatching { app.ai.check() }.getOrElse { return Result.success() }
            if (!state.isCurrent()) return Result.success()
            shouldApply = true
        }
        // rewrite config + module start only when rules/state changed or on full refresh
        if (shouldApply) runCatching { app.applier.apply() }

        val current = app.ai.readState()
        if (!current.isCurrent()) return Result.success()
        val selected = app.ai.selected(app.ai.catalog.value)
        val working = current.services.filter { it.serviceId in selected }.count { app.ai.chosenFor(it.serviceId, current) != null }
        if (prefs.aiEnabled && prefs.aiEnabledAt(prefs.aiProfileKey) && working == 0) {
            HealthWorker.notify(applicationContext, applicationContext.getString(R.string.ai_notify_no_dns), NOTIFICATION_ID)
        } else if (working > 0) {
            // A recovered network/provider must clear an older "no working DNS" notification.
            runCatching { NotificationManagerCompat.from(applicationContext).cancel(NOTIFICATION_ID) }
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "ai_check"
        private const val NOTIFICATION_ID = 60
        private const val MINUTES = 15L
        private const val FULL_REFRESH_MS = 30L * 60L * 1000L

        fun schedule(context: Context, prefs: app.manka.core.Prefs) {
            val wm = WorkManager.getInstance(context)
            // Keep the periodic worker registered while bypass is possible: AI may be enabled only
            // on mobile or on one particular Wi-Fi, and that network can appear while GUI is closed.
            // doWork() cheaply exits when Smart DNS is off for the current network.
            if (!prefs.enabled) {
                wm.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<AiCheckWorker>(MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(15, TimeUnit.MINUTES)
                .build()
            // KEEP avoids resetting the 15-minute schedule every time the user opens the app or toggles a setting.
            wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

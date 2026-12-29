package app.manka.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.manka.core.NetLists
import app.manka.MankaApp
import app.manka.R
import android.net.Uri
import app.manka.autoselect.ServiceCheck
import app.manka.core.Backup
import app.manka.core.Engine
import app.manka.core.Module
import app.manka.core.ModuleStatus
import app.manka.core.Profiles
import app.manka.core.Service
import app.manka.core.Services
import app.manka.core.SettingsRecovery
import app.manka.core.StatusNotifier
import app.manka.core.Updater
import app.manka.work.AiCheckWorker
import app.manka.work.HealthWorker
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    val app = application as MankaApp
    val prefs get() = app.prefs
    val presets get() = app.presets
    val store get() = app.store
    val autoSelector get() = app.autoSelector
    val ai get() = app.ai

    private val _status = MutableStateFlow(ModuleStatus())
    val status: StateFlow<ModuleStatus> = _status
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    private var kitsImported = false

    /** Self-update state for the settings screen and the home banner. */
    data class UpdateUi(
        val checking: Boolean = false,
        val checked: Boolean = false,
        val info: Updater.Info? = null,
        /** Download progress 0..1, -1 = unknown size, null = not downloading. */
        val progress: Float? = null,
        val installing: Boolean = false,
        val error: String? = null,
    ) {
        val available get() = info?.newer == true
    }

    private val _update = MutableStateFlow(UpdateUi())
    val update: StateFlow<UpdateUi> = _update

    init {
        refresh()
        if (System.currentTimeMillis() - prefs.lastUpdateCheck > UPDATE_CHECK_INTERVAL) checkUpdate()
    }

    fun checkUpdate() {
        if (_update.value.checking || _update.value.progress != null || _update.value.installing) return
        _update.value = _update.value.copy(checking = true, error = null)
        viewModelScope.launch {
            _update.value = try {
                val info = Updater.check()
                prefs.lastUpdateCheck = System.currentTimeMillis()
                UpdateUi(checked = true, info = info)
            } catch (e: Exception) {
                UpdateUi(checked = true, error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun installUpdate() {
        val info = _update.value.info ?: return
        if (_update.value.progress != null || _update.value.installing) return
        _update.value = _update.value.copy(progress = 0f, error = null)
        app.appScope.launch {
            try {
                val apk = Updater.download(app, info) { p -> _update.value = _update.value.copy(progress = p) }
                _update.value = _update.value.copy(progress = null, installing = true)
                prefs.moduleUpdatePending = true
                val error = Updater.install(app, apk)
                prefs.moduleUpdatePending = false
                _update.value = _update.value.copy(installing = false, error = error)
                if (error == null) say(R.string.update_no_restart)
            } catch (e: Exception) {
                prefs.moduleUpdatePending = false
                _update.value = _update.value.copy(progress = null, installing = false, error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun say(@StringRes res: Int, vararg args: Any) {
        _messages.tryEmit(app.getString(res, *args))
    }

    fun say(text: String) {
        _messages.tryEmit(text)
    }

    fun refresh() {
        viewModelScope.launch {
            _status.value = Module.status()
            _loaded.value = true
            // AI Smart DNS is scoped by network profile (wifi base → mobile / each Wi-Fi SSID).
            val aiProfileChanged = prefs.setAiProfile(_status.value.ownProfile)
            if (aiProfileChanged) app.ai.profileChanged()
            StatusNotifier.update(app, _status.value)
            val s = _status.value
            // First visit to mobile / a particular SSID inherits the wifi configuration. Its provider
            // results cannot be inherited, so when auto-check is on, measure this network right away.
            // If this profile already has a current snapshot, run a fast liveness check + failover on
            // network change so a dead provider switches over without waiting for the 15-min worker.
            if (aiProfileChanged && s.usable && prefs.enabled) {
                if (prefs.aiEnabled && prefs.aiAutoCheck && !app.ai.readState().isCurrent()) aiCheck()
                else {
                    apply()
                    if (prefs.aiEnabled && prefs.aiAutoCheck) aiHealthFailover()
                }
            }
            if (s.values["testing"] == "1" && !autoSelector.busy) {
                // a killed app leaves the module in test mode: the main engine stays stopped, so every
                // other app loses the bypass until someone opens Manka again
                Module.testStop()
                _status.value = Module.status()
            }
            if (prefs.enabled && _status.value.engineRunning && !autoSelector.busy &&
                System.currentTimeMillis() - prefs.serviceStatusTime > SERVICE_CHECK_INTERVAL
            ) {
                checkServices()
            }
            if (prefs.moduleUpdatePending && s.rootOk) {
                // first start after a self-update: bring the module up to the bundled version
                prefs.moduleUpdatePending = false
                if (s.installed && Module.bundledVersionCode(app) > s.versionCode) {
                    kitsImported = true
                    installModule()
                    return@launch
                }
            }
            if (_status.value.usable && !kitsImported) {
                kitsImported = true
                runCatching { store.compactKits() }
                runCatching { store.importBundledKits() }
                // addresses that change with the blocks, once a day (the worker does it too)
                if (runCatching { NetLists.refresh(prefs) }.getOrDefault(false)) apply()
            }
        }
    }

    /** Runs [block] in the application scope (survives leaving the screen), then refreshes the status. */
    fun op(@StringRes error: Int = R.string.error_generic, block: suspend () -> Unit) {
        if (_busy.value) return
        _busy.value = true
        app.appScope.launch {
            try {
                block()
            } catch (e: Exception) {
                say(error, e.message ?: e.javaClass.simpleName)
            } finally {
                _status.value = Module.status()
                _busy.value = false
                StatusNotifier.update(app, _status.value)
                if (applyPending) {
                    applyPending = false
                    applyNow()
                }
            }
        }
    }

    /** Set when a setting changed while another operation was running: applied right after it. */
    @Volatile private var applyPending = false

    fun apply() {
        if (_busy.value) {
            applyPending = true
            return
        }
        applyNow()
    }

    private fun applyNow() = op {
        val s = app.applier.apply()
        if (prefs.enabled && s.usable && !s.engineRunning) {
            // give the supervisor a moment, crashes show up in "failed"
            delay(1500)
            val again = Module.status()
            if (!again.engineRunning) say(R.string.engine_failed, prefs.engine(again.ownProfile).title)
        }
    }

    fun setEnabled(on: Boolean) {
        prefs.enabled = on
        AiCheckWorker.schedule(app, prefs)
        apply()
    }

    /** Profile picked on the home screen; null = the profile of the current network. */
    val pickedProfile = MutableStateFlow<String?>(null)

    /** A Wi-Fi network gets its own profile the first time it is configured. */
    private fun remember(key: String) {
        val s = _status.value
        if (Profiles.isSsid(key) && key == s.ownProfile && s.ssid != null) prefs.rememberWifi(s.ssid!!)
    }

    fun setEngine(key: String, engine: Engine) {
        if (prefs.hasOwnEngine(key) && prefs.engine(key) == engine) return
        remember(key)
        prefs.setEngine(key, engine)
        if (prefs.enabled) apply()
    }

    fun forgetWifi(key: String) {
        prefs.forgetWifi(key)
        pickedProfile.value = null
        if (prefs.enabled) apply()
    }

    fun setTgws(on: Boolean) {
        prefs.tgws = on
        apply()
    }

    fun selectPreset(engine: Engine, key: String, id: String) {
        remember(key)
        if (!prefs.hasOwnEngine(key)) prefs.setEngine(key, engine)
        prefs.setActivePreset(engine, key, id)
        if (prefs.enabled && prefs.engine(key) == engine) apply()
    }

    // ---- service status on the home screen
    private val _checkingServices = MutableStateFlow(false)
    val checkingServices: StateFlow<Boolean> = _checkingServices

    fun checkServices() {
        if (_checkingServices.value) return
        _checkingServices.value = true
        app.appScope.launch {
            try {
                ServiceCheck.run(app, prefs.autoTimeoutSec)
            } finally {
                _checkingServices.value = false
            }
        }
    }

    // ---- backup
    /** Explicit recovery action after the corruption banner: restore a validated last-good backup. */
    fun recoverSettingsFromBackup() {
        if (!prefs.recoveryPending) return
        app.appScope.launch {
            val error = runCatching { SettingsRecovery.restoreLastGood(app, prefs, presets) }.getOrElse { it.message ?: it.javaClass.simpleName }
            if (error != null) {
                say(error)
                return@launch
            }
            prefs.completeRecovery()
            app.ai.reloadCatalog()
            HealthWorker.schedule(app, prefs)
            AiCheckWorker.schedule(app, prefs)
            runCatching { app.applier.apply() }
            _status.value = Module.status()
            StatusNotifier.update(app, _status.value)
            say(R.string.recovery_restored)
        }
    }

    /** Explicit Reset after confirmation: clean defaults, then apply them like a normal settings change. */
    fun resetCorruptedSettings() {
        if (!prefs.recoveryPending) return
        app.appScope.launch {
            prefs.resetCorruptedToDefaults()
            app.ai.reloadCatalog()
            HealthWorker.schedule(app, prefs)
            AiCheckWorker.schedule(app, prefs)
            runCatching { app.applier.apply() }
            _status.value = Module.status()
            StatusNotifier.update(app, _status.value)
            say(R.string.recovery_reset_done)
        }
    }

    fun exportBackup(uri: Uri) = op {
        val text = Backup.export(app, prefs)
        withContext(Dispatchers.IO) {
            app.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } ?: throw IOException("cannot write")
        }
        say(R.string.backup_saved)
    }

    fun importBackup(uri: Uri) = op(R.string.backup_failed) {
        val text = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() } ?: throw IOException("cannot read")
        }
        Backup.import(app, prefs, presets, text)
        HealthWorker.schedule(app, prefs)
        app.ai.reloadCatalog()
        AiCheckWorker.schedule(app, prefs)
        if (prefs.enabled || prefs.tgws) app.applier.apply()
        say(R.string.backup_restored)
    }

    // ---- AI Smart DNS (separate from the Xray proxy; see app.manka.ai)

    /** Enables/disables Smart DNS; enabling first ensures ordinary dns:10853 is up, then probes. */
    fun aiToggle(on: Boolean) {
        if (!on) {
            prefs.aiEnabled = false
            app.ai.touch()
            AiCheckWorker.schedule(app, prefs)
            apply()
            return
        }
        if (!prefs.enabled) {
            say(R.string.ai_hero_need_bypass)
            return
        }
        if (app.ai.selected().isEmpty()) {
            say(R.string.ai_error_no_services)
            return
        }
        prefs.aiEnabled = true
        app.ai.touch()
        AiCheckWorker.schedule(app, prefs)
        if (app.ai.checking.value) return
        app.appScope.launch {
            try {
                // Ensure ordinary dns:10853 is started (needed for baseline even under system/plain DNS).
                if (_status.value.values["dns_running"] != "1") {
                    _status.value = app.applier.apply()
                }
                app.ai.check()
                _status.value = app.applier.apply()
                StatusNotifier.update(app, _status.value)
            } catch (e: Exception) {
                say(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Fast active-provider health check + immediate failover if the chosen provider dropped. */
    fun aiHealthFailover() {
        if (!prefs.enabled || !prefs.aiEnabled || app.ai.checking.value) return
        app.appScope.launch {
            runCatching {
                val res = app.ai.healthCheckAndFailover()
                if (res.needsFullCheck) {
                    app.ai.check()
                    _status.value = app.applier.apply()
                    StatusNotifier.update(app, _status.value)
                } else if (res.changed) {
                    _status.value = app.applier.apply()
                    StatusNotifier.update(app, _status.value)
                }
            }
        }
    }

    /** Probes all providers for the selected services and applies the new rules. */
    fun aiCheck() {
        if (!prefs.enabled) {
            say(R.string.ai_hero_need_bypass)
            return
        }
        if (app.ai.checking.value) return
        app.appScope.launch {
            try {
                if (_status.value.values["dns_running"] != "1") {
                    _status.value = app.applier.apply()
                }
                app.ai.check()
                _status.value = app.applier.apply()
                StatusNotifier.update(app, _status.value)
            } catch (e: Exception) {
                say(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun aiSelectService(serviceId: String, on: Boolean) {
        app.ai.selectService(serviceId, on)
        if (!prefs.aiEnabled) return
        val state = app.ai.readState()
        if (!on || (state.isCurrent() && state.service(serviceId) != null)) apply() else aiCheck()
    }

    fun aiSelectAll(ids: Set<String>) {
        prefs.aiServices = ids
        app.ai.touch()
        if (!prefs.aiEnabled) return
        val state = app.ai.readState()
        if (state.isCurrent() && ids.all { state.service(it) != null }) apply() else aiCheck()
    }

    fun aiSetOverride(serviceId: String, providerId: String?) {
        app.ai.setOverride(serviceId, providerId)
        if (!prefs.aiEnabled) return
        val state = app.ai.readState()
        val alreadyProbed = state.isCurrent() &&
            (providerId == null || state.result(serviceId, providerId) != null)
        if (alreadyProbed) apply() else aiCheck()
    }

    fun aiSaveCustomProvider(name: String, doh: String) {
        app.ai.setCustomProvider(name, doh)
        if (prefs.aiEnabled) aiCheck()
    }

    fun aiClearCustomProvider() {
        app.ai.clearCustomProvider()
        if (!prefs.aiEnabled) return
        if (app.ai.readState().isCurrent()) apply() else aiCheck()
    }

    fun aiSetAutoCheck(on: Boolean) {
        prefs.aiAutoCheck = on
        app.ai.touch()
        AiCheckWorker.schedule(app, prefs)
        if (on && prefs.aiEnabled) aiCheck()
    }

    fun aiRefreshCatalog() {
        app.appScope.launch {
            try {
                val changed = app.ai.refreshCatalog(true)
                if (prefs.aiEnabled && changed) aiCheck() else if (changed) apply()
                say(R.string.ai_catalog_updated)
            } catch (e: Exception) {
                say(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Own strategy of a service in a profile: preset id, Services.OFF, or null = the main strategy. */
    fun selectServicePreset(engine: Engine, key: String, service: String, id: String?) {
        remember(key)
        if (!prefs.hasOwnEngine(key)) prefs.setEngine(key, engine)
        prefs.setServicePreset(engine, key, service, id)
        if (prefs.enabled && prefs.engine(key) == engine) apply()
    }

    // ---- services: an own strategy for every app or site (see Services and ServicesScreen)

    /** Service the Services screen asked to auto-select; the auto screen consumes it. */
    val autoTarget = MutableStateFlow<String?>(null)

    private val _checkingService = MutableStateFlow<String?>(null)
    val checkingService: StateFlow<String?> = _checkingService

    /** Adds a user service or updates an existing one; false when the input is not usable. */
    fun saveCustomService(id: String?, title: String, domainsText: String, targets: List<String>? = null): Boolean {
        val domains = Services.parseDomains(domainsText)
        val name = title.trim()
        if (name.isEmpty() || domains.isEmpty()) return false
        val own = prefs.services.filter { Services.isCustom(it) }.toMutableList()
        val index = own.indexOfFirst { it.id == id }
        val savedTargets = if (targets == null && index >= 0) own[index].targets else Services.cleanTargets(targets.orEmpty())
        val service = Service(
            id = if (index >= 0) own[index].id else Services.newCustomId(),
            title = name.take(40),
            domains = domains,
            targetGroups = emptyList(),
            targets = savedTargets,
        )
        if (index >= 0) own[index] = service else own += service
        prefs.customServices = Services.serializeCustom(own)
        if (prefs.enabled) apply()
        return true
    }

    /** Removes a user service and its per-profile strategies; its hostlist disappears on apply. */
    fun deleteCustomService(service: Service) {
        val own = prefs.services.filter { Services.isCustom(it) && it.id != service.id }
        prefs.customServices = Services.serializeCustom(own)
        prefs.removeService(service.id)
        if (prefs.enabled) apply()
    }

    /** Share of hosts of a service that opened in the last check (null: never checked). */
    fun serviceRate(service: Service): Int? {
        if (service.targetGroups.isEmpty()) return prefs.serviceStatus[service.id]
        return service.targetGroups.mapNotNull { prefs.serviceStatus[it] }.minOrNull()
    }

    /** Quick check of one service: updates its own status without touching the others. */
    fun checkService(service: Service) {
        if (_checkingService.value != null) return
        _checkingService.value = service.id
        app.appScope.launch {
            try {
                ServiceCheck.check(app, service, prefs.autoTimeoutSec)
            } catch (e: Exception) {
                say(e.message ?: e.javaClass.simpleName)
            } finally {
                _checkingService.value = null
            }
        }
    }

    fun installModule() = op(R.string.module_install_failed) {
        val r = Module.install(app)
        if (!r.ok) throw IllegalStateException(r.out.lines().lastOrNull { it.isNotBlank() } ?: "code ${r.code}")
        store.resyncKits()
        runCatching { store.importBundledKits() }
        kitsImported = true
        app.applier.apply()
        say(R.string.module_installed)
    }

    companion object {
        private const val UPDATE_CHECK_INTERVAL = 6 * 60 * 60 * 1000L
        private const val SERVICE_CHECK_INTERVAL = 60 * 60 * 1000L
    }
}

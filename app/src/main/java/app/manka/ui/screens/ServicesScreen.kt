package app.manka.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import app.manka.R
import app.manka.autoselect.DiscoveredSite
import app.manka.autoselect.SiteDiscovery
import app.manka.core.Engine
import app.manka.core.Service
import app.manka.core.Services
import app.manka.switchTab
import app.manka.ui.Hint
import app.manka.ui.MainViewModel
import app.manka.ui.ScreenScaffold
import app.manka.ui.SectionCard
import app.manka.ui.StatusColors
import app.manka.ui.StatusPill
import kotlinx.coroutines.launch

/**
 * Own strategy for every app or site, as in the desktop build: a service is a domain hostlist with
 * its own bypass profile, everything not listed keeps the main strategy of the network profile.
 * The built-in four come from [Services]; the rest is added here by domains.
 */
@Composable
fun ServicesScreen(vm: MainViewModel, nav: NavHostController) {
    val prefs = vm.prefs
    val busy by vm.busy.collectAsState()
    val status by vm.status.collectAsState()
    val checking by vm.checkingService.collectAsState()
    val version by prefs.version.collectAsState()
    val presets by vm.presets.presets.collectAsState()
    val profile = status.ownProfile
    val engine = prefs.engine(profile)
    val services = remember(version) { prefs.services }
    // AUTO presets appear while a selection runs: the strategy name follows the repository
    val strategyNames = remember(presets) { presets.associate { it.id to it.name } }

    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Service?>(null) }
    var deleting by remember { mutableStateOf<Service?>(null) }

    ScreenScaffold(
        title = stringResource(R.string.services_title),
        subtitle = stringResource(R.string.services_profile, profileTitle(vm, profile)),
        busy = busy,
        actions = {
            IconButton(onClick = { adding = true }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.services_add))
            }
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = pad, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Hint(stringResource(R.string.services_hint)) }
            items(services, key = { it.id }) { s ->
                ServiceCard(
                    vm = vm,
                    nav = nav,
                    service = s,
                    engine = engine,
                    profile = profile,
                    checking = checking == s.id,
                    version = version,
                    strategyNames = strategyNames,
                    onEdit = { editing = s },
                    onDelete = { deleting = s },
                )
            }
            item {
                OutlinedButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.services_add))
                }
            }
        }
    }

    if (adding || editing != null) {
        val initial = if (adding) null else editing
        ServiceDialog(
            initial = initial,
            onDismiss = { adding = false; editing = null },
            onSave = { title, domains, targets -> vm.saveCustomService(initial?.id, title, domains, targets) },
        )
    }

    deleting?.let { s ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.services_delete_title, s.title)) },
            text = { Text(stringResource(R.string.services_delete_hint)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    vm.deleteCustomService(s)
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServiceCard(
    vm: MainViewModel,
    nav: NavHostController,
    service: Service,
    engine: Engine,
    profile: String,
    checking: Boolean,
    version: Int,
    strategyNames: Map<String, String>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val prefs = vm.prefs
    val own = remember(version, engine, profile) { prefs.effectiveServicePreset(engine, profile, service) }
    val strategy = when (own) {
        null -> stringResource(R.string.service_use_main)
        Services.OFF -> stringResource(R.string.service_off)
        else -> strategyNames[own] ?: own
    }
    val rate = remember(version) { vm.serviceRate(service) }
    val failed = remember(version) {
        (service.targetGroups.flatMap { prefs.serviceFailed[it].orEmpty() } + prefs.serviceFailed[service.id].orEmpty())
            .distinct()
    }
    val byedpi = engine == Engine.BYEDPI
    val canCustomize = !byedpi || service.packages.isNotEmpty()

    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(service.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Hint(domainsPreview(service))
            }
            if (rate != null) StatusPill(stringResource(R.string.services_rate, rate), rateColor(rate))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.services_strategy),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                strategy,
                Modifier.weight(1f).padding(start = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!canCustomize) Hint(stringResource(R.string.services_byedpi_hint))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(
                onClick = { vm.autoTarget.value = service.id; nav.switchTab("auto") },
                enabled = canCustomize && !checking,
            ) { Text(stringResource(R.string.services_pick)) }
            TextButton(
                onClick = { nav.navigate("presets/${engine.id}/$profile?service=${service.id}") },
                enabled = canCustomize,
            ) { Text(stringResource(R.string.services_choose)) }
            TextButton(
                onClick = { vm.selectServicePreset(engine, profile, service.id, null) },
                enabled = canCustomize && own != null,
            ) { Text(stringResource(R.string.services_main)) }
            TextButton(
                onClick = { vm.selectServicePreset(engine, profile, service.id, Services.OFF) },
                enabled = canCustomize && own != Services.OFF,
            ) { Text(stringResource(R.string.services_off)) }
            TextButton(onClick = { vm.checkService(service) }, enabled = !checking) {
                if (checking) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.services_check))
                }
            }
            if (Services.isCustom(service)) {
                TextButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                TextButton(onClick = onDelete) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (failed.isNotEmpty()) Hint(stringResource(R.string.services_failed_hosts, failed.joinToString(", ")))
    }
}

/**
 * Name and domains of a user service; the domains are normalised by the view model. For a new
 * service the URL can be scanned first (direct page, archive, scripts and passive DNS/CT); the
 * manual name + domains fields remain available as a fallback without network.
 */
@Composable
private fun ServiceDialog(initial: Service?, onDismiss: () -> Unit, onSave: (String, String, List<String>) -> Boolean) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var domains by remember(initial) { mutableStateOf(initial?.domains?.joinToString("\n").orEmpty()) }
    var url by remember(initial) { mutableStateOf("") }
    var finding by remember(initial) { mutableStateOf(false) }
    var found by remember(initial) { mutableStateOf<DiscoveredSite?>(null) }
    var error by remember(initial) { mutableStateOf<String?>(null) }
    var targetsText by remember(initial) { mutableStateOf(initial?.targets?.joinToString("\n").orEmpty()) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val parsed = Services.parseDomains(domains)

    AlertDialog(
        onDismissRequest = { if (!finding) onDismiss() },
        title = { Text(stringResource(if (initial == null) R.string.services_add else R.string.services_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (initial == null) {
                    OutlinedTextField(
                        value = url, onValueChange = { url = it; error = null }, singleLine = true,
                        label = { Text(stringResource(R.string.services_find_url)) },
                        placeholder = { Text("https://example.com/") }, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = {
                            if (finding || url.isBlank()) return@OutlinedButton
                            finding = true
                            error = null
                            scope.launch {
                                SiteDiscovery().discover(url.trim()).onSuccess { site ->
                                    found = site
                                    if (site.domains.isEmpty()) {
                                        error = context.getString(R.string.services_nothing_found)
                                    } else {
                                        if (title.isBlank()) title = site.title.ifBlank { site.hosts.firstOrNull().orEmpty().removePrefix("www.") }
                                        domains = site.domains.joinToString("\n")
                                        targetsText = site.targets.joinToString("\n")
                                    }
                                }.onFailure { error = it.message ?: it.javaClass.simpleName }
                                finding = false
                            }
                        },
                        enabled = !finding && url.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (finding) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.size(8.dp))
                        }
                        Text(stringResource(if (finding) R.string.services_finding else R.string.services_find))
                    }
                    error?.let { Hint(it, color = StatusColors.warn) }
                    found?.let { site ->
                        Hint(stringResource(R.string.services_found, site.hosts.size, site.domains.size))
                        if (site.partial) Hint(stringResource(R.string.services_discovery_partial), color = StatusColors.warn)
                        if (site.loginUrls.isNotEmpty()) Hint(stringResource(R.string.services_login_found, site.loginUrls.joinToString(", ")))
                        if (site.sources.isNotEmpty()) Hint(stringResource(R.string.services_sources, site.sources.joinToString(", ")))
                    }
                }
                OutlinedTextField(
                    value = title, onValueChange = { title = it }, singleLine = true,
                    label = { Text(stringResource(R.string.services_name)) }, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = domains, onValueChange = { domains = it }, minLines = 4, maxLines = 8,
                    label = { Text(stringResource(R.string.services_domains)) }, modifier = Modifier.fillMaxWidth(),
                )
                if (found != null) {
                    OutlinedTextField(
                        value = targetsText, onValueChange = { targetsText = it }, minLines = 2, maxLines = 5,
                        label = { Text(stringResource(R.string.services_targets)) }, modifier = Modifier.fillMaxWidth(),
                    )
                }
                Hint(stringResource(R.string.services_domains_hint))
                Hint(stringResource(R.string.services_domains_count, parsed.size))
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val targets = Services.cleanTargets(targetsText.lines())
                    if (onSave(title, domains, targets)) onDismiss()
                },
                enabled = !finding && title.isNotBlank() && parsed.isNotEmpty(),
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !finding) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun domainsPreview(s: Service): String =
    s.domains.take(3).joinToString(", ") + if (s.domains.size > 3) "  +${s.domains.size - 3}" else ""

private fun rateColor(rate: Int): Color = when {
    rate >= 80 -> StatusColors.ok
    rate >= 40 -> StatusColors.warn
    else -> StatusColors.bad
}

package app.manka.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import app.manka.R
import app.manka.ai.AiLogic
import app.manka.ai.AiManager
import app.manka.ai.AiProvider
import app.manka.ai.AiService
import app.manka.ai.AiState
import app.manka.core.Prefs
import app.manka.ui.Hint
import app.manka.ui.HintStyle
import app.manka.ui.MainViewModel
import app.manka.ui.Mono
import app.manka.ui.ScreenScaffold
import app.manka.ui.SectionCard
import app.manka.ui.StatusColors
import app.manka.ui.StatusPill
import app.manka.ui.SwitchRow

@Composable
fun AiScreen(vm: MainViewModel, nav: NavHostController) {
    val prefs = vm.prefs
    val context = LocalContext.current
    val busy by vm.busy.collectAsState()
    val status by vm.status.collectAsState()
    val version by prefs.version.collectAsState()
    val checking by vm.ai.checking.collectAsState()
    val progress by vm.ai.progress.collectAsState()
    val catalog by vm.ai.catalog.collectAsState()

    val revision by vm.ai.revision.collectAsState()
    val state by vm.ai.state.collectAsState()
    val selected = remember(revision, catalog) { vm.ai.selected(catalog) }
    val providers = remember(revision, catalog) { vm.ai.providers(catalog) }
    val overrides = remember(revision) { vm.ai.overrides() }
    val selectedServices = catalog.services.filter { it.id in selected }
    val workingCount = selectedServices.count { vm.ai.chosenFor(it.id, state) != null }
    val hasResults = selectedServices.any { state.service(it.id) != null }
    val on = prefs.aiEnabled
    val canCheck = status.usable && prefs.enabled && !busy && !checking
    // Apps intercepted by an active Xray proxy go through the user's key, not Smart DNS: say it
    // explicitly when such an AI app is in the proxy list, instead of silently losing Smart DNS.
    val aiPackages = remember {
        setOf(
            "com.google.android.apps.bard", "com.google.android.googlequicksearchbox", "com.anthropic.claude",
            "com.openai.chatgpt", "ai.perplexity.app.android", "com.microsoft.copilot", "ai.x.grok", "com.microsoft.bing",
        )
    }
    val xrayConflictApps = remember(version, prefs.proxy, prefs.proxyApps, prefs.proxyKey) {
        if (!prefs.proxy || vm.app.applier.proxyServer() == null) emptyList()
        else {
            val pm = context.packageManager
            prefs.proxyApps.intersect(aiPackages).mapNotNull { pkg ->
                runCatching {
                    @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
                }.getOrNull()
            }.sorted()
        }
    }

    var reportOpen by remember { mutableStateOf(false) }
    var pickerService by remember { mutableStateOf<String?>(null) }
    var customOpen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val day = 24 * 60 * 60 * 1000L
        if (System.currentTimeMillis() - prefs.aiCatalogTime > day) {
            runCatching { vm.ai.refreshCatalog(false) }
        }
    }

    ScreenScaffold(
        title = stringResource(R.string.ai_title),
        subtitle = stringResource(R.string.ai_subtitle),
        busy = busy,
        actions = {
            IconButton(onClick = { vm.aiRefreshCatalog() }) {
                Icon(Icons.Filled.Refresh, stringResource(R.string.ai_refresh_catalog))
            }
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(pad),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---------------- hero: Smart DNS state and the two main actions
            val heroContent = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
            SectionCard(
                containerColor = if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = heroContent,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            stringResource(if (on) R.string.ai_hero_on_title else R.string.ai_hero_off_title),
                            style = MaterialTheme.typography.headlineSmall,
                            color = heroContent,
                        )
                        val heroSub = when {
                            !on -> stringResource(R.string.ai_hero_off_sub)
                            state.checkedAt > 0 -> stringResource(
                                R.string.ai_hero_on_sub,
                                workingCount,
                                selected.size,
                                DateUtils.getRelativeTimeSpanString(state.checkedAt).toString(),
                            )
                            else -> stringResource(R.string.ai_hero_never)
                        }
                        Hint(
                            heroSub,
                            color = if (on) heroContent.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Hint(
                            stringResource(R.string.ai_profile_scope, profileTitle(vm, status.ownProfile)),
                            color = if (on) heroContent.copy(alpha = 0.75f) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = on,
                        onCheckedChange = { vm.aiToggle(it) },
                        enabled = status.usable && !busy && !checking,
                    )
                }
                if (!prefs.enabled) {
                    Hint(
                        stringResource(R.string.ai_hero_need_bypass),
                        color = if (on) heroContent.copy(alpha = 0.85f) else StatusColors.warn,
                    )
                }
                if (checking) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = heroContent)
                    Hint(
                        progress.ifBlank { stringResource(R.string.ai_progress_start) },
                        color = if (on) heroContent.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { vm.aiCheck() },
                        enabled = canCheck,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (checking) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        }
                        Text(
                            stringResource(
                                when {
                                    checking -> R.string.ai_checking
                                    state.checkedAt > 0 -> R.string.ai_check_again
                                    else -> R.string.ai_check
                                },
                            ),
                            modifier = Modifier.padding(start = if (checking) 8.dp else 0.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = { reportOpen = true },
                        enabled = state.checkedAt > 0 || hasResults,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = heroContent),
                        border = BorderStroke(1.dp, heroContent.copy(alpha = 0.5f)),
                    ) { Text(stringResource(R.string.ai_report)) }
                }
                if (!prefs.enabled) Hint(stringResource(R.string.ai_probe_disabled), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // ---------------- the two access methods: Smart DNS vs Xray key
            SectionCard(title = stringResource(R.string.ai_ways_title)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.AutoAwesome, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(21.dp)) }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("Smart DNS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Hint(stringResource(R.string.ai_way_smartdns_sub))
                    }
                    StatusPill(
                        stringResource(if (on) R.string.ai_on else R.string.ai_off),
                        if (on) StatusColors.ok else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.VpnKey, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(21.dp)) }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.proxy_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Hint(stringResource(R.string.ai_way_xray_sub))
                        Hint(proxyState(vm))
                    }
                    TextButton(onClick = { nav.navigate("proxy") { launchSingleTop = true } }) {
                        Text(stringResource(R.string.ai_way_configure))
                    }
                }
                Hint(stringResource(R.string.ai_profile_hint))
                Hint(stringResource(R.string.ai_way_hint))
                if (xrayConflictApps.isNotEmpty()) {
                    Hint(stringResource(R.string.ai_conflict_note, xrayConflictApps.joinToString(", ")), color = StatusColors.warn)
                }
            }

            // ---------------- services: one row per AI service, provider chip opens the picker
            SectionCard(
                title = stringResource(R.string.ai_services_title),
                trailing = {
                    if (on && selected.isNotEmpty()) {
                        val color = when {
                            !hasResults -> MaterialTheme.colorScheme.onSurfaceVariant
                            workingCount == selected.size -> StatusColors.ok
                            workingCount > 0 -> StatusColors.warn
                            else -> StatusColors.bad
                        }
                        StatusPill(stringResource(R.string.ai_services_count, workingCount, selected.size), color)
                    }
                },
            ) {
                catalog.services.forEach { service ->
                    AiServiceRow(
                        service = service,
                        selected = service.id in selected,
                        checking = checking,
                        state = state,
                        providers = providers,
                        prefs = prefs,
                        override = overrides[service.id],
                        chosen = if (service.id in selected) vm.ai.chosenFor(service.id, state) else null,
                        onToggle = { vm.aiSelectService(service.id, !(service.id in selected)) },
                        onPick = { pickerService = service.id },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = { vm.aiSelectAll(catalog.services.map { it.id }.toSet()) }, enabled = !checking) {
                        Text(stringResource(R.string.ai_select_all))
                    }
                    TextButton(onClick = { vm.aiSelectAll(catalog.defaultSelected) }, enabled = !checking) {
                        Text(stringResource(R.string.ai_select_defaults))
                    }
                    TextButton(onClick = { vm.aiSelectAll(emptySet()) }, enabled = !checking) {
                        Text(stringResource(R.string.ai_clear))
                    }
                }
            }

            // ---------------- selection policy and custom DoH
            SectionCard(title = stringResource(R.string.ai_pick_title)) {
                SwitchRow(
                    title = stringResource(R.string.ai_auto_check),
                    subtitle = stringResource(R.string.ai_auto_check_sub),
                    checked = prefs.aiAutoCheck,
                    enabled = !checking,
                    onChange = { vm.aiSetAutoCheck(it) },
                )
                Hint(stringResource(R.string.ai_pick_hint))
                if (state.checkedAt > 0) {
                    Hint(
                        stringResource(
                            R.string.ai_last_check,
                            DateUtils.getRelativeTimeSpanString(state.checkedAt).toString(),
                        ),
                    )
                }
                val custom = vm.ai.customProvider()
                if (custom != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.ai_custom_edit, custom.name),
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Hint(custom.doh)
                        }
                        TextButton(onClick = { vm.aiClearCustomProvider() }, enabled = !checking) {
                            Text(stringResource(R.string.ai_delete))
                        }
                    }
                }
                OutlinedButton(onClick = { customOpen = true }, enabled = !checking) {
                    Icon(Icons.Filled.Add, null, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.ai_custom_add), modifier = Modifier.padding(start = 8.dp))
                }
            }

            Hint(stringResource(R.string.ai_privacy), Modifier.padding(horizontal = 4.dp))
        }
    }

    // ---------------- dialogs
    val picker = pickerService?.let { id -> catalog.services.firstOrNull { it.id == id } }
    if (picker != null) {
        AlertDialog(
            onDismissRequest = { pickerService = null },
            title = { Text(stringResource(R.string.ai_picker_title, picker.name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    ProviderOption(
                        title = stringResource(R.string.ai_picker_auto),
                        subtitle = stringResource(R.string.ai_picker_auto_sub),
                        selected = overrides[picker.id] == null,
                        subtitleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = { pickerService = null; vm.aiSetOverride(picker.id, null) },
                    )
                    providers.forEach { p ->
                        val r = state.result(picker.id, p.id)
                        val ok = r?.ok == true
                        val sub = when {
                            r == null -> stringResource(R.string.ai_picker_not_checked)
                            ok -> "✓ ${r.latencyMs} ms · ${r.coverage}/${r.total}" + if (r.exitCountry.isNotBlank()) " · ${r.exitCountry}" else ""
                            else -> "✗ " + r.error.ifBlank { stringResource(R.string.ai_status_no_dns) }
                        }
                        ProviderOption(
                            title = providerLabel(p.id, providers, prefs),
                            subtitle = sub,
                            selected = overrides[picker.id] == p.id,
                            subtitleColor = when {
                                r == null -> MaterialTheme.colorScheme.onSurfaceVariant
                                ok -> StatusColors.ok
                                else -> StatusColors.bad
                            },
                            onClick = { pickerService = null; vm.aiSetOverride(picker.id, p.id) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickerService = null }) { Text(stringResource(R.string.ai_close)) }
            },
        )
    }

    if (reportOpen) {
        val report = remember(revision, catalog, state) { buildReport(state, selectedServices, providers, prefs, vm.ai, context) }
        AlertDialog(
            onDismissRequest = { reportOpen = false },
            title = { Text(stringResource(R.string.ai_report_title)) },
            text = {
                if (report.isBlank()) Hint(stringResource(R.string.ai_report_empty))
                else Mono(report, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("manka ai report", report))
                        vm.say(R.string.ai_report_copied)
                    }, enabled = report.isNotBlank()) { Text(stringResource(R.string.ai_report_copy)) }
                    TextButton(onClick = { reportOpen = false }) { Text(stringResource(R.string.ai_close)) }
                }
            },
        )
    }

    if (customOpen) {
        var cname by remember { mutableStateOf(prefs.aiCustomName) }
        var curl by remember { mutableStateOf(prefs.aiCustomDoh) }
        val valid = AiLogic.validDoh(curl.trim())
        AlertDialog(
            onDismissRequest = { customOpen = false },
            title = { Text(stringResource(R.string.ai_custom_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = cname,
                        onValueChange = { cname = it },
                        label = { Text(stringResource(R.string.ai_custom_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = curl,
                        onValueChange = { curl = it },
                        label = { Text(stringResource(R.string.ai_custom_url)) },
                        placeholder = { Text("https://example.com/dns-query") },
                        singleLine = true,
                        isError = curl.isNotBlank() && !valid,
                        supportingText = {
                            if (curl.isNotBlank() && !valid) Text(stringResource(R.string.ai_custom_bad), color = MaterialTheme.colorScheme.error)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Hint(stringResource(R.string.ai_custom_hint))
                    if (prefs.aiCustomDoh.isNotBlank()) {
                        TextButton(onClick = { vm.aiClearCustomProvider(); customOpen = false }) {
                            Text(stringResource(R.string.ai_delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { vm.aiSaveCustomProvider(cname, curl); customOpen = false },
                    enabled = valid,
                ) { Text(stringResource(R.string.ai_save)) }
            },
            dismissButton = {
                TextButton(onClick = { customOpen = false }) { Text(stringResource(R.string.ai_cancel)) }
            },
        )
    }
}

@Composable
private fun AiServiceRow(
    service: AiService,
    selected: Boolean,
    checking: Boolean,
    state: AiState,
    providers: List<AiProvider>,
    prefs: Prefs,
    override: String?,
    chosen: String?,
    onToggle: () -> Unit,
    onPick: () -> Unit,
) {
    val result = chosen?.let { state.result(service.id, it) }
    val statusText: String
    val dot: Color
    when {
        !selected -> {
            statusText = stringResource(R.string.ai_status_off)
            dot = MaterialTheme.colorScheme.outline
        }
        checking && state.service(service.id) == null -> {
            statusText = stringResource(R.string.ai_status_progress)
            dot = StatusColors.warn
        }
        state.checkedAt == 0L || state.service(service.id) == null -> {
            statusText = stringResource(R.string.ai_status_check)
            dot = MaterialTheme.colorScheme.onSurfaceVariant
        }
        override != null && chosen == null -> {
            statusText = stringResource(R.string.ai_status_manual_fail)
            dot = StatusColors.bad
        }
        chosen != null && result != null -> {
            statusText = stringResource(R.string.ai_status_working, providerLabel(chosen, providers, prefs), result.latencyMs)
            dot = StatusColors.ok
        }
        else -> {
            statusText = stringResource(R.string.ai_status_no_dns)
            dot = StatusColors.bad
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onToggle).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = { onToggle() })
        Column(Modifier.weight(1f).padding(start = 2.dp, end = 8.dp)) {
            Text(
                service.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(7.dp).background(dot, CircleShape))
                Text(
                    statusText,
                    style = HintStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Surface(
                onClick = onPick,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Row(
                    Modifier.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        if (override != null) providerLabel(override, providers, prefs) else stringResource(R.string.ai_auto_chip),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(Icons.Filled.ExpandMore, null, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun ProviderOption(
    title: String,
    subtitle: String,
    selected: Boolean,
    subtitleColor: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            Text(subtitle, style = HintStyle, color = subtitleColor)
        }
    }
}

/** Label for a provider id: custom provider uses the user's name, unknown ids stay readable. */
@Composable
private fun providerLabel(id: String, providers: List<AiProvider>, prefs: Prefs): String {
    return when {
        id == AiLogic.CUSTOM_ID -> prefs.aiCustomName.trim().ifEmpty { stringResource(R.string.ai_custom_add) }
        else -> providers.firstOrNull { it.id == id }?.name ?: id
    }
}

private fun providerLabelPlain(id: String, providers: List<AiProvider>, prefs: Prefs, customLabel: String): String = when {
    id == AiLogic.CUSTOM_ID -> prefs.aiCustomName.trim().ifEmpty { customLabel }
    else -> providers.firstOrNull { it.id == id }?.name ?: id
}

private fun buildReport(
    state: AiState,
    services: List<AiService>,
    providers: List<AiProvider>,
    prefs: Prefs,
    ai: AiManager,
    context: android.content.Context,
): String {
    if (state.checkedAt == 0L) return ""
    val custom = context.getString(R.string.ai_custom_add)
    return buildString {
        appendLine("Manka · AI Smart DNS")
        appendLine("checked=${DateUtils.getRelativeTimeSpanString(state.checkedAt)}")
        for (s in services) {
            val chosen = ai.chosenFor(s.id, state)
            val chosenLabel = chosen?.let { providerLabelPlain(it, providers, prefs, custom) } ?: "—"
            val manual = ai.overrides().containsKey(s.id)
            appendLine()
            appendLine("${s.name}: $chosenLabel" + if (manual) " (manual)" else " (auto)")
            val results = state.service(s.id)?.results.orEmpty().sortedWith(compareByDescending<app.manka.ai.AiProviderResult> { it.ok }.thenBy { it.latencyMs })
            for (r in results) {
                val mark = if (r.ok) "OK  " else "FAIL"
                val name = providerLabelPlain(r.providerId, providers, prefs, custom)
                val extra = buildString {
                    if (r.latencyMs > 0) append(" · ${r.latencyMs} ms")
                    append(" · ${r.coverage}/${r.total}")
                    if (r.exitCountry.isNotBlank()) append(" · ${r.exitCountry}")
                    if (r.error.isNotBlank()) append(" · ${r.error}")
                }
                appendLine("  $mark $name$extra")
            }
        }
    }.trim()
}

package app.manka.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.manka.R
import app.manka.core.FailureKind
import app.manka.core.HostFailure
import app.manka.core.HostlistCheckProgress
import app.manka.core.HostlistCheckReport
import app.manka.core.HostlistCheckRequest
import app.manka.core.HostlistCheckStore
import app.manka.core.HostlistChecker
import app.manka.core.ModuleHostlistSource
import app.manka.core.Services
import kotlinx.coroutines.launch

/** Full/quick hostlist probe with progress, cancellation, failure filter and create-service action. */
@Composable
fun HostlistCheckContent(vm: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val checker = remember { HostlistChecker() }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(HostlistCheckProgress()) }
    var report by remember { mutableStateOf(runCatching { HostlistCheckStore.load(context) }.getOrNull()) }
    var includeExcluded by remember { mutableStateOf(false) }
    var hideDns by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var addFailure by remember { mutableStateOf<HostFailure?>(null) }

    fun start(full: Boolean) {
        if (running) return
        if (vm.autoSelector.busy) {
            error = context.getString(R.string.hostlist_busy_auto)
            return
        }
        val timeout = vm.prefs.autoTimeoutSec.coerceIn(2, 30)
        val request = if (full) HostlistCheckRequest.full(timeout, includeExcluded)
        else HostlistCheckRequest.fast(timeout, includeExcluded)
        running = true
        error = null
        progress = HostlistCheckProgress()
        scope.launch {
            try {
                val r = checker.run(ModuleHostlistSource(), request) { progress = it }
                runCatching { HostlistCheckStore.save(context, r) }
                report = r
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                running = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Hint(stringResource(R.string.hostlist_hint))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { start(false) }, enabled = !running, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.hostlist_fast))
            }
            OutlinedButton(onClick = { start(true) }, enabled = !running, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.hostlist_full))
            }
        }
        SwitchRow(
            title = stringResource(R.string.hostlist_include_excluded),
            checked = includeExcluded,
            enabled = !running,
            onChange = { includeExcluded = it },
        )
        if (running) {
            LinearProgressIndicator(progress = { progress.percent / 100f }, modifier = Modifier.fillMaxWidth())
            Text(
                stringResource(R.string.hostlist_progress, progress.checked, progress.total, progress.failed, progress.dnsFailed),
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = { checker.cancel() }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.hostlist_stop))
            }
        }
        error?.let { Hint(it, color = StatusColors.warn) }
        report?.let { r ->
            val title = stringResource(
                if (r.cancelled) R.string.hostlist_result_cancelled else R.string.hostlist_result,
                r.checked, r.total, r.failed, r.dnsFailed, r.percent,
            )
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (r.skippedExcluded > 0) Hint(stringResource(R.string.hostlist_skipped, r.skippedExcluded))
            if (r.failures.isNotEmpty()) {
                SwitchRow(
                    title = stringResource(R.string.hostlist_hide_dns),
                    checked = hideDns,
                    enabled = !running,
                    onChange = { hideDns = it },
                )
                val shown = r.failures.filter { !hideDns || it.kind != FailureKind.DNS }
                Column(Modifier.fillMaxWidth()) {
                    shown.take(100).forEach { f ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(f.domain, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                                Text(
                                    f.kind + " · " + f.error + (if (f.message.isNotBlank()) " · " + f.message.take(90) else ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { addFailure = f }) { Text(stringResource(R.string.hostlist_add_service)) }
                        }
                    }
                    if (shown.size > 100) Hint(stringResource(R.string.hostlist_more, shown.size - 100))
                }
            }
        }
    }

    addFailure?.let { f ->
        var title by remember(f) { mutableStateOf(f.domain) }
        var domains by remember(f) { mutableStateOf(f.domain) }
        val parsed = Services.parseDomains(domains)
        AlertDialog(
            onDismissRequest = { addFailure = null },
            title = { Text(stringResource(R.string.hostlist_add_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, singleLine = true,
                        label = { Text(stringResource(R.string.services_name)) }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = domains, onValueChange = { domains = it }, minLines = 3,
                        label = { Text(stringResource(R.string.services_domains)) }, modifier = Modifier.fillMaxWidth())
                    Hint(stringResource(R.string.hostlist_add_hint))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { if (vm.saveCustomService(null, title, domains)) addFailure = null },
                    enabled = title.isNotBlank() && parsed.isNotEmpty(),
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { addFailure = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

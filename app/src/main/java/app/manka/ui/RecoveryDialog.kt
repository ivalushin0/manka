package app.manka.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.manka.R

/**
 * Blocking recovery decision shown at the root of the app when SharedPreferences was damaged.
 * There is deliberately no dismiss: normal writes stay blocked until Restore or an explicitly
 * confirmed Reset is chosen.
 */
@Composable
fun SettingsRecoveryDialog(vm: MainViewModel) {
    val prefs = vm.prefs
    val version by prefs.version.collectAsState()
    val pending = remember(version) { prefs.recoveryPending }
    if (!pending) return
    var confirmReset by remember { mutableStateOf(false) }
    if (!confirmReset) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.recovery_title)) },
            text = {
                Text(
                    stringResource(R.string.recovery_text) +
                        if (prefs.recoverySnapshot != null) "\n\n" + stringResource(R.string.recovery_saved, prefs.recoverySnapshot.orEmpty()) else "",
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.recoverSettingsFromBackup() }) {
                    Text(stringResource(R.string.recovery_restore))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = true }) {
                    Text(stringResource(R.string.recovery_reset), color = MaterialTheme.colorScheme.error)
                }
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.recovery_reset_title)) },
            text = { Text(stringResource(R.string.recovery_reset_warning)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    vm.resetCorruptedSettings()
                }) { Text(stringResource(R.string.recovery_reset_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

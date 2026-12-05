package app.manka.ui.screens

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.manka.R
import app.manka.core.NetLists
import app.manka.store.StoreCategory
import app.manka.store.StoreItem
import app.manka.ui.Hint
import app.manka.ui.MainViewModel
import app.manka.ui.ScreenScaffold
import app.manka.ui.SectionCard
import app.manka.ui.StatusColors
import app.manka.ui.StatusPill

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StoreScreen(vm: MainViewModel, onBack: () -> Unit) {
    val busy by vm.busy.collectAsState()
    val status by vm.status.collectAsState()
    val version by vm.prefs.version.collectAsState()
    var items by remember { mutableStateOf<List<StoreItem>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    val categories = listOf(StoreCategory.CONFIGS, StoreCategory.SUBSCRIPTIONS, StoreCategory.COMPONENTS)

    LaunchedEffect(reload) { items = runCatching { vm.store.items() }.getOrDefault(emptyList()) }

    ScreenScaffold(
        title = stringResource(R.string.store_title),
        onBack = onBack,
        busy = busy,
        actions = {
            IconButton(onClick = {
                vm.op(R.string.store_refresh_failed) {
                    vm.store.refreshIndex()
                    vm.say(R.string.store_refreshed)
                    reload++
                }
            }) { Icon(Icons.Filled.CloudDownload, stringResource(R.string.store_refresh)) }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize()) {
            // a segmented pill instead of a tab row: the expressive way to switch store sections
            SingleChoiceSegmentedButtonRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                categories.forEachIndexed { i, c ->
                    SegmentedButton(
                        selected = tab == i,
                        onClick = { tab = i },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = categories.size),
                        label = {
                            Text(
                                stringResource(
                                    when (c) {
                                        StoreCategory.CONFIGS -> R.string.store_configs
                                        StoreCategory.SUBSCRIPTIONS -> R.string.store_lists
                                        else -> R.string.store_components
                                    },
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
            // Windows-only components of the CDPI UI store cannot work here: do not show them at all
            val shown = items.filter {
                it.category == categories[tab] && it.support != StoreItem.Support.UNSUPPORTED
            }
            LazyColumn(contentPadding = pad, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Hint(stringResource(R.string.store_hint)) }
                if (categories[tab] == StoreCategory.SUBSCRIPTIONS) item { MankaListsCard(vm) }
                item { Hint(stringResource(R.string.store_auto_hint)) }
                items(shown, key = { it.storeId }) { item ->
                    StoreItemCard(vm, item, version, enabled = !busy && status.usable)
                }
            }
        }
    }
}

/** The lists that ship with Manka (blocked Meta ranges, Telegram's CF domains...), not the store. */
@Composable
private fun MankaListsCard(vm: MainViewModel) {
    val version by vm.prefs.version.collectAsState()
    val lists = remember(version) { NetLists.current(vm.prefs) }
    val time = remember(version) { vm.prefs.netListsTime }
    SectionCard(title = stringResource(R.string.store_lists_card)) {
        if (time > 0) {
            Hint(
                stringResource(
                    R.string.store_lists_version,
                    lists.version,
                    DateUtils.getRelativeTimeSpanString(time).toString(),
                ),
            )
        } else {
            Hint(stringResource(R.string.store_lists_never))
        }
        Hint(stringResource(R.string.store_lists_auto))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StoreItemCard(vm: MainViewModel, item: StoreItem, @Suppress("UNUSED_PARAMETER") version: Int, enabled: Boolean) {
    val context = LocalContext.current
    var more by remember { mutableStateOf(false) }
    var installed by remember(item.storeId) { mutableStateOf(vm.store.installedVersion(item)) }
    var available by remember(item.storeId) { mutableStateOf<String?>(null) }
    var checking by remember(item.storeId) { mutableStateOf(false) }
    var checkFailed by remember(item.storeId) { mutableStateOf(false) }
    var refresh by remember(item.storeId) { mutableIntStateOf(0) }
    val subscription = item.versionControl == "subscription"

    // What the store has now: one GitHub API call per installed kit (not for the list subscriptions,
    // their version is "latest" by design)
    LaunchedEffect(item.storeId, refresh) {
        if (item.support == StoreItem.Support.INSTALL && !subscription && installed != null) {
            checking = true
            checkFailed = false
            available = null
            val result = runCatching { vm.store.latestRelease(item).tag }
            available = result.getOrNull()
            checkFailed = result.isFailure
            checking = false
        }
    }

    // The state pill in the card header: up to date, update, checking, or the check failed.
    val inst = installed
    val avail = available
    val updateAvailable = !subscription && inst != null && avail != null && avail != inst
    val upToDate = !subscription && inst != null && avail != null && avail == inst
    val pillText: String? = when {
        item.support != StoreItem.Support.INSTALL || inst == null -> null
        subscription -> stringResource(R.string.store_auto_short)
        checking -> stringResource(R.string.store_checking_short)
        checkFailed -> stringResource(R.string.store_check_failed_short)
        updateAvailable -> stringResource(R.string.store_update_available_short)
        upToDate -> stringResource(R.string.store_up_to_date)
        else -> null
    }
    val pillColor = when {
        subscription -> MaterialTheme.colorScheme.tertiary
        checking -> MaterialTheme.colorScheme.onSurfaceVariant
        checkFailed || updateAvailable -> StatusColors.warn
        else -> StatusColors.ok
    }
    val trailing: (@Composable () -> Unit)? =
        if (pillText != null) ({ StatusPill(pillText, pillColor) }) else null

    SectionCard(title = item.shortName, trailing = trailing) {
        Hint(stringResource(R.string.store_by, item.developer))
        if (item.smallDescription.isNotBlank()) Text(item.smallDescription, style = MaterialTheme.typography.bodyMedium)
        if (more && item.description.isNotBlank()) Text(item.description, style = MaterialTheme.typography.bodySmall)
        item.warning?.let { if (more) Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item.links.forEach { (name, url) ->
                AssistChip(
                    onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    },
                    label = { Text(name) },
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            when (item.support) {
                StoreItem.Support.INSTALL -> {
                    if (inst == null) {
                        Button(enabled = enabled, onClick = {
                            vm.op(R.string.store_install_failed) {
                                vm.store.install(item)
                                vm.say(R.string.store_installed, item.shortName)
                            }
                            installed = vm.store.installedVersion(item)
                            refresh++
                        }) { Text(stringResource(R.string.install)) }
                    } else {
                        // "Update" only when the store really has a newer version: a button that is
                        // always there tells nothing and makes people skip updates.
                        if (updateAvailable) {
                            Button(enabled = enabled, onClick = {
                                vm.op(R.string.store_install_failed) {
                                    vm.store.install(item)
                                    vm.say(R.string.store_updated, item.shortName)
                                }
                                installed = vm.store.installedVersion(item)
                                available = installed
                                refresh++
                            }) {
                                Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(stringResource(R.string.store_update_to, avail), modifier = Modifier.padding(start = 8.dp))
                            }
                        }
                        TextButton(enabled = enabled, onClick = {
                            vm.op { vm.store.remove(item) }
                            installed = null
                            available = null
                        }) { Text(stringResource(R.string.delete)) }
                    }
                }
                StoreItem.Support.BUNDLED -> Hint(stringResource(R.string.store_bundled))
                StoreItem.Support.UNSUPPORTED -> {} // hidden by the screen
            }
            if (item.description.isNotBlank() || item.warning != null) {
                TextButton(onClick = { more = !more }) {
                    Text(stringResource(if (more) R.string.less else R.string.more))
                }
            }
        }
        if (inst != null) {
            if (subscription) {
                Hint(stringResource(R.string.store_subscription_version))
            } else {
                Hint(stringResource(R.string.store_installed_version, inst))
                if (updateAvailable) Hint(stringResource(R.string.store_available_version, avail))
                if (checkFailed) TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.store_retry)) }
            }
        }
        if (item.type == "lsubscription" && installed != null) Hint(stringResource(R.string.store_list_path, item.storeId))
    }
}

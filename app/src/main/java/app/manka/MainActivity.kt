package app.manka

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.manka.core.Engine
import app.manka.ui.LocalBottomContentPadding
import app.manka.ui.MainViewModel
import app.manka.ui.SettingsRecoveryDialog
import app.manka.ui.screens.AiScreen
import app.manka.ui.screens.AppsScreen
import app.manka.ui.screens.AutoSelectScreen
import app.manka.ui.screens.DoctorScreen
import app.manka.ui.screens.HistoryRunScreen
import app.manka.ui.screens.HistoryScreen
import app.manka.ui.screens.HomeScreen
import app.manka.ui.screens.LogsScreen
import app.manka.ui.screens.PresetsScreen
import app.manka.ui.screens.ProfileScreen
import app.manka.ui.screens.ProxyAppsScreen
import app.manka.ui.screens.ProxyScreen
import app.manka.ui.screens.ServicesScreen
import app.manka.ui.screens.SettingsScreen
import app.manka.ui.screens.StoreScreen
import app.manka.ui.screens.TelegramScreen
import app.manka.ui.theme.MankaTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        // the app always uses the dark brand palette: light system-bar icons, whatever the system theme
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MankaTheme {
                MankaNav(vm)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refresh()
    }
}

private data class Tab(val route: String, val label: Int, val icon: ImageVector)

private val tabs = listOf(
    Tab("home", R.string.tab_home, Icons.Filled.Home),
    Tab("ai", R.string.tab_ai, Icons.Filled.AutoAwesome),
    Tab("auto", R.string.tab_auto, Icons.Filled.AutoFixHigh),
    Tab("services", R.string.tab_services, Icons.Filled.Apps),
    Tab("settings", R.string.tab_settings, Icons.Filled.Settings),
)

/** Height under the content for the floating navigation pill. */
private val PillSpace = 96.dp

@Composable
private fun MankaNav(vm: MainViewModel) {
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        vm.messages.collect { snackbar.showSnackbar(it) }
    }
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val topLevel = tabs.any { it.route == route }

    Scaffold(
        contentWindowInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom),
        snackbarHost = {
            SnackbarHost(snackbar, modifier = Modifier.padding(bottom = if (topLevel) PillSpace else 0.dp))
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val bottomSpace = if (topLevel) PillSpace else 0.dp
            CompositionLocalProvider(LocalBottomContentPadding provides bottomSpace) {
                NavHost(
                    nav,
                    startDestination = "home",
                    modifier = Modifier.fillMaxSize(),
                ) {
                    composable("home") { HomeScreen(vm, nav) }
                    composable("ai") { AiScreen(vm, nav) }
                    composable("auto") { AutoSelectScreen(vm, nav) }
                    composable("services") { ServicesScreen(vm, nav) }
                    composable("store") { StoreScreen(vm) { nav.popBackStack() } }
                    composable("settings") { SettingsScreen(vm, nav) }
                    composable("telegram") { TelegramScreen(vm) { nav.popBackStack() } }
                    composable("doctor") { DoctorScreen(vm) { nav.popBackStack() } }
                    composable("apps") { AppsScreen(vm) { nav.popBackStack() } }
                    composable("proxy") { ProxyScreen(vm, nav) }
                    composable("proxy_apps") { ProxyAppsScreen(vm) { nav.popBackStack() } }
                    composable("profile") { ProfileScreen(vm, nav) }
                    composable("logs") { LogsScreen(vm) { nav.popBackStack() } }
                    composable(
                        "presets/{engine}/{net}?service={service}",
                        arguments = listOf(
                            navArgument("engine") { type = NavType.StringType },
                            navArgument("net") { type = NavType.StringType },
                            navArgument("service") { type = NavType.StringType; nullable = true; defaultValue = null },
                        ),
                    ) { e ->
                        val engine = Engine.of(e.arguments?.getString("engine")) ?: Engine.BYEDPI
                        val profile = e.arguments?.getString("net") ?: "wifi"
                        PresetsScreen(vm, engine, profile, e.arguments?.getString("service")) { nav.popBackStack() }
                    }
                    composable("history") { HistoryScreen(vm, nav) { nav.popBackStack() } }
                    composable(
                        "history/{id}",
                        arguments = listOf(navArgument("id") { type = NavType.StringType }),
                    ) { e ->
                        HistoryRunScreen(vm, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() }
                    }
                }
            }

            if (topLevel) {
                // Google Photos style: content scrolls behind a soft scrim, and the bar floats on
                // top instead of sitting in a solid strip.
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(120.dp)
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                0.6f to MaterialTheme.colorScheme.background.copy(alpha = 0.82f),
                                1f to MaterialTheme.colorScheme.background,
                            ),
                        ),
                )
                NavigationPill(
                    route = route,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
                    onSelect = { nav.switchTab(it) },
                )
            }
        }
    }
    SettingsRecoveryDialog(vm)
}

@Composable
private fun NavigationPill(route: String?, modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            tabs.forEach { tab ->
                val selected = route == tab.route
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { if (!selected) onSelect(tab.route) }
                        .background(
                            if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
                        )
                        .padding(horizontal = if (selected) 15.dp else 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        tab.icon,
                        contentDescription = stringResource(tab.label),
                        modifier = Modifier.size(22.dp),
                        tint = if (selected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    AnimatedVisibility(
                        visible = selected,
                        enter = expandHorizontally() + fadeIn(),
                        exit = shrinkHorizontally() + fadeOut(),
                    ) {
                        Text(
                            stringResource(tab.label),
                            modifier = Modifier.padding(start = 7.dp),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                        )
                    }
                }
            }
        }
    }
}

fun NavHostController.switchTab(route: String) {
    navigate(route) {
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

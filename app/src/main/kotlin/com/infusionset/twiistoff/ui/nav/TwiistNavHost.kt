package com.infusionset.twiistoff.ui.nav

import android.bluetooth.BluetoothDevice
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.ble.LinkState
import com.infusionset.twiistoff.pump.PumpSettings
import com.infusionset.twiistoff.pump.RecoveryWizards
import com.infusionset.twiistoff.ui.pages.RecoveryHubScreen
import com.infusionset.twiistoff.ui.pages.RecoveryWizardScreen
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import com.infusionset.twiistoff.ui.ExportActions
import com.infusionset.twiistoff.ui.HistoryScreen
import com.infusionset.twiistoff.ui.PatternEditorScreen
import com.infusionset.twiistoff.ui.SettingsScreen
import com.infusionset.twiistoff.ui.components.ActivityLine
import com.infusionset.twiistoff.ui.components.BannerStack
import com.infusionset.twiistoff.ui.components.FailureAlert
import com.infusionset.twiistoff.ui.components.BenchStrip
import com.infusionset.twiistoff.ui.pages.AdjustScreen
import com.infusionset.twiistoff.ui.pages.BenchScreen
import com.infusionset.twiistoff.ui.pages.ConnectScreen
import com.infusionset.twiistoff.ui.pages.DeliverScreen
import com.infusionset.twiistoff.ui.pages.MenuScreen
import com.infusionset.twiistoff.ui.pages.MonitorScreen
import com.infusionset.twiistoff.ui.pages.PumpMenuScreen
import com.infusionset.twiistoff.ui.pages.SetUpScreen
import com.infusionset.twiistoff.ui.pages.FirstRunPermissionsPrompt
import com.infusionset.twiistoff.ui.pages.PermissionsScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/**
 * The app's single Navigation-Compose host. Replaces the old hand-rolled Int tab index + nullable
 * target-string scheme: typed routes, a real back stack, bottom-nav tabs that preserve and restore
 * their state, and detail/wizard screens pushed with a back arrow.
 *
 * The persistent BENCH-ONLY strip, the cross-screen [BannerStack] (where the sacred stops live), the
 * command [ActivityLine] under the bottom buttons and the [FailureAlert] are rendered once here, so they
 * appear on every screen.
 */
@Composable
fun TwiistNavHost(vm: MainViewModel, export: ExportActions) {
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    val onTab = Routes.BOTTOM_TABS.any { it.route == currentRoute }

    // After a pairing (or any arm) the pump may have no settings and no prime: pairing mode clears both.
    // Hand straight from Connect into the cassette set-up wizard once the first status shows that.
    val pump by vm.pumpState.collectAsState()
    val handedOff = remember { mutableStateOf(false) }
    // The same test the automatic reconnect reports (a reconnect at start-up lands here on Connect).
    val needsSetUp = com.infusionset.twiistoff.pump.AutoReconnect.needsSetUp(pump)
    LaunchedEffect(pump.armed, needsSetUp, currentRoute) {
        if (!pump.armed) handedOff.value = false
        if (needsSetUp && !handedOff.value && currentRoute == Routes.CONNECT) {
            handedOff.value = true
            navController.navigate(Routes.SETUP)
        }
    }

    // Permissions change in system settings while the app is away: read them again on every return.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshPermissions() }
    // The first start asks once for what is missing (Connect keeps a card until all are allowed).
    FirstRunPermissionsPrompt(vm) { route -> navController.navigate(route) }

    Scaffold(
        topBar = {
            Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                BenchStrip()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!onTab && currentRoute != null) {
                        TextButton(onClick = { navController.popBackStack() }) { Text("← Back") }
                    }
                    ConnectionSummary(vm, Modifier.weight(1f))
                }
            }
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth()) {
                // The activity line below takes the system navigation-bar inset instead of the bar.
                NavigationBar(windowInsets = WindowInsets(0, 0, 0, 0)) {
                    Routes.BOTTOM_TABS.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Text(tab.glyph, fontWeight = FontWeight.Bold) },
                            label = { Text(tab.label) },
                        )
                    }
                }
                // What is being sent to the pump right now (UI and REST alike), then the last result.
                ActivityLine(vm)
            }
        },
    ) { pad ->
        // Why the last command failed, in plain words, on whatever page is open.
        FailureAlert(vm)
        Column(Modifier.padding(pad).fillMaxSize()) {
            // Sacred stops / alarms, reachable from every screen.
            Box(Modifier.padding(horizontal = 12.dp)) { BannerStack(vm) { route -> navController.navigate(route) } }
            NavHost(navController = navController, startDestination = Routes.CONNECT, modifier = Modifier.fillMaxSize()) {
                composable(Routes.CONNECT) { ConnectScreen(vm) { route -> navController.navigate(route) } }
                composable(Routes.MONITOR) { MonitorScreen(vm) }
                composable(Routes.DELIVER) { DeliverScreen(vm) }
                composable(Routes.ADJUST) { AdjustScreen(vm) }
                composable(Routes.MENU) { MenuScreen(vm, export) { route -> navController.navigate(route) } }
                composable(Routes.SETUP) { SetUpScreen(vm) { route -> navController.navigate(route) } }
                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        vm,
                        onEditPattern = { p -> navController.navigate(Routes.pattern(p.name)) },
                        onNavigate = { route -> navController.navigate(route) },
                    )
                }
                composable(Routes.PUMP_MENU) { PumpMenuScreen(vm) { route -> navController.navigate(route) } }
                composable(Routes.HISTORY) { HistoryScreen(vm) }
                composable(Routes.ADVANCED) { BenchScreen(vm, export) }
                composable(Routes.PERMISSIONS) { PermissionsScreen(vm) }
                composable(Routes.RECOVERY) { RecoveryHubScreen(vm) { route -> navController.navigate(route) } }
                composable(
                    Routes.RECOVERY_WIZARD,
                    arguments = listOf(navArgument(Routes.RECOVERY_ARG) { type = NavType.StringType }),
                ) { entry ->
                    val kind = entry.arguments?.getString(Routes.RECOVERY_ARG)
                        ?.let { runCatching { RecoveryWizards.Kind.valueOf(it) }.getOrNull() }
                        ?: RecoveryWizards.Kind.CONFIGURE
                    RecoveryWizardScreen(vm, kind) { route -> navController.navigate(route) }
                }
                composable(
                    Routes.PATTERN,
                    arguments = listOf(navArgument(Routes.PATTERN_ARG) { type = NavType.StringType }),
                ) { entry ->
                    val pattern = entry.arguments?.getString(Routes.PATTERN_ARG)
                        ?.let { runCatching { PumpSettings.Pattern.valueOf(it) }.getOrNull() }
                        ?: PumpSettings.Pattern.BASAL
                    PatternEditorScreen(vm, pattern, onBack = { navController.popBackStack() })
                }
            }
        }
    }
}

@Composable
private fun ConnectionSummary(vm: MainViewModel, modifier: Modifier = Modifier) {
    val status by vm.status.collectAsState()
    val bond by vm.bondState.collectAsState()
    val pump by vm.pumpState.collectAsState()
    val dot = when {
        status.state == LinkState.CONNECTED && pump.armed -> Color(0xFF1B5E20)
        status.state == LinkState.CONNECTED -> Color(0xFFF9A825)
        else -> MaterialTheme.colorScheme.outline
    }
    val label = buildString {
        if (status.state == LinkState.DISCONNECTED) {
            append("Not connected")
        } else {
            append(status.name ?: status.address ?: "device")
            append(" · ").append(status.state.name.lowercase())
            if (bond == BluetoothDevice.BOND_BONDED) append(" · bonded")
            if (pump.armed) append(" · armed")
        }
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).background(dot, CircleShape))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

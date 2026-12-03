package com.applehat.twiistoff.ui.nav

import android.bluetooth.BluetoothDevice
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.ble.LinkState
import com.applehat.twiistoff.pump.SettingsStore
import com.applehat.twiistoff.ui.ExportActions
import com.applehat.twiistoff.ui.HistoryScreen
import com.applehat.twiistoff.ui.PatternEditorScreen
import com.applehat.twiistoff.ui.SettingsScreen
import com.applehat.twiistoff.ui.components.BannerStack
import com.applehat.twiistoff.ui.components.BenchStrip
import com.applehat.twiistoff.ui.pages.AdjustScreen
import com.applehat.twiistoff.ui.pages.BenchScreen
import com.applehat.twiistoff.ui.pages.ConnectScreen
import com.applehat.twiistoff.ui.pages.DeliverScreen
import com.applehat.twiistoff.ui.pages.MenuScreen
import com.applehat.twiistoff.ui.pages.MonitorScreen
import com.applehat.twiistoff.ui.pages.PumpMenuScreen
import com.applehat.twiistoff.ui.pages.SetUpScreen

/**
 * The app's single Navigation-Compose host. Replaces the old hand-rolled Int tab index + nullable
 * target-string scheme: typed routes, a real back stack, bottom-nav tabs that preserve and restore
 * their state, and detail/wizard screens pushed with a back arrow.
 *
 * The persistent BENCH-ONLY strip and the cross-screen [BannerStack] (where the sacred stops live) are
 * rendered once here, so they appear on every screen.
 */
@Composable
fun TwiistNavHost(vm: MainViewModel, export: ExportActions) {
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    val onTab = Routes.BOTTOM_TABS.any { it.route == currentRoute }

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
            NavigationBar {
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
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            // Sacred stops / alarms, reachable from every screen.
            Box(Modifier.padding(horizontal = 12.dp)) { BannerStack(vm) }
            NavHost(navController = navController, startDestination = Routes.CONNECT, modifier = Modifier.fillMaxSize()) {
                composable(Routes.CONNECT) { ConnectScreen(vm) }
                composable(Routes.MONITOR) { MonitorScreen(vm) }
                composable(Routes.DELIVER) { DeliverScreen(vm) }
                composable(Routes.ADJUST) { AdjustScreen(vm) }
                composable(Routes.MENU) { MenuScreen(vm, export) { route -> navController.navigate(route) } }
                composable(Routes.SETUP) { SetUpScreen(vm) { route -> navController.navigate(route) } }
                composable(Routes.SETTINGS) {
                    SettingsScreen(vm, onEditPattern = { kind -> navController.navigate(Routes.pattern(kind.name)) })
                }
                composable(Routes.PUMP_MENU) { PumpMenuScreen(vm) { route -> navController.navigate(route) } }
                composable(Routes.HISTORY) { HistoryScreen(vm) }
                composable(Routes.ADVANCED) { BenchScreen(vm, export) }
                composable(
                    Routes.PATTERN,
                    arguments = listOf(navArgument(Routes.PATTERN_ARG) { type = NavType.StringType }),
                ) { entry ->
                    val kind = entry.arguments?.getString(Routes.PATTERN_ARG)
                        ?.let { runCatching { SettingsStore.PatternKind.valueOf(it) }.getOrNull() }
                        ?: SettingsStore.PatternKind.Basal
                    PatternEditorScreen(vm, kind, onBack = { navController.popBackStack() })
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

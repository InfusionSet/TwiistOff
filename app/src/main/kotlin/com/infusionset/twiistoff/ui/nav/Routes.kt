package com.infusionset.twiistoff.ui.nav

/**
 * Typed-ish route table for the Navigation-Compose back stack. Routes are string constants (no
 * kotlinx-serialization dependency added); parameterised routes expose a builder + an arg key so
 * callers never hand-concatenate paths.
 *
 * Replaces the old hand-rolled Int tab index + nullable-string target scheme in TwiistOffRoot.
 */
object Routes {
    // Bottom-nav destinations (state preserved/restored across tab switches).
    const val CONNECT = "connect"
    const val MONITOR = "monitor"
    const val DELIVER = "deliver"
    const val ADJUST = "adjust"
    const val MENU = "menu"

    // Pushed destinations (back arrow).
    const val SETUP = "setup"
    const val SETTINGS = "settings"
    const val PUMP_MENU = "pump_menu"
    const val HISTORY = "history"
    const val ADVANCED = "advanced"
    const val PERMISSIONS = "permissions"

    // Set-up and recovery wizards.
    const val RECOVERY = "recovery"
    const val RECOVERY_ARG = "kind"
    const val RECOVERY_WIZARD = "recovery/{$RECOVERY_ARG}"
    fun recovery(kind: String) = "recovery/$kind"

    // Parameterised: the 48-slot pattern editor.
    const val PATTERN_ARG = "kind"
    const val PATTERN = "pattern/{$PATTERN_ARG}"
    fun pattern(kind: String) = "pattern/$kind"

    /** The bottom-navigation tabs, in order. */
    val BOTTOM_TABS: List<Tab> = listOf(
        Tab(CONNECT, "Connect", "C"),
        Tab(MONITOR, "Monitor", "M"),
        Tab(DELIVER, "Deliver", "D"),
        Tab(ADJUST, "Adjust", "A"),
        Tab(MENU, "Menu", "≡"),
    )

    data class Tab(val route: String, val label: String, val glyph: String)
}

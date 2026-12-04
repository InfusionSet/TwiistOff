package io.github.infusionset.twiistoff.analytics

/** Analytics are intentionally a no-op. TwiistOff collects and transmits nothing. */
interface Analytics {
    fun event(name: String, params: Map<String, String> = emptyMap())
}

object NoOpAnalytics : Analytics {
    override fun event(name: String, params: Map<String, String>) = Unit
}

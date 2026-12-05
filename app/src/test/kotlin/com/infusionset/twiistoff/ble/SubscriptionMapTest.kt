package com.infusionset.twiistoff.ble

import io.reactivex.rxjava3.disposables.Disposable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class SubscriptionMapTest {
    /** A subscription whose dispose() removes another entry, as a notify error handler does on disconnect. */
    private class RemovingSub(val map: MutableMap<String, Disposable>, val removes: String) : Disposable {
        var disposed = false
        override fun dispose() { disposed = true; map.remove(removes) }
        override fun isDisposed() = disposed
    }

    @Test
    fun `disposing every subscription survives handlers that edit the map`() {
        for (map in listOf<MutableMap<String, Disposable>>(HashMap(), ConcurrentHashMap())) {
            val subs = (0 until 6).map { i -> "k$i" to RemovingSub(map, "k${(i + 1) % 6}") }
            subs.forEach { (k, s) -> map[k] = s }
            disposeAll(map)
            assertTrue(map.isEmpty())
            assertEquals(6, subs.count { it.second.disposed })
        }
    }
}

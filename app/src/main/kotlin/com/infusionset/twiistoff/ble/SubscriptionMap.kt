package com.infusionset.twiistoff.ble

import io.reactivex.rxjava3.disposables.Disposable

/**
 * Empty [map] and dispose every subscription it held.
 *
 * Disposing a notification subscription during a disconnect fires its error handler, which removes its own
 * entry from the map, possibly on another thread. Iterating the live map then threw
 * `ConcurrentModificationException` (bench, 2026-12-04: `POST /disconnect` dropped the link but left the app
 * reporting CONNECTED). So take a snapshot, clear the map, then dispose the snapshot.
 */
internal fun disposeAll(map: MutableMap<String, Disposable>) {
    val subs = map.values.toList()
    map.clear()
    subs.forEach { it.dispose() }
}

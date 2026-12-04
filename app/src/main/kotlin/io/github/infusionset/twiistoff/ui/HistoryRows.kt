package io.github.infusionset.twiistoff.ui

import io.github.infusionset.twiistoff.protocol.EventTypes

/** One row of the History list: a single record, or a run of consecutive 10-minute snapshots. */
sealed class HistoryRow<T> {
    data class Single<T>(val item: T) : HistoryRow<T>()

    /** Consecutive `0x0096` snapshots, newest first; shown as one collapsible row. */
    data class Snapshots<T>(val items: List<T>) : HistoryRow<T>()
}

/**
 * Collapse every run of consecutive `0x0096` snapshots into one [HistoryRow.Snapshots] row, so the
 * snapshots stay visible (they carry the reservoir) without flooding the list (one every 10 min).
 */
fun <T> collapseSnapshots(items: List<T>, type: (T) -> Int): List<HistoryRow<T>> {
    val out = ArrayList<HistoryRow<T>>()
    var run = ArrayList<T>()
    fun flush() {
        if (run.isNotEmpty()) {
            out += HistoryRow.Snapshots(run)
            run = ArrayList()
        }
    }
    for (item in items) {
        if (EventTypes.isSnapshot(type(item))) {
            run += item
        } else {
            flush()
            out += HistoryRow.Single(item)
        }
    }
    flush()
    return out
}

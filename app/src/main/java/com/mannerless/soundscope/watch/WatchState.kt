package com.mannerless.soundscope.watch

import kotlinx.coroutines.flow.MutableStateFlow

data class WatchEvent(
    val timestampMs: Long,
    val label: String?,
    val confidence: Double?,
    val distanceVerdict: String?,
    val distanceScore: Double?,
    val start: Double,
    val end: Double,
    val bandHz: Pair<Double, Double>,
)

/** Observable state the UI (task 8) reads to reflect what the watch service
 * is doing, without binding to the service directly. Session-lifetime only -
 * durable history lives in the JSONL event log, not here. */
object WatchState {
    val isRunning = MutableStateFlow(false)
    val latestLevelDbfs = MutableStateFlow(Double.NEGATIVE_INFINITY)
    val recentEvents = MutableStateFlow<List<WatchEvent>>(emptyList())
    val errorMessage = MutableStateFlow<String?>(null)

    private const val MAX_RECENT = 100

    fun pushEvents(events: List<WatchEvent>) {
        recentEvents.value = (events + recentEvents.value).take(MAX_RECENT)
    }

    fun reset() {
        isRunning.value = false
        latestLevelDbfs.value = Double.NEGATIVE_INFINITY
        errorMessage.value = null
    }
}

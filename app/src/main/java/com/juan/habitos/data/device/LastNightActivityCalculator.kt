package com.juan.habitos.data.device

import android.app.usage.UsageEvents
import com.juan.habitos.domain.model.UsageMetricStatus
import java.time.Instant

data class LastNightActivityResult(
    val timestamp: Instant?,
    val status: UsageMetricStatus,
)

object LastNightActivityCalculator {
    fun calculate(
        events: List<RawUsageEvent>,
        nightIntervals: List<Pair<Instant, Instant>>,
    ): LastNightActivityResult {
        if (nightIntervals.isEmpty()) return unavailable()
        // This is the last observed activity event, not an inferred session end.
        // An open session or an unobserved closure must not erase an actual event.
        val latest = events.asSequence()
            .filter { !it.packageName.isNullOrBlank() }
            .filter { it.eventType in ACTIVITY_EVENT_TYPES }
            .filter { event ->
                val timestamp = Instant.ofEpochMilli(event.timestamp)
                nightIntervals.any { (start, end) -> timestamp >= start && timestamp < end }
            }
            .maxByOrNull(RawUsageEvent::timestamp)
            ?: return unavailable()
        return LastNightActivityResult(Instant.ofEpochMilli(latest.timestamp), UsageMetricStatus.MEASURED)
    }

    private fun unavailable() = LastNightActivityResult(null, UsageMetricStatus.UNAVAILABLE)

    private val ACTIVITY_EVENT_TYPES = setOf(
        UsageEvents.Event.ACTIVITY_RESUMED,
        UsageEvents.Event.ACTIVITY_PAUSED,
        UsageEvents.Event.ACTIVITY_STOPPED,
    )
}

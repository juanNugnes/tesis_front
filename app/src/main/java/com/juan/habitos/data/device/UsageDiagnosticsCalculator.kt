package com.juan.habitos.data.device

import android.app.usage.UsageEvents
import com.juan.habitos.domain.model.UsageMetricStatus

object UsageDiagnosticsCalculator {
    fun analyzeSessions(events: List<RawUsageEvent>): DeviceSessionAnalysis {
        val result = mutableListOf<DetectedSession>()
        val incomplete = mutableListOf<IncompleteDeviceSession>()
        var sessionStart: Long? = null
        events.sortedBy { it.timestamp }.forEach { event ->
            when (event.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> if (sessionStart == null) sessionStart = event.timestamp
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> if (sessionStart != null) {
                    val start = sessionStart!!
                    if (event.timestamp >= start) result += DetectedSession(start, event.timestamp)
                    sessionStart = null
                } else incomplete += IncompleteDeviceSession(null, event.timestamp)
            }
        }
        sessionStart?.let { incomplete += IncompleteDeviceSession(it, null) }
        return DeviceSessionAnalysis(result, incomplete)
    }

    /**
     * Reconstructs only the portion of complete interactive sessions that overlaps the requested
     * interval. Events before [intervalStart] may be supplied as look-back context. An open or
     * unmatched edge is reported as incomplete and is never synthetically closed at intervalEnd.
     */
    fun analyzeSessions(
        events: List<RawUsageEvent>,
        intervalStart: Long,
        intervalEnd: Long,
    ): DeviceSessionAnalysis {
        if (intervalEnd <= intervalStart) return DeviceSessionAnalysis(emptyList(), emptyList())
        val completed = mutableListOf<DetectedSession>()
        val incomplete = mutableListOf<IncompleteDeviceSession>()
        var interactiveSince: Long? = null
        events.asSequence().filter { it.timestamp <= intervalEnd }.sortedBy { it.timestamp }.forEach { event ->
            when (event.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> if (interactiveSince == null) {
                    interactiveSince = event.timestamp
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    val start = interactiveSince
                    if (start != null) {
                        val clippedStart = maxOf(start, intervalStart)
                        val clippedEnd = minOf(event.timestamp, intervalEnd)
                        if (clippedEnd > clippedStart) completed += DetectedSession(clippedStart, clippedEnd)
                        interactiveSince = null
                    } else if (event.timestamp in intervalStart..intervalEnd) {
                        incomplete += IncompleteDeviceSession(null, event.timestamp)
                    }
                }
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    val start = interactiveSince
                    if (start != null) {
                        val clippedStart = maxOf(start, intervalStart)
                        val clippedEnd = minOf(event.timestamp, intervalEnd)
                        if (clippedEnd > clippedStart) completed += DetectedSession(clippedStart, clippedEnd)
                    }
                    interactiveSince = null
                }
                UsageEvents.Event.DEVICE_STARTUP -> {
                    interactiveSince?.let { start ->
                        if (event.timestamp > intervalStart) {
                            incomplete += IncompleteDeviceSession(maxOf(start, intervalStart), event.timestamp)
                        }
                    }
                    interactiveSince = null
                }
            }
        }
        interactiveSince?.let { start ->
            if (start < intervalEnd) incomplete += IncompleteDeviceSession(maxOf(start, intervalStart), null)
        }
        return DeviceSessionAnalysis(completed, incomplete)
    }

    fun sessions(events: List<RawUsageEvent>): List<DetectedSession> = analyzeSessions(events).completed

    fun unlockCount(events: List<RawUsageEvent>): Int? {
        val count = unlockTimestamps(events).size
        return count.takeIf { it > 0 }
    }

    fun unlockTimestamps(events: List<RawUsageEvent>): List<Long> = events.filter { it.eventType == UsageEvents.Event.KEYGUARD_HIDDEN }.map { it.timestamp }.sorted()

    fun reconstructAppUsage(events: List<RawUsageEvent>, intervalEnd: Long): List<ReconstructedAppUsage> =
        reconstructAppUsage(events, Long.MIN_VALUE, intervalEnd).applications

    /**
     * Reconstructs one foreground application at a time. A RESUMED transition closes the previous
     * foreground application, which prevents overlapping foreground durations when Android omits a
     * PAUSED event. Only verified, closed intervals are measured.
     */
    fun reconstructAppUsage(
        events: List<RawUsageEvent>,
        intervalStart: Long,
        intervalEnd: Long,
    ): AppUsageReconstruction {
        if (intervalEnd <= intervalStart) return AppUsageReconstruction(emptyList(), UsageMetricStatus.UNAVAILABLE)
        val intervals = mutableMapOf<String, MutableList<AppForegroundInterval>>()
        var activePackage: String? = null
        var activeComponent: String? = null
        var measuredStart: Long? = null
        var screenInteractive: Boolean? = null
        var lifecycleEvidence = false
        var incomplete = false

        fun close(at: Long) {
            val packageName = activePackage
            val start = measuredStart
            if (packageName != null && start != null) {
                val clippedStart = maxOf(start, intervalStart)
                val clippedEnd = minOf(at, intervalEnd)
                if (clippedEnd > clippedStart) {
                    intervals.getOrPut(packageName) { mutableListOf() } += AppForegroundInterval(clippedStart, clippedEnd)
                }
            }
            measuredStart = null
        }

        events.asSequence().filter { it.timestamp <= intervalEnd }.sortedBy { it.timestamp }.forEach { event ->
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    val packageName = event.packageName ?: return@forEach
                    val component = componentKey(event)
                    if (event.timestamp >= intervalStart) lifecycleEvidence = true
                    if (activeComponent != component) {
                        close(event.timestamp)
                        activePackage = packageName
                        activeComponent = component
                        measuredStart = event.timestamp.takeIf { screenInteractive != false }
                    } else if (measuredStart == null && screenInteractive != false) {
                        measuredStart = event.timestamp
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val packageName = event.packageName ?: return@forEach
                    if (event.timestamp >= intervalStart) lifecycleEvidence = true
                    if (activeComponent == componentKey(event)) {
                        close(event.timestamp)
                        activePackage = null
                        activeComponent = null
                    } else if (activePackage == null && event.timestamp >= intervalStart) {
                        incomplete = true
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    close(event.timestamp)
                    screenInteractive = false
                }
                UsageEvents.Event.SCREEN_INTERACTIVE -> {
                    screenInteractive = true
                    if (activePackage != null && measuredStart == null) measuredStart = event.timestamp
                }
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    close(event.timestamp)
                    activePackage = null
                    activeComponent = null
                    screenInteractive = false
                }
                UsageEvents.Event.DEVICE_STARTUP -> {
                    if (measuredStart != null && event.timestamp > intervalStart) incomplete = true
                    activePackage = null
                    activeComponent = null
                    measuredStart = null
                    screenInteractive = null
                }
            }
        }
        if (measuredStart != null && measuredStart!! < intervalEnd) incomplete = true
        val applications = intervals.map { (packageName, values) ->
            ReconstructedAppUsage(packageName, values)
        }.sortedByDescending { it.totalMillis }
        val status = when {
            incomplete -> UsageMetricStatus.INCOMPLETE
            applications.isNotEmpty() -> UsageMetricStatus.MEASURED
            lifecycleEvidence -> UsageMetricStatus.MEASURED
            else -> UsageMetricStatus.UNAVAILABLE
        }
        return AppUsageReconstruction(applications, status)
    }

    private fun componentKey(event: RawUsageEvent): String =
        "${event.packageName}/${event.className.orEmpty()}"

    fun foregroundFromEvents(events: List<RawUsageEvent>, intervalEnd: Long): Long? {
        val reconstructed = reconstructAppUsage(events, intervalEnd)
        return reconstructed.sumOf { it.totalMillis }.takeIf { reconstructed.isNotEmpty() }
    }

    fun foregroundMillisWithin(
        applications: List<ReconstructedAppUsage>,
        intervals: List<Pair<Long, Long>>,
    ): Long = applications.sumOf { app ->
        app.intervals.sumOf { foreground ->
            intervals.sumOf { (start, end) ->
                (minOf(foreground.endMillis, end) - maxOf(foreground.startMillis, start)).coerceAtLeast(0L)
            }
        }
    }

    fun summary(apps: List<AppUsageDiagnostic>, events: List<RawUsageEvent>, intervalEnd: Long): UsageDiagnosticSummary {
        val sessions = sessions(events)
        return UsageDiagnosticSummary(
            totalForegroundMillis = apps.sumOf { it.foregroundMillis },
            eventForegroundMillis = foregroundFromEvents(events, intervalEnd),
            appCount = apps.size,
            unlockCount = unlockCount(events),
            sessionCount = sessions.size.takeIf { it > 0 },
            averageSessionMillis = sessions.takeIf { it.isNotEmpty() }?.map { it.durationMillis }?.average()?.toLong(),
            maxSessionMillis = sessions.maxOfOrNull { it.durationMillis },
            eventCount = events.size,
        )
    }
}

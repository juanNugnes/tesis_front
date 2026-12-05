package com.juan.habitos.data.device

import android.app.usage.UsageEvents
import com.juan.habitos.domain.model.UsageMetricStatus
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class UsageDiagnosticsCalculatorTest {
    private fun event(time: Long, type: Int, packageName: String? = null, className: String? = null) = RawUsageEvent(time, packageName, type, "test", className)

    @Test fun `one complete screen pair creates one session`() {
        val sessions = UsageDiagnosticsCalculator.sessions(listOf(event(1_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(6_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE)))
        assertEquals(listOf(DetectedSession(1_000, 6_000)), sessions)
    }

    @Test fun `multiple pairs create multiple sessions`() {
        val sessions = UsageDiagnosticsCalculator.sessions(listOf(event(1_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(6_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE), event(10_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(20_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE)))
        assertEquals(2, sessions.size)
    }

    @Test fun `initial closing event without opening is ignored`() {
        val sessions = UsageDiagnosticsCalculator.sessions(listOf(event(1_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE), event(2_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(4_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE)))
        assertEquals(listOf(DetectedSession(2_000, 4_000)), sessions)
    }

    @Test fun `final opening event without closing is ignored`() {
        assertTrue(UsageDiagnosticsCalculator.sessions(listOf(event(1_000, UsageEvents.Event.SCREEN_INTERACTIVE))).isEmpty())
    }

    @Test fun `incomplete sessions are reported separately`() {
        val analysis = UsageDiagnosticsCalculator.analyzeSessions(listOf(event(1_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE), event(2_000, UsageEvents.Event.SCREEN_INTERACTIVE)))
        assertTrue(analysis.completed.isEmpty()); assertEquals(listOf(IncompleteDeviceSession(null, 1_000), IncompleteDeviceSession(2_000, null)), analysis.incomplete)
    }

    @Test fun `duplicate screen events do not duplicate sessions`() {
        val sessions = UsageDiagnosticsCalculator.sessions(listOf(event(1_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(2_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(5_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE), event(6_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE)))
        assertEquals(listOf(DetectedSession(1_000, 5_000)), sessions)
    }

    @Test fun `summary calculates average and maximum session`() {
        val events = listOf(event(0, UsageEvents.Event.SCREEN_INTERACTIVE), event(10_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE), event(20_000, UsageEvents.Event.SCREEN_INTERACTIVE), event(50_000, UsageEvents.Event.SCREEN_NON_INTERACTIVE))
        val summary = UsageDiagnosticsCalculator.summary(emptyList(), events, 50_000)
        assertEquals(2, summary.sessionCount); assertEquals(20_000L, summary.averageSessionMillis); assertEquals(30_000L, summary.maxSessionMillis)
    }

    @Test fun `unlock count is available only when keyguard hidden exists`() {
        assertNull(UsageDiagnosticsCalculator.unlockCount(emptyList()))
        assertEquals(2, UsageDiagnosticsCalculator.unlockCount(listOf(event(1, UsageEvents.Event.KEYGUARD_HIDDEN), event(2, UsageEvents.Event.KEYGUARD_HIDDEN))))
    }

    @Test fun `empty input exposes unavailable experimental metrics`() {
        val summary = UsageDiagnosticsCalculator.summary(emptyList(), emptyList(), 1_000)
        assertEquals(0, summary.totalForegroundMillis); assertEquals(0, summary.appCount); assertNull(summary.unlockCount); assertNull(summary.sessionCount); assertNull(summary.averageSessionMillis); assertNull(summary.maxSessionMillis)
    }

    @Test fun `multiple app openings create separate intervals and correct total`() {
        val events = listOf(event(1_000, UsageEvents.Event.ACTIVITY_RESUMED, "spotify"), event(4_000, UsageEvents.Event.ACTIVITY_PAUSED, "spotify"), event(10_000, UsageEvents.Event.ACTIVITY_RESUMED, "spotify"), event(15_000, UsageEvents.Event.ACTIVITY_STOPPED, "spotify"))
        val usage = UsageDiagnosticsCalculator.reconstructAppUsage(events, 20_000).single()
        assertEquals(listOf(AppForegroundInterval(1_000, 4_000), AppForegroundInterval(10_000, 15_000)), usage.intervals); assertEquals(8_000L, usage.totalMillis)
    }

    @Test fun `duplicate activity events do not duplicate foreground time`() {
        val events = listOf(event(1_000, UsageEvents.Event.ACTIVITY_RESUMED, "app"), event(2_000, UsageEvents.Event.ACTIVITY_RESUMED, "app"), event(6_000, UsageEvents.Event.ACTIVITY_PAUSED, "app"), event(7_000, UsageEvents.Event.ACTIVITY_STOPPED, "app"))
        val usage = UsageDiagnosticsCalculator.reconstructAppUsage(events, 10_000).single()
        assertEquals(listOf(AppForegroundInterval(1_000, 6_000)), usage.intervals); assertEquals(5_000L, usage.totalMillis)
    }

    @Test fun `partial interval clips a verified app session at its start boundary`() {
        val result = UsageDiagnosticsCalculator.reconstructAppUsage(
            listOf(event(900, UsageEvents.Event.ACTIVITY_RESUMED, "app"), event(1_800, UsageEvents.Event.ACTIVITY_PAUSED, "app")),
            1_000,
            2_000,
        )

        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(listOf(AppForegroundInterval(1_000, 1_800)), result.applications.single().intervals)
    }

    @Test fun `application session crossing midnight is clipped to requested local day`() {
        val midnight = Instant.parse("2026-12-02T03:00:00Z").toEpochMilli()
        val result = UsageDiagnosticsCalculator.reconstructAppUsage(
            listOf(
                event(midnight - 5 * 60_000, UsageEvents.Event.ACTIVITY_RESUMED, "app"),
                event(midnight + 5 * 60_000, UsageEvents.Event.ACTIVITY_PAUSED, "app"),
            ),
            midnight,
            midnight + 60 * 60_000,
        )

        assertEquals(5 * 60_000L, result.applications.single().totalMillis)
        assertEquals(AppForegroundInterval(midnight, midnight + 5 * 60_000), result.applications.single().intervals.single())
    }

    @Test fun `foreground transition closes previous app without overlapping durations`() {
        val result = UsageDiagnosticsCalculator.reconstructAppUsage(
            listOf(
                event(1_000, UsageEvents.Event.ACTIVITY_RESUMED, "one"),
                event(4_000, UsageEvents.Event.ACTIVITY_RESUMED, "two"),
                event(7_000, UsageEvents.Event.ACTIVITY_PAUSED, "two"),
            ),
            0,
            10_000,
        )

        assertEquals(6_000L, result.applications.sumOf(ReconstructedAppUsage::totalMillis))
        assertEquals(AppForegroundInterval(1_000, 4_000), result.applications.first { it.packageName == "one" }.intervals.single())
        assertEquals(AppForegroundInterval(4_000, 7_000), result.applications.first { it.packageName == "two" }.intervals.single())
    }

    @Test fun `activity transition inside one package follows components without ending foreground early`() {
        val result = UsageDiagnosticsCalculator.reconstructAppUsage(
            listOf(
                event(1_000, UsageEvents.Event.ACTIVITY_RESUMED, "browser", "FirstRun"),
                event(2_000, UsageEvents.Event.ACTIVITY_RESUMED, "browser", "Tabbed"),
                event(2_100, UsageEvents.Event.ACTIVITY_PAUSED, "browser", "FirstRun"),
                event(7_000, UsageEvents.Event.ACTIVITY_PAUSED, "browser", "Tabbed"),
            ),
            0,
            10_000,
        )

        assertEquals(6_000L, result.applications.single().totalMillis)
        assertEquals(
            listOf(AppForegroundInterval(1_000, 2_000), AppForegroundInterval(2_000, 7_000)),
            result.applications.single().intervals,
        )
    }

    @Test fun `open application is incomplete and is not closed at query end`() {
        val result = UsageDiagnosticsCalculator.reconstructAppUsage(
            listOf(event(1_000, UsageEvents.Event.ACTIVITY_RESUMED, "app")),
            0,
            10_000,
        )

        assertEquals(UsageMetricStatus.INCOMPLETE, result.status)
        assertTrue(result.applications.isEmpty())
    }

    @Test fun `absence of lifecycle events is unavailable instead of measured zero`() {
        val result = UsageDiagnosticsCalculator.reconstructAppUsage(emptyList(), 0, 10_000)
        assertEquals(UsageMetricStatus.UNAVAILABLE, result.status)
        assertTrue(result.applications.isEmpty())
    }

    @Test fun `session crossing interval start is clipped using lookback context`() {
        val analysis = UsageDiagnosticsCalculator.analyzeSessions(
            listOf(event(900, UsageEvents.Event.SCREEN_INTERACTIVE), event(1_500, UsageEvents.Event.SCREEN_NON_INTERACTIVE)),
            1_000,
            2_000,
        )
        assertEquals(listOf(DetectedSession(1_000, 1_500)), analysis.completed)
        assertTrue(analysis.incomplete.isEmpty())
    }

    @Test fun `nighttime calculation includes only interval intersection`() {
        val applications = listOf(ReconstructedAppUsage("app", listOf(
            AppForegroundInterval(1_000, 2_000),
            AppForegroundInterval(8_000, 12_000),
        )))
        assertEquals(2_000L, UsageDiagnosticsCalculator.foregroundMillisWithin(applications, listOf(10_000L to 20_000L)))
    }

    @Test fun `startup without preceding shutdown marks open evidence incomplete`() {
        val events = listOf(
            event(1_000, UsageEvents.Event.SCREEN_INTERACTIVE),
            event(2_000, UsageEvents.Event.ACTIVITY_RESUMED, "app"),
            event(4_000, UsageEvents.Event.DEVICE_STARTUP),
        )

        val sessions = UsageDiagnosticsCalculator.analyzeSessions(events, 0, 10_000)
        val applications = UsageDiagnosticsCalculator.reconstructAppUsage(events, 0, 10_000)

        assertTrue(sessions.completed.isEmpty())
        assertEquals(1, sessions.incomplete.size)
        assertEquals(UsageMetricStatus.INCOMPLETE, applications.status)
        assertTrue(applications.applications.isEmpty())
    }
}

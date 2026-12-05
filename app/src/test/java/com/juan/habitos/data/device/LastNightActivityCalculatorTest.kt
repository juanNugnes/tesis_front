package com.juan.habitos.data.device

import android.app.usage.UsageEvents
import com.juan.habitos.domain.model.UsageMetricStatus
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastNightActivityCalculatorTest {
    private val interval = Instant.parse("2026-10-17T01:00:00Z") to Instant.parse("2026-10-17T10:00:00Z")

    @Test fun `latest observed activity is measured inside the night window`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(
                event("2026-10-17T02:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player"),
                event("2026-10-17T02:42:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "video", "Player"),
                event("2026-10-17T03:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "chat", "Chat"),
                event("2026-10-17T03:15:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "chat", "Chat"),
            ),
            listOf(interval),
        )

        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T03:15:00Z"), result.timestamp)
    }

    @Test fun `application opened before bedtime can close inside the night window`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(
                event("2026-10-17T00:50:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player"),
                event("2026-10-17T01:20:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "video", "Player"),
            ),
            listOf(interval),
        )

        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T01:20:00Z"), result.timestamp)
    }

    @Test fun `open session retains observed resume without substituting interval end`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(event("2026-10-17T03:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player")),
            listOf(interval),
        )

        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T03:00:00Z"), result.timestamp)
    }

    @Test fun `application switch retains the newest observation while an application is open`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(
                event("2026-10-17T02:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player"),
                event("2026-10-17T03:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "chat", "Chat"),
                event("2026-10-17T03:00:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "video", "Player"),
            ),
            listOf(interval),
        )

        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T03:00:00Z"), result.timestamp)
    }

    @Test fun `pause after midnight is valid without inventing the missing resume`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(event("2026-10-17T03:25:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "video", "Player")),
            listOf(interval),
        )

        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T03:25:00Z"), result.timestamp)
    }

    @Test fun `no observed application event is unavailable`() {
        val result = LastNightActivityCalculator.calculate(emptyList(), listOf(interval))

        assertEquals(UsageMetricStatus.UNAVAILABLE, result.status)
        assertNull(result.timestamp)
    }

    @Test fun `launcher left open does not erase a real nighttime observation`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(
                event("2026-10-17T02:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player"),
                event("2026-10-17T02:10:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "video", "Player"),
                event("2026-10-17T02:10:01Z", UsageEvents.Event.ACTIVITY_RESUMED, "launcher", "Home"),
            ), listOf(interval),
        )
        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T02:10:01Z"), result.timestamp)
    }

    @Test fun `stopped activity is an actual observation without a matching pause`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(event("2026-10-17T02:10:00Z", UsageEvents.Event.ACTIVITY_STOPPED, "video", "Player")), listOf(interval),
        )
        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertEquals(Instant.parse("2026-10-17T02:10:00Z"), result.timestamp)
    }

    @Test fun `system and screen events do not invent a later application activity`() {
        val resume = event("2026-10-17T02:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player")
        val screenOff = RawUsageEvent(Instant.parse("2026-10-17T02:20:00Z").toEpochMilli(), null, UsageEvents.Event.SCREEN_NON_INTERACTIVE, "SCREEN_NON_INTERACTIVE")
        val result = LastNightActivityCalculator.calculate(listOf(resume, screenOff), listOf(interval))
        assertEquals(Instant.parse("2026-10-17T02:00:00Z"), result.timestamp)
        assertEquals(UsageMetricStatus.MEASURED, result.status)
        assertNull(LastNightActivityCalculator.calculate(listOf(screenOff), listOf(interval)).timestamp)
    }

    @Test fun `night start is inclusive and end and out of window events are excluded`() {
        val result = LastNightActivityCalculator.calculate(
            listOf(
                event("2026-10-17T00:59:59Z", UsageEvents.Event.ACTIVITY_RESUMED, "early", "Main"),
                event("2026-10-17T01:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "night", "Main"),
                event("2026-10-17T10:00:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "night", "Main"),
                event("2026-10-17T12:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "daytime", "Main"),
            ), listOf(interval),
        )
        assertEquals(Instant.parse("2026-10-17T01:00:00Z"), result.timestamp)
    }

    @Test fun `missing package and activity opened only before bedtime remain unavailable`() {
        val events = listOf(
            event("2026-10-17T00:50:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player"),
            event("2026-10-17T02:00:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "", "Player"),
        )
        val result = LastNightActivityCalculator.calculate(events, listOf(interval))
        assertEquals(UsageMetricStatus.UNAVAILABLE, result.status)
        assertNull(result.timestamp)
        assertNull(LastNightActivityCalculator.calculate(events, emptyList()).timestamp)
    }

    @Test fun `unordered events spanning both parts of a local day use latest nighttime event only`() {
        val intervals = listOf(
            Instant.parse("2026-10-16T03:00:00Z") to Instant.parse("2026-10-16T10:00:00Z"),
            Instant.parse("2026-10-17T01:00:00Z") to Instant.parse("2026-10-17T02:00:00Z"),
        )
        val result = LastNightActivityCalculator.calculate(
            listOf(
                event("2026-10-17T01:30:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "video", "Player"),
                event("2026-10-16T09:00:00Z", UsageEvents.Event.ACTIVITY_PAUSED, "video", "Player"),
                event("2026-10-16T18:00:00Z", UsageEvents.Event.ACTIVITY_RESUMED, "daytime", "Main"),
            ), intervals,
        )
        assertEquals(Instant.parse("2026-10-17T01:30:00Z"), result.timestamp)
    }

    private fun event(at: String, type: Int, packageName: String, className: String) = RawUsageEvent(
        Instant.parse(at).toEpochMilli(),
        packageName,
        type,
        "test",
        className,
    )
}

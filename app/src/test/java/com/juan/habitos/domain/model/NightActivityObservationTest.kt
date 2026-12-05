package com.juan.habitos.domain.model

import java.time.Instant
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class NightActivityObservationTest {
    private fun event(at: String, start: String = "22:00", end: String = "07:00", zone: String = "America/Argentina/Buenos_Aires") =
        NightActivityObservation(Instant.parse(at), zone, LocalTime.parse(start), LocalTime.parse(end))

    @Test fun `afternoon retains yesterday evening when nothing was observed after midnight`() {
        val yesterday = event("2026-12-05T01:26:00Z") // 04/12 22:26 in Argentina.
        assertEquals(yesterday, latestNightActivity(listOf(yesterday), Instant.parse("2026-12-05T20:00:00Z")))
    }

    @Test fun `event after midnight replaces yesterday evening in the same night`() {
        val evening = event("2026-12-05T01:26:00Z")
        val morning = event("2026-12-05T08:10:00Z")
        assertEquals(morning, latestNightActivity(listOf(morning, evening), Instant.parse("2026-12-05T20:00:00Z")))
    }

    @Test fun `morning of previous night and daytime events are not fallback observations`() {
        assertNull(latestNightActivity(listOf(event("2026-12-04T09:00:00Z"), event("2026-12-05T17:00:00Z")), Instant.parse("2026-12-05T20:00:00Z")))
    }

    @Test fun `window starts inclusive at bedtime and excludes wakeup and future events`() {
        val atStart = event("2026-12-05T01:00:00Z")
        assertEquals(atStart, latestNightActivity(listOf(atStart, event("2026-12-05T10:00:00Z"), event("2026-12-06T01:30:00Z")), Instant.parse("2026-12-05T20:00:00Z")))
    }

    @Test fun `after bedtime selects the new ongoing night instead of the completed one`() {
        val old = event("2026-12-05T08:00:00Z")
        val current = event("2026-12-06T01:10:00Z")
        assertEquals(current, latestNightActivity(listOf(old, current), Instant.parse("2026-12-06T01:20:00Z")))
        assertNull(latestNightActivity(listOf(old), Instant.parse("2026-12-06T01:20:00Z")))
    }

    @Test fun `configured window and child timezone determine membership`() {
        val custom = event("2026-12-05T00:00:00Z", start = "20:30", end = "08:15")
        assertEquals(custom, latestNightActivity(listOf(custom), Instant.parse("2026-12-05T20:00:00Z")))
        assertNull(latestNightActivity(listOf(event("2026-12-05T01:26:00Z", zone = "Invalid/Timezone")), Instant.parse("2026-12-05T20:00:00Z")))
    }

    @Test fun `weekly selection spans seven nights but excludes the eighth`() {
        val oldest = event("2026-11-29T01:26:00Z")
        val tooOld = event("2026-11-28T01:26:00Z")
        val now = Instant.parse("2026-12-05T20:00:00Z")
        assertEquals(oldest, latestNightActivity(listOf(oldest, tooOld), now, nights = 7))
        assertNull(latestNightActivity(listOf(tooOld), now, nights = 7))
    }
}

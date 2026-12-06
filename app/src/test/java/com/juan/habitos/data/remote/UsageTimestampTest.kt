package com.juan.habitos.data.remote

import java.time.Instant
import java.time.format.DateTimeParseException
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageTimestampTest {
    @Test fun `local offset and UTC wire timestamps represent the same observed instant`() {
        val expected = Instant.parse("2026-12-06T02:12:03.751Z")
        assertEquals(expected, parseUsageTimestamp("2026-12-05T23:12:03.751-03:00"))
        assertEquals(expected, parseUsageTimestamp("2026-12-06T02:12:03.751Z"))
        assertEquals(expected, parseUsageTimestamp("2026-12-06T02:12:03.751000+00:00"))
        assertEquals(expected, parseUsageTimestamp("2026-12-06T04:12:03.751+02:00"))
    }

    @Test(expected = DateTimeParseException::class)
    fun `timestamp without offset remains invalid instead of assuming phone timezone`() {
        parseUsageTimestamp("2026-12-05T23:12:03.751")
    }
}

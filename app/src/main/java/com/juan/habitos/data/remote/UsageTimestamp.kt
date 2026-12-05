package com.juan.habitos.data.remote

import java.time.Instant
import java.time.OffsetDateTime

/** Android 12's Instant.parse rejects the explicit offsets emitted by the collector. */
internal fun parseUsageTimestamp(value: String): Instant = OffsetDateTime.parse(value).toInstant()

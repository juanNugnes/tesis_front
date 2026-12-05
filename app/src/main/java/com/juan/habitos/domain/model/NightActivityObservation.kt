package com.juan.habitos.domain.model

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

internal data class NightActivityObservation(
    val timestamp: Instant,
    val timeZone: String,
    val startTime: LocalTime,
    val endTime: LocalTime,
)

/** Selects an observed event from the current/latest rest window, including its previous date. */
internal fun latestNightActivity(
    observations: List<NightActivityObservation>,
    now: Instant,
    nights: Int = 1,
): NightActivityObservation? = observations.filter { observation ->
    val zone = runCatching { ZoneId.of(observation.timeZone) }.getOrNull() ?: return@filter false
    if (observation.startTime == observation.endTime || observation.timestamp >= now) return@filter false
    val localNow = now.atZone(zone)
    val anchor = localNow.toLocalDate().let { date ->
        if (localNow.toLocalTime() < observation.startTime) date.minusDays(1) else date
    }
    (0 until nights).any { offset ->
        val date = anchor.minusDays(offset.toLong())
        val endDate = if (observation.endTime < observation.startTime) date.plusDays(1) else date
        val start = date.atTime(observation.startTime).atZone(zone).toInstant()
        val end = endDate.atTime(observation.endTime).atZone(zone).toInstant()
        observation.timestamp >= start && observation.timestamp < end
    }
}.maxByOrNull(NightActivityObservation::timestamp)

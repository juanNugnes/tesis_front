package com.juan.habitos.data.device

import android.app.usage.UsageEvents
import com.juan.habitos.data.remote.AppUsageCreateDto
import com.juan.habitos.data.remote.NightWindowDto
import com.juan.habitos.data.remote.UsageMetricStatusesDto
import com.juan.habitos.data.remote.UsageSnapshotRequest
import com.juan.habitos.domain.model.Profile
import com.juan.habitos.domain.model.UsageMetricStatus
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

fun interface UsageSnapshotCollector {
    fun capture(profile: Profile, capturedAt: Instant): UsageSnapshotRequest

    fun captureClosedDay(profile: Profile, capturedAt: Instant, date: LocalDate): UsageSnapshotRequest? = null
}

data class AndroidAppAggregate(
    val packageName: String,
    val appName: String?,
    val foregroundMillis: Long,
)

data class AndroidAggregateEvidence(
    val applications: List<AndroidAppAggregate>?,
    val events: List<RawUsageEvent>?,
    val nightForegroundMillis: Long?,
    val baseFailureStatus: UsageMetricStatus? = null,
    val nightFailureStatus: UsageMetricStatus? = null,
    val applicationStatus: UsageMetricStatus? = null,
    val sessionAnalysis: DeviceSessionAnalysis? = null,
)

object AggregatedUsageSnapshotMapper {
    const val CALCULATION_VERSION = "android-collector-1.2.2"

    fun map(
        evidence: AndroidAggregateEvidence,
        profile: Profile,
        capturedAt: Instant,
        zoneId: ZoneId,
        snapshotId: String = UUID.randomUUID().toString(),
        measurementDate: LocalDate = capturedAt.atZone(zoneId).toLocalDate(),
    ): UsageSnapshotRequest {
        val captured = capturedAt.atZone(zoneId)
        require(!measurementDate.isAfter(captured.toLocalDate())) { "Cannot measure a future date" }
        val date = measurementDate
        val start = date.atStartOfDay(zoneId)
        val end = captured.coerceAtMost(date.plusDays(1).atStartOfDay(zoneId))
        val baseFailure = evidence.baseFailureStatus
        val appStatus = baseFailure ?: evidence.applicationStatus ?: if (evidence.applications == null) UsageMetricStatus.CAPTURE_ERROR else UsageMetricStatus.MEASURED
        val usableApplications = evidence.applications.takeIf { appStatus == UsageMetricStatus.MEASURED || appStatus == UsageMetricStatus.INCOMPLETE }
        val applications = usableApplications?.map { app ->
            AppUsageCreateDto(
                packageName = app.packageName,
                appName = app.appName,
                category = null,
                usageMinutes = minutes(app.foregroundMillis),
            )
        }
        val totalMinutes = usableApplications?.sumOf(AndroidAppAggregate::foregroundMillis)?.let(::minutes)

        val usableEvents = evidence.events.takeIf { baseFailure == null }
        val analysis = evidence.sessionAnalysis ?: usableEvents?.let(UsageDiagnosticsCalculator::analyzeSessions)
        val hasDeviceEventEvidence = usableEvents?.any {
            it.eventType == UsageEvents.Event.SCREEN_INTERACTIVE ||
                it.eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE ||
                it.eventType == UsageEvents.Event.KEYGUARD_HIDDEN ||
                it.eventType == UsageEvents.Event.KEYGUARD_SHOWN ||
                it.eventType == UsageEvents.Event.DEVICE_SHUTDOWN ||
                it.eventType == UsageEvents.Event.DEVICE_STARTUP
        } == true
        val eventStatus = when {
            baseFailure != null -> baseFailure
            usableEvents == null -> UsageMetricStatus.CAPTURE_ERROR
            !hasDeviceEventEvidence && analysis?.completed?.isEmpty() == true && analysis.incomplete.isEmpty() -> UsageMetricStatus.UNAVAILABLE
            analysis?.incomplete?.isNotEmpty() == true -> UsageMetricStatus.INCOMPLETE
            else -> UsageMetricStatus.MEASURED
        }
        val sessions = analysis?.completed
        val sessionCount = sessions?.size?.takeIf {
            (eventStatus == UsageMetricStatus.MEASURED || eventStatus == UsageMetricStatus.INCOMPLETE) &&
                (it > 0 || analysis?.incomplete?.isEmpty() == true)
        }
        val computedMaxSessionMinutes = sessions?.maxOfOrNull { it.durationMillis }?.let(::minutes)
        val maxSessionConsistent = computedMaxSessionMinutes == null || totalMinutes == null || computedMaxSessionMinutes <= totalMinutes
        val maxSessionMinutes = computedMaxSessionMinutes.takeIf { maxSessionConsistent }
        val maxSessionStatus = if (maxSessionConsistent) eventStatus else UsageMetricStatus.INCOMPLETE
        val unlockCount = usableEvents
            ?.takeIf { eventStatus == UsageMetricStatus.MEASURED || eventStatus == UsageMetricStatus.INCOMPLETE }
            ?.count { it.eventType == UsageEvents.Event.KEYGUARD_HIDDEN }

        val nightWindow = parseNightWindow(profile)
        val nightIntervals = nightWindow?.let {
            nightIntervals(
                date = date,
                periodStart = start.toInstant(),
                periodEnd = end.toInstant(),
                zoneId = zoneId,
                startTime = LocalTime.parse(it.startLocalTime),
                endTime = LocalTime.parse(it.endLocalTime),
            )
        }.orEmpty()
        val nightStatus = when {
            nightWindow == null -> UsageMetricStatus.UNAVAILABLE
            baseFailure != null -> baseFailure
            evidence.nightFailureStatus != null -> evidence.nightFailureStatus
            evidence.nightForegroundMillis == null -> UsageMetricStatus.CAPTURE_ERROR
            else -> UsageMetricStatus.MEASURED
        }
        val computedNightMinutes = evidence.nightForegroundMillis
            ?.takeIf { nightStatus == UsageMetricStatus.MEASURED || nightStatus == UsageMetricStatus.INCOMPLETE }
            ?.let(::minutes)
        val nightConsistent = computedNightMinutes == null || totalMinutes == null || computedNightMinutes <= totalMinutes
        val nightMinutes = computedNightMinutes.takeIf { nightConsistent }
        val effectiveNightStatus = if (nightConsistent) nightStatus else UsageMetricStatus.INCOMPLETE
        val lastNightActivity = when {
            nightWindow == null -> LastNightActivityResult(null, UsageMetricStatus.UNAVAILABLE)
            baseFailure != null -> LastNightActivityResult(null, baseFailure)
            usableEvents == null -> LastNightActivityResult(null, UsageMetricStatus.CAPTURE_ERROR)
            else -> LastNightActivityCalculator.calculate(usableEvents, nightIntervals)
        }

        return UsageSnapshotRequest(
            snapshotId = snapshotId,
            capturedAt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(captured),
            date = date.toString(),
            periodStartAt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(start),
            periodEndAt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(end),
            timezone = zoneId.id,
            calculationVersion = CALCULATION_VERSION,
            coverageStatus = if (
                analysis?.incomplete?.isNotEmpty() == true ||
                appStatus == UsageMetricStatus.INCOMPLETE ||
                lastNightActivity.status == UsageMetricStatus.INCOMPLETE
            ) "PARTIAL" else "UNKNOWN",
            totalUsageMinutes = totalMinutes,
            sessionCount = sessionCount,
            nightUsageMinutes = nightMinutes,
            lastNightActivityAt = lastNightActivity.timestamp
                ?.atZone(zoneId)
                ?.let(DateTimeFormatter.ISO_OFFSET_DATE_TIME::format),
            maxSessionMinutes = maxSessionMinutes,
            unlockCount = unlockCount,
            applications = applications,
            metricStatuses = UsageMetricStatusesDto(
                totalUsageMinutes = appStatus.name,
                sessionCount = eventStatus.name,
                nightUsageMinutes = effectiveNightStatus.name,
                maxSessionMinutes = maxSessionStatus.name,
                unlockCount = eventStatus.name,
                applications = appStatus.name,
                lastNightActivityAt = lastNightActivity.status.name,
            ),
            nightWindow = nightWindow,
        )
    }

    fun nightIntervals(
        date: LocalDate,
        periodStart: Instant,
        periodEnd: Instant,
        zoneId: ZoneId,
        startTime: LocalTime,
        endTime: LocalTime,
    ): List<Pair<Instant, Instant>> = listOf(date.minusDays(1), date).mapNotNull { anchor ->
        val windowStart = ZonedDateTime.of(anchor, startTime, zoneId)
        val windowEndDate = if (endTime <= startTime) anchor.plusDays(1) else anchor
        val windowEnd = ZonedDateTime.of(windowEndDate, endTime, zoneId)
        val clippedStart = maxOf(windowStart.toInstant(), periodStart)
        val clippedEnd = minOf(windowEnd.toInstant(), periodEnd)
        (clippedStart to clippedEnd).takeIf { clippedEnd > clippedStart }
    }

    private fun parseNightWindow(profile: Profile): NightWindowDto? {
        val start = profile.sleepStart?.let(::parseTime) ?: return null
        val end = profile.sleepEnd?.let(::parseTime) ?: return null
        if (start == end) return null
        return NightWindowDto(startLocalTime = start.toString(), endLocalTime = end.toString())
    }

    internal fun parseTime(value: String): LocalTime? = runCatching { LocalTime.parse(value) }.getOrNull()
    internal fun minutes(millis: Long): Int = (millis.coerceAtLeast(0) / 60_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

class AndroidAggregatedUsageCollector(
    private val dataSource: AndroidDeviceUsageDataSource,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val snapshotId: () -> String = { UUID.randomUUID().toString() },
) : UsageSnapshotCollector {
    override fun capture(profile: Profile, capturedAt: Instant): UsageSnapshotRequest {
        val zone = zoneId()
        val date = capturedAt.atZone(zone).toLocalDate()
        return captureDay(profile, capturedAt, date, zone)
    }

    override fun captureClosedDay(profile: Profile, capturedAt: Instant, date: LocalDate): UsageSnapshotRequest {
        val zone = zoneId()
        require(date == capturedAt.atZone(zone).toLocalDate().minusDays(1)) { "Only the preceding day can be closed" }
        return captureDay(profile, capturedAt, date, zone)
    }

    private fun captureDay(profile: Profile, capturedAt: Instant, date: LocalDate, zone: ZoneId): UsageSnapshotRequest {
        val start = date.atStartOfDay(zone).toInstant()
        val end = capturedAt.coerceAtMost(date.plusDays(1).atStartOfDay(zone).toInstant())
        val evidence = dataSource.queryAggregates(
            start = start,
            end = end,
            nightIntervals = nightIntervals(profile, date, start, end, zone),
        )
        return AggregatedUsageSnapshotMapper.map(evidence, profile, capturedAt, zone, snapshotId(), measurementDate = date)
    }

    private fun nightIntervals(
        profile: Profile,
        date: LocalDate,
        start: Instant,
        end: Instant,
        zone: ZoneId,
    ): List<Pair<Instant, Instant>> {
        val sleepStart = profile.sleepStart?.let(AggregatedUsageSnapshotMapper::parseTime) ?: return emptyList()
        val sleepEnd = profile.sleepEnd?.let(AggregatedUsageSnapshotMapper::parseTime) ?: return emptyList()
        if (sleepStart == sleepEnd) return emptyList()
        return AggregatedUsageSnapshotMapper.nightIntervals(date, start, end, zone, sleepStart, sleepEnd)
    }
}

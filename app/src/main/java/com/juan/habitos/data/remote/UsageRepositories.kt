package com.juan.habitos.data.remote

import com.juan.habitos.data.device.UsageSnapshotCollector
import com.juan.habitos.domain.model.*
import com.juan.habitos.domain.repository.DeviceAuthenticationFailureReason
import com.juan.habitos.domain.repository.DeviceAuthenticationRequiredException
import com.juan.habitos.domain.repository.DeviceCredentialStore
import com.juan.habitos.domain.repository.ProfileLocalStore
import com.juan.habitos.domain.repository.UsageRepository
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

enum class UsageQueueEntryState { PENDING, AUTHORIZATION_BLOCKED, QUARANTINED }
enum class UsageAuthorizationBlockReason { MISSING_CREDENTIAL, EXPIRED_OR_INVALID, DEVICE_DISABLED, MONITORING_NOT_AUTHORIZED, FORBIDDEN }
enum class UsageConflictCode { SNAPSHOT_CONFLICT, STALE_SNAPSHOT, AMBIGUOUS_ORDER }

data class PendingUsageSnapshot(
    val profileId: String,
    val request: UsageSnapshotRequest,
    val state: UsageQueueEntryState = UsageQueueEntryState.PENDING,
    val authorizationBlockReason: UsageAuthorizationBlockReason? = null,
    val blockedCredentialFingerprint: String? = null,
    val conflictCode: UsageConflictCode? = null,
    val permanentHttpCode: Int? = null,
    val attemptCount: Int = 0,
    val lastAttemptAtEpochMillis: Long? = null,
)

data class UsageSnapshotQueue(
    val entries: List<PendingUsageSnapshot> = emptyList(),
    val lastCaptureAtEpochMillis: Long? = null,
    val lastSnapshot: UsageSnapshotRequest? = null,
    val lastClosedSnapshot: UsageSnapshotRequest? = null,
) {
    val pendingCount: Int get() = entries.count { it.state == UsageQueueEntryState.PENDING }
    val quarantinedCount: Int get() = entries.count { it.state == UsageQueueEntryState.QUARANTINED }
}

interface PendingUsageSnapshotStore {
    suspend fun load(profileId: String): UsageSnapshotQueue
    suspend fun update(profileId: String, transform: (UsageSnapshotQueue) -> UsageSnapshotQueue): UsageSnapshotQueue
}

enum class UsageSyncStatus { SYNCED, RETRYABLE_FAILURE, AUTHORIZATION_PAUSED, MISSING_CONFIGURATION, PERMISSION_MISSING, QUEUE_FULL, PERMANENT_FAILURE }

data class UsageSyncOutcome(
    val status: UsageSyncStatus,
    val overview: UsageOverview,
    val pendingCount: Int,
    val quarantinedCount: Int,
    val authorizationBlockReason: UsageAuthorizationBlockReason? = null,
)

class UsageSyncCoordinator(
    private val profileStore: ProfileLocalStore,
    private val credentialStore: DeviceCredentialStore,
    private val collector: UsageSnapshotCollector,
    private val hasUsageAccess: () -> Boolean,
    private val api: HabitsApi,
    private val authorization: RequestAuthorization,
    private val queueStore: PendingUsageSnapshotStore,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    private val synchronization: Mutex = Mutex(),
    private val onAutomaticPause: suspend (UsageAuthorizationBlockReason) -> Unit = {},
) {
    suspend fun resumeAfterMonitoringAuthorization(profileId: String) = synchronization.withLock {
        queueStore.update(profileId) { queue ->
            queue.copy(entries = queue.entries.map { entry ->
                if (
                    entry.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED &&
                    entry.authorizationBlockReason == UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED
                ) {
                    entry.copy(
                        state = UsageQueueEntryState.PENDING,
                        authorizationBlockReason = null,
                        blockedCredentialFingerprint = null,
                    )
                } else {
                    entry
                }
            })
        }
    }

    suspend fun isAuthorizationPaused(profileId: String, token: String): Boolean =
        authorizationPauseReason(profileId, token) != null

    suspend fun authorizationPauseReason(profileId: String, token: String): UsageAuthorizationBlockReason? =
        queueStore.load(profileId).entries.firstOrNull {
            it.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED &&
                it.blockedCredentialFingerprint == credentialFingerprint(token)
        }?.authorizationBlockReason

    /**
     * Safely probes a remotely granted monitoring consent by replaying the exact blocked snapshot.
     * The payload and snapshot id remain unchanged, so a lost response is idempotent. Uncertain
     * responses leave the queue blocked.
     */
    suspend fun reconcileMonitoringAuthorization(profileId: String, token: String): UsageSyncOutcome = synchronization.withLock {
        val fingerprint = credentialFingerprint(token)
        val blocked = queueStore.load(profileId).entries
            .filter { entry ->
                entry.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED &&
                    entry.authorizationBlockReason == UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED &&
                    entry.blockedCredentialFingerprint == fingerprint
            }
            .minByOrNull { parseUsageTimestamp(it.request.capturedAt) }
            ?: return@withLock outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED), UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED)

        markAttempt(profileId, blocked)
        try {
            val response = authorization.execute { header -> api.postUsageSnapshot(profileId, header, blocked.request) }
            removeEntry(profileId, blocked.request.snapshotId)
            unblockMonitoringAuthorization(profileId, fingerprint)
            val currentDate = queueStore.load(profileId).lastSnapshot?.date
            outcome(UsageSyncStatus.SYNCED, profileId, null, overview = response.usage.toOverview().takeIf { currentDate == null || response.usage.date == currentDate })
        } catch (exception: DeviceAuthenticationRequiredException) {
            val reason = when (exception.reason) {
                DeviceAuthenticationFailureReason.MISSING_CREDENTIAL -> UsageAuthorizationBlockReason.MISSING_CREDENTIAL
                DeviceAuthenticationFailureReason.EXPIRED_OR_INVALID -> UsageAuthorizationBlockReason.EXPIRED_OR_INVALID
            }
            replaceAuthorizationBlock(profileId, fingerprint, reason)
            onAutomaticPause(reason)
            outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(reason), reason)
        } catch (exception: HttpException) {
            when (exception.code()) {
                401, 403 -> {
                    val reason = authorizationReason(exception)
                    replaceAuthorizationBlock(profileId, fingerprint, reason)
                    onAutomaticPause(reason)
                    outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(reason), reason)
                }
                409 -> {
                    recordBlockedConflict(profileId, blocked.request.snapshotId, conflictCode(exception))
                    outcome(
                        UsageSyncStatus.AUTHORIZATION_PAUSED,
                        profileId,
                        "El conflicto no confirma la autorización; la cola permanece pausada.",
                        UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED,
                    )
                }
                in 500..599, 408, 425, 429 -> outcome(UsageSyncStatus.RETRYABLE_FAILURE, profileId, "La autorización no pudo confirmarse; la cola permanece pausada.", UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED)
                else -> outcome(UsageSyncStatus.PERMANENT_FAILURE, profileId, "El servidor rechazó la verificación; la cola permanece pausada.", UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED)
            }
        } catch (_: IOException) {
            outcome(UsageSyncStatus.RETRYABLE_FAILURE, profileId, "La autorización no pudo confirmarse; la cola permanece pausada.", UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED)
        } catch (exception: Exception) {
            if (!exception.hasCause<IOException>()) throw exception
            outcome(UsageSyncStatus.RETRYABLE_FAILURE, profileId, "La autorización no pudo confirmarse; la cola permanece pausada.", UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED)
        }
    }

    suspend fun synchronize(): UsageSyncOutcome = synchronization.withLock {
        val profile = profileStore.profile.first()
            ?: return@withLock outcome(UsageSyncStatus.MISSING_CONFIGURATION, null, "No hay un perfil infantil configurado.")
        val profileId = profile.id
            ?: return@withLock outcome(UsageSyncStatus.MISSING_CONFIGURATION, null, "El dispositivo todavía no está vinculado al perfil.")
        if (!profile.active || !profileStore.onboardingComplete.first()) {
            return@withLock outcome(UsageSyncStatus.MISSING_CONFIGURATION, profileId, "La configuración infantil todavía no está completa.")
        }
        val token = credentialStore.credentials.first().accessToken
        if (token == null) {
            val reason = UsageAuthorizationBlockReason.MISSING_CREDENTIAL
            blockAuthorization(profileId, null, reason)
            onAutomaticPause(reason)
            return@withLock outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(reason), reason)
        }
        if (!runCatching(hasUsageAccess).getOrDefault(false)) {
            return@withLock outcome(UsageSyncStatus.PERMISSION_MISSING, profileId, "Falta el permiso de acceso a estadísticas de uso.")
        }

        val fingerprint = credentialFingerprint(token)
        unblockForNewCredential(profileId, fingerprint)
        var queue = queueStore.load(profileId)
        queue.entries.firstOrNull { it.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED }?.let { blocked ->
            return@withLock outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(blocked.authorizationBlockReason), blocked.authorizationBlockReason)
        }

        var latestOverview: UsageOverview? = queue.lastSnapshot?.toOverview()
        var capturedThisRun = false
        var isolatedPermanentRejection = false
        while (true) {
            queue = queueStore.load(profileId)
            val next = queue.entries.asSequence()
                .filter { it.state == UsageQueueEntryState.PENDING }
                .minByOrNull { parseUsageTimestamp(it.request.capturedAt) }

            if (next == null) {
                if (!capturedThisRun) {
                    when (captureIfDue(profile, queue)) {
                        CaptureResult.ADDED -> {
                            capturedThisRun = true
                            latestOverview = queueStore.load(profileId).lastSnapshot?.toOverview()
                            continue
                        }
                        CaptureResult.FULL -> return@withLock outcome(UsageSyncStatus.QUEUE_FULL, profileId, "La cola de métricas está completa; se conservaron todas las instantáneas existentes.", overview = latestOverview)
                        CaptureResult.NOT_DUE -> Unit
                    }
                }
                return@withLock if (isolatedPermanentRejection) {
                    outcome(
                        UsageSyncStatus.PERMANENT_FAILURE,
                        profileId,
                        "Se aisló una instantánea rechazada permanentemente; las demás métricas continuaron sincronizándose.",
                        overview = latestOverview,
                    )
                } else {
                    outcome(UsageSyncStatus.SYNCED, profileId, null, overview = latestOverview)
                }
            }

            markAttempt(profileId, next)
            try {
                val response = authorization.execute { header -> api.postUsageSnapshot(profileId, header, next.request) }
                val currentDate = queueStore.load(profileId).lastSnapshot?.date
                if (currentDate == null || response.usage.date == currentDate) latestOverview = response.usage.toOverview()
                removeEntry(profileId, next.request.snapshotId)
            } catch (exception: DeviceAuthenticationRequiredException) {
                val reason = when (exception.reason) {
                    DeviceAuthenticationFailureReason.MISSING_CREDENTIAL -> UsageAuthorizationBlockReason.MISSING_CREDENTIAL
                    DeviceAuthenticationFailureReason.EXPIRED_OR_INVALID -> UsageAuthorizationBlockReason.EXPIRED_OR_INVALID
                }
                blockAuthorization(profileId, fingerprint, reason)
                onAutomaticPause(reason)
                return@withLock outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(reason), reason, latestOverview)
            } catch (exception: HttpException) {
                when (exception.code()) {
                    401, 403 -> {
                        val reason = authorizationReason(exception)
                        blockAuthorization(profileId, fingerprint, reason)
                        onAutomaticPause(reason)
                        return@withLock outcome(UsageSyncStatus.AUTHORIZATION_PAUSED, profileId, authorizationMessage(reason), reason, latestOverview)
                    }
                    409 -> {
                        quarantine(profileId, next.request.snapshotId, conflictCode(exception))
                        continue
                    }
                    in 500..599, 408, 425, 429 -> {
                        val capture = if (!capturedThisRun) captureIfDue(profile, queueStore.load(profileId)) else CaptureResult.NOT_DUE
                        capturedThisRun = capturedThisRun || capture == CaptureResult.ADDED
                        val status = if (capture == CaptureResult.FULL) UsageSyncStatus.QUEUE_FULL else UsageSyncStatus.RETRYABLE_FAILURE
                        return@withLock outcome(status, profileId, if (status == UsageSyncStatus.QUEUE_FULL) "La cola está completa y el servidor continúa temporalmente inaccesible." else "Las métricas están guardadas y pendientes de sincronización.", overview = latestOverview)
                    }
                    else -> {
                        quarantinePermanent(profileId, next.request.snapshotId, exception.code())
                        isolatedPermanentRejection = true
                        continue
                    }
                }
            } catch (_: IOException) {
                val capture = if (!capturedThisRun) captureIfDue(profile, queueStore.load(profileId)) else CaptureResult.NOT_DUE
                capturedThisRun = capturedThisRun || capture == CaptureResult.ADDED
                val status = if (capture == CaptureResult.FULL) UsageSyncStatus.QUEUE_FULL else UsageSyncStatus.RETRYABLE_FAILURE
                return@withLock outcome(status, profileId, if (status == UsageSyncStatus.QUEUE_FULL) "La cola está completa y no hay conexión." else "Las métricas están guardadas y pendientes de sincronización.", overview = latestOverview)
            } catch (exception: Exception) {
                if (!exception.hasCause<IOException>()) throw exception
                val capture = if (!capturedThisRun) captureIfDue(profile, queueStore.load(profileId)) else CaptureResult.NOT_DUE
                capturedThisRun = capturedThisRun || capture == CaptureResult.ADDED
                val status = if (capture == CaptureResult.FULL) UsageSyncStatus.QUEUE_FULL else UsageSyncStatus.RETRYABLE_FAILURE
                return@withLock outcome(status, profileId, if (status == UsageSyncStatus.QUEUE_FULL) "La cola está completa y no hay conexión." else "Las métricas están guardadas y pendientes de sincronización.", overview = latestOverview)
            }
        }
        error("Unreachable usage synchronization state")
    }

    private suspend fun captureIfDue(profile: Profile, queue: UsageSnapshotQueue): CaptureResult {
        val now = nowEpochMillis()
        if (queue.lastCaptureAtEpochMillis?.let { now - it < CAPTURE_INTERVAL_MILLIS } == true) return CaptureResult.NOT_DUE
        if (queue.activeEntryCount() >= MAX_QUEUE_ENTRIES) return CaptureResult.FULL
        val request = collector.capture(profile, Instant.ofEpochMilli(now))
        val previous = queue.lastSnapshot
        val yesterday = LocalDate.parse(request.date).minusDays(1)
        // Only close a day already observed with this collector version and timezone.
        // Installing an update must not start a backfill of older historical dates.
        val closed = if (previous?.date == yesterday.toString() &&
            previous.calculationVersion == request.calculationVersion && previous.timezone == request.timezone) {
            collector.captureClosedDay(profile, Instant.ofEpochMilli(now), yesterday)
        } else null
        val requests = listOfNotNull(closed, request)
        if (queue.activeEntryCount() + requests.size > MAX_QUEUE_ENTRIES) return CaptureResult.FULL
        var result = CaptureResult.NOT_DUE
        queueStore.update(requireNotNull(profile.id)) { current ->
            when {
                current.lastCaptureAtEpochMillis?.let { now - it < CAPTURE_INTERVAL_MILLIS } == true -> current
                current.activeEntryCount() + requests.size > MAX_QUEUE_ENTRIES -> current.also { result = CaptureResult.FULL }
                else -> current.copy(
                    entries = (current.entries + requests.map { PendingUsageSnapshot(profile.id, it) }).sortedBy { parseUsageTimestamp(it.request.capturedAt) },
                    lastCaptureAtEpochMillis = now,
                    lastSnapshot = request,
                    lastClosedSnapshot = closed ?: current.lastClosedSnapshot,
                ).also { result = CaptureResult.ADDED }
            }
        }
        return result
    }

    private suspend fun unblockForNewCredential(profileId: String, fingerprint: String) {
        queueStore.update(profileId) { queue -> queue.copy(entries = queue.entries.map { entry ->
            if (entry.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED && entry.blockedCredentialFingerprint != fingerprint) {
                entry.copy(state = UsageQueueEntryState.PENDING, authorizationBlockReason = null, blockedCredentialFingerprint = null)
            } else entry
        }) }
    }

    private suspend fun unblockMonitoringAuthorization(profileId: String, fingerprint: String) {
        queueStore.update(profileId) { queue -> queue.copy(entries = queue.entries.map { entry ->
            if (
                entry.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED &&
                entry.authorizationBlockReason == UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED &&
                entry.blockedCredentialFingerprint == fingerprint
            ) entry.copy(state = UsageQueueEntryState.PENDING, authorizationBlockReason = null, blockedCredentialFingerprint = null)
            else entry
        }) }
    }

    private suspend fun replaceAuthorizationBlock(
        profileId: String,
        fingerprint: String,
        reason: UsageAuthorizationBlockReason,
    ) {
        queueStore.update(profileId) { queue -> queue.copy(entries = queue.entries.map { entry ->
            if (entry.state == UsageQueueEntryState.AUTHORIZATION_BLOCKED && entry.blockedCredentialFingerprint == fingerprint) {
                entry.copy(authorizationBlockReason = reason)
            } else entry
        }) }
    }

    private suspend fun markAttempt(profileId: String, entry: PendingUsageSnapshot) {
        queueStore.update(profileId) { queue -> queue.replace(entry.request.snapshotId) { it.copy(attemptCount = it.attemptCount + 1, lastAttemptAtEpochMillis = nowEpochMillis()) } }
    }

    private suspend fun removeEntry(profileId: String, snapshotId: String) {
        queueStore.update(profileId) { it.copy(entries = it.entries.filterNot { entry -> entry.request.snapshotId == snapshotId }) }
    }

    private suspend fun quarantine(profileId: String, snapshotId: String, code: UsageConflictCode) {
        queueStore.update(profileId) { queue -> queue.replace(snapshotId) { it.copy(state = UsageQueueEntryState.QUARANTINED, conflictCode = code) } }
    }

    private suspend fun quarantinePermanent(profileId: String, snapshotId: String, httpCode: Int) {
        queueStore.update(profileId) { queue -> queue.replace(snapshotId) {
            it.copy(state = UsageQueueEntryState.QUARANTINED, permanentHttpCode = httpCode)
        } }
    }

    private suspend fun recordBlockedConflict(profileId: String, snapshotId: String, code: UsageConflictCode) {
        queueStore.update(profileId) { queue -> queue.replace(snapshotId) { it.copy(conflictCode = code) } }
    }

    private suspend fun blockAuthorization(profileId: String, fingerprint: String?, reason: UsageAuthorizationBlockReason) {
        queueStore.update(profileId) { queue -> queue.copy(entries = queue.entries.map { entry ->
            if (entry.state == UsageQueueEntryState.PENDING) entry.copy(state = UsageQueueEntryState.AUTHORIZATION_BLOCKED, authorizationBlockReason = reason, blockedCredentialFingerprint = fingerprint) else entry
        }) }
    }

    private suspend fun outcome(
        status: UsageSyncStatus,
        profileId: String?,
        message: String?,
        authorizationReason: UsageAuthorizationBlockReason? = null,
        overview: UsageOverview? = null,
    ): UsageSyncOutcome {
        val queue = profileId?.let { queueStore.load(it) } ?: UsageSnapshotQueue()
        val current = overview ?: queue.lastSnapshot?.toOverview() ?: unavailableOverview(message ?: "Todavía no hay métricas disponibles.")
        val observation = latestNightActivity(listOfNotNull(queue.lastClosedSnapshot, queue.lastSnapshot).mapNotNull { it.nightObservation() }, Instant.ofEpochMilli(nowEpochMillis()))
        val base = if (queue.lastSnapshot != null) current.withNightObservation(observation) else current
        return UsageSyncOutcome(status, if (message == null) base else base.withMessage(message), queue.pendingCount, queue.quarantinedCount, authorizationReason)
    }

    private fun authorizationReason(exception: HttpException): UsageAuthorizationBlockReason {
        if (exception.code() == 401) return UsageAuthorizationBlockReason.EXPIRED_OR_INVALID
        val body = errorBody(exception).lowercase()
        return when {
            "monitoring" in body || "consent" in body -> UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED
            "inactive" in body || "disabled" in body || "device" in body -> UsageAuthorizationBlockReason.DEVICE_DISABLED
            else -> UsageAuthorizationBlockReason.FORBIDDEN
        }
    }

    private fun conflictCode(exception: HttpException): UsageConflictCode {
        val body = errorBody(exception).lowercase()
        return when {
            "stale_snapshot" in body -> UsageConflictCode.STALE_SNAPSHOT
            "ambiguous_order" in body -> UsageConflictCode.AMBIGUOUS_ORDER
            else -> UsageConflictCode.SNAPSHOT_CONFLICT
        }
    }

    private fun errorBody(exception: HttpException) = runCatching { exception.response()?.errorBody()?.string().orEmpty() }.getOrDefault("")
    private fun authorizationMessage(reason: UsageAuthorizationBlockReason?) = when (reason) {
        UsageAuthorizationBlockReason.MISSING_CREDENTIAL -> "El dispositivo debe volver a vincularse."
        UsageAuthorizationBlockReason.EXPIRED_OR_INVALID -> "La credencial del dispositivo venció o dejó de ser válida."
        UsageAuthorizationBlockReason.DEVICE_DISABLED -> "El dispositivo fue desactivado por el servidor."
        UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED -> "La autorización de monitoreo no está activa."
        else -> "La sincronización automática está pausada por autorización."
    }

    private enum class CaptureResult { ADDED, NOT_DUE, FULL }
    companion object {
        const val MAX_QUEUE_ENTRIES = 48
        const val CAPTURE_INTERVAL_MILLIS = 60 * 60 * 1_000L
    }
}

private fun UsageSnapshotQueue.replace(snapshotId: String, transform: (PendingUsageSnapshot) -> PendingUsageSnapshot) =
    copy(entries = entries.map { if (it.request.snapshotId == snapshotId) transform(it) else it })
private fun UsageSnapshotQueue.activeEntryCount(): Int = entries.count { it.state != UsageQueueEntryState.QUARANTINED }

private fun credentialFingerprint(token: String): String = MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean = generateSequence(this) { it.cause }.any { it is T }

class DeviceUsageRepository(private val coordinator: UsageSyncCoordinator) : UsageRepository {
    private var latest: UsageOverview? = null
    override suspend fun overview(period: DashboardPeriod): UsageOverview = coordinator.synchronize().overview.also { latest = it }
    override suspend fun daily(period: DashboardPeriod): DailyUsage = latest?.usage ?: overview(period).usage
    override suspend fun apps(): List<AppUsage> = latest?.applications.orEmpty()
    override suspend fun recommendation() = Recommendation("", "", "")
}

class AdultUsageRepository(
    private val profileStore: ProfileLocalStore,
    private val api: HabitsApi,
    private val authorization: RequestAuthorization,
    private val now: () -> Instant = Instant::now,
    private val currentDate: () -> LocalDate = LocalDate::now,
) : UsageRepository {
    private var latest: UsageOverview? = null
    override suspend fun overview(period: DashboardPeriod): UsageOverview {
        val profile = profileStore.profile.first() ?: return unavailableOverview("Seleccioná un perfil vinculado.")
        val profileId = profile.id ?: return unavailableOverview("Seleccioná un perfil vinculado.")
        val end = currentDate()
        val start = if (period == DashboardPeriod.WEEK) end.minusDays(6) else end
        val records = authorization.execute { token -> api.getUsageRange(profileId, token, start.minusDays(1).toString(), end.toString()) }
        val days = records.filter { it.date >= start.toString() && it.date <= end.toString() }
        val observation = latestNightActivity(records.mapNotNull { it.nightObservation() }, now(), if (period == DashboardPeriod.WEEK) 7 else 1)
        val overview = aggregate(days, if (period == DashboardPeriod.WEEK) 7 else 1).withNightObservation(observation)
        return overview.copy(
            usage = if (days.isEmpty() && observation != null) overview.usage.copy(
                informationMessage = "Se muestra la última actividad nocturna disponible. Todavía no hay mediciones diarias para el período seleccionado.",
            ) else overview.usage,
            nightWindowStart = overview.nightWindowStart ?: observation?.startTime?.toString() ?: profile.sleepStart,
            nightWindowEnd = overview.nightWindowEnd ?: observation?.endTime?.toString() ?: profile.sleepEnd,
        ).also { latest = it }
    }
    override suspend fun daily(period: DashboardPeriod): DailyUsage = latest?.usage ?: overview(period).usage
    override suspend fun apps(): List<AppUsage> = latest?.applications.orEmpty()
    override suspend fun recommendation() = Recommendation("", "", "")
}

internal fun aggregate(records: List<DailyUsageReadDto>, expectedDays: Int): UsageOverview {
    if (records.isEmpty()) return unavailableOverview("Todavía no hay mediciones para el período seleccionado.")
    val periodsUniform = records.all(DailyUsageReadDto::periodsUniform)
    fun status(values: List<String>): UsageMetricStatus {
        val combined = combineStatus(values, records.size == expectedDays)
        return if (!periodsUniform && combined == UsageMetricStatus.MEASURED) UsageMetricStatus.INCOMPLETE else combined
    }
    val statuses = UsageMetricStatuses(
        status(records.map { it.metricStatuses.totalUsageMinutes }), status(records.map { it.metricStatuses.sessionCount }),
        status(records.map { it.metricStatuses.nightUsageMinutes }), status(records.map { it.metricStatuses.maxSessionMinutes }),
        status(records.map { it.metricStatuses.unlockCount }), status(records.map { it.metricStatuses.applications }),
        status(records.map { it.metricStatuses.lastNightActivityAt ?: UsageMetricStatus.UNAVAILABLE.name }),
    )
    val incomplete = listOf(statuses.totalUsageMinutes, statuses.sessionCount, statuses.nightUsageMinutes, statuses.maxSessionMinutes, statuses.unlockCount, statuses.applications, statuses.lastNightActivityAt).any { it == UsageMetricStatus.INCOMPLETE } || !periodsUniform
    val apps = records.flatMap { it.applications.orEmpty() }.groupBy(AppUsageReadDto::packageName).map { (packageName, values) ->
        AppUsage(values.mapNotNull(AppUsageReadDto::appName).firstOrNull() ?: packageName, packageName, values.sumOf(AppUsageReadDto::usageMinutes), values.mapNotNull(AppUsageReadDto::category).distinct().singleOrNull())
    }.sortedByDescending(AppUsage::minutes).takeIf { records.any { it.applications != null } }
    val windows = records.mapNotNull(DailyUsageReadDto::nightWindow).distinct()
    val lastNightRecord = records.asSequence()
        .filter { it.periodsUniform && it.metricStatuses.lastNightActivityAt == UsageMetricStatus.MEASURED.name }
        .filter { record -> record.timezone?.let { runCatching { ZoneId.of(it) }.isSuccess } == true }
        .mapNotNull { record -> record.lastNightActivityAt.toInstantOrNull()?.let { it to record } }
        .maxByOrNull { it.first }
    return UsageOverview(
        DailyUsage(
            sumAvailable(records.map(DailyUsageReadDto::totalUsageMinutes)), null,
            sumAvailable(records.map(DailyUsageReadDto::sessionCount)), sumAvailable(records.map(DailyUsageReadDto::nightUsageMinutes)),
            records.mapNotNull(DailyUsageReadDto::maxSessionMinutes).maxOrNull(), sumAvailable(records.map(DailyUsageReadDto::unlockCount)),
            statuses, if (records.any { it.coverageStatus == "PARTIAL" }) UsageCoverageStatus.PARTIAL else UsageCoverageStatus.UNKNOWN,
            periodsUniform, records.sumOf(DailyUsageReadDto::sourceCount), when {
                !periodsUniform -> "Las fuentes tienen períodos o métodos incompatibles; se muestra su detalle sin asumir uniformidad."
                records.size < expectedDays -> "Hay mediciones de ${records.size} de los $expectedDays días del período."
                incomplete -> "La medición del período es parcial."
                else -> null
            },
        ), apps, statuses.applications, windows.singleOrNull()?.startLocalTime, windows.singleOrNull()?.endLocalTime, records.size,
        lastNightRecord?.first, lastNightRecord?.second?.timezone,
        lastNightActivityStatus = if (lastNightRecord != null) UsageMetricStatus.MEASURED else statuses.lastNightActivityAt,
    )
}

internal fun UsageSnapshotRequest.toOverview(message: String? = null): UsageOverview = UsageOverview(
    DailyUsage(totalUsageMinutes, null, sessionCount, nightUsageMinutes, maxSessionMinutes, unlockCount, metricStatuses.toDomain(), coverageStatus.toCoverage(), informationMessage = message),
    applications?.map { AppUsage(it.appName ?: it.packageName, it.packageName, it.usageMinutes, null) },
    metricStatuses.applications.toMetricStatus(), nightWindow?.startLocalTime, nightWindow?.endLocalTime,
    lastNightActivityAt = lastNightActivityAt.toInstantOrNull(), lastNightActivityTimezone = timezone,
)

internal fun DailyUsageReadDto.toOverview() = aggregate(listOf(this), 1)

private fun observation(at: String?, zone: String?, window: NightWindowDto?, status: String?): NightActivityObservation? {
    if (status != UsageMetricStatus.MEASURED.name || at == null || zone == null || window == null) return null
    return runCatching {
        NightActivityObservation(parseUsageTimestamp(at), zone, LocalTime.parse(window.startLocalTime), LocalTime.parse(window.endLocalTime))
    }.getOrNull()
}

private fun UsageSnapshotRequest.nightObservation() = observation(lastNightActivityAt, timezone, nightWindow, metricStatuses.lastNightActivityAt)
private fun DailyUsageReadDto.nightObservation() = if (periodsUniform) observation(lastNightActivityAt, timezone, nightWindow, metricStatuses.lastNightActivityAt) else null
private fun UsageOverview.withNightObservation(observation: NightActivityObservation?) = copy(
    lastNightActivityAt = observation?.timestamp,
    lastNightActivityTimezone = observation?.timeZone,
    lastNightActivityStatus = if (observation == null) UsageMetricStatus.UNAVAILABLE else UsageMetricStatus.MEASURED,
)
private fun UsageMetricStatusesDto.toDomain() = UsageMetricStatuses(totalUsageMinutes.toMetricStatus(), sessionCount.toMetricStatus(), nightUsageMinutes.toMetricStatus(), maxSessionMinutes.toMetricStatus(), unlockCount.toMetricStatus(), applications.toMetricStatus(), lastNightActivityAt.toMetricStatus())
private fun String?.toMetricStatus() = this?.let { value -> runCatching { UsageMetricStatus.valueOf(value) }.getOrNull() } ?: UsageMetricStatus.UNAVAILABLE
private fun String?.toInstantOrNull(): Instant? = this?.let { runCatching { parseUsageTimestamp(it) }.getOrNull() }
private fun String.toCoverage() = runCatching { UsageCoverageStatus.valueOf(this) }.getOrDefault(UsageCoverageStatus.UNKNOWN)
private fun sumAvailable(values: List<Int?>): Int? = values.filterNotNull().takeIf(List<Int>::isNotEmpty)?.sum()
private fun combineStatus(statuses: List<String>, complete: Boolean): UsageMetricStatus {
    val values = statuses.map(String::toMetricStatus)
    if (values.isEmpty()) return UsageMetricStatus.UNAVAILABLE
    if (!complete || values.any { it == UsageMetricStatus.INCOMPLETE }) return UsageMetricStatus.INCOMPLETE
    return if (values.distinct().size == 1) values.first() else UsageMetricStatus.INCOMPLETE
}

internal fun unavailableOverview(message: String) = UsageOverview(DailyUsage(null, null, null, informationMessage = message), null, UsageMetricStatus.UNAVAILABLE, recordCount = 0)
private fun UsageOverview.withMessage(message: String) = copy(usage = usage.copy(informationMessage = message))

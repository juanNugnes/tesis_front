package com.juan.habitos.data.sync

import com.juan.habitos.data.device.UsageSnapshotCollector
import com.juan.habitos.data.remote.*
import com.juan.habitos.domain.model.*
import com.juan.habitos.domain.repository.DeviceIdentityLocalStore
import com.juan.habitos.domain.repository.DeviceSessionRepository
import com.juan.habitos.domain.repository.ProfileLocalStore
import java.lang.reflect.Proxy
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

private class WorkProfileStore : ProfileLocalStore {
    override val profile = MutableStateFlow<Profile?>(Profile("Child", "fox", 9, id = "profile-1"))
    override val onboardingComplete = MutableStateFlow(true)
    override suspend fun save(profile: Profile) { this.profile.value = profile }
    override suspend fun completeOnboarding() { onboardingComplete.value = true }
}

private class WorkSessionStore : DeviceSessionRepository {
    override val session = MutableStateFlow(DeviceSession(mode = DeviceMode.CHILD))
    override val adultAccessToken = MutableStateFlow<String?>(null)
    override suspend fun setMode(mode: DeviceMode) { session.value = session.value.copy(mode = mode) }
    override suspend fun authenticateAdult(email: String) {
        val currentMode = session.value.mode
        session.value = session.value.copy(
            mode = if (currentMode == DeviceMode.CHILD) DeviceMode.CHILD else DeviceMode.ADULT,
            adultEmail = email,
            adultAuthenticated = true,
        )
    }
    override suspend fun addLinkedProfile(profileKey: String) = Unit
    override suspend fun saveAdultAccessToken(token: String) = Unit
    override suspend fun clearAdultAuthentication() = Unit
}

private class WorkIdentityStore : DeviceIdentityLocalStore {
    override val identity = MutableStateFlow(DeviceIdentity("installation", "device-1", "profile-1"))
    override val credentials = MutableStateFlow(DeviceCredentials(accessToken = "token-1"))
    override suspend fun getOrCreateInstallationId() = "installation"
    override suspend fun saveBootstrap(token: String, expiresAt: String) = Unit
    override suspend fun clearBootstrap() = Unit
    override suspend fun saveAuthenticatedLink(profileId: String, deviceId: String, accessToken: String) {
        identity.value = identity.value.copy(profileId = profileId, deviceId = deviceId)
        credentials.value = DeviceCredentials(accessToken = accessToken)
    }
    override suspend fun clearDeviceAccessToken() { credentials.value = DeviceCredentials() }
}

private class WorkQueueStore : PendingUsageSnapshotStore {
    var queue = UsageSnapshotQueue()
    override suspend fun load(profileId: String) = queue
    override suspend fun update(profileId: String, transform: (UsageSnapshotQueue) -> UsageSnapshotQueue) = transform(queue).also { queue = it }
}

private class RecordingScheduler : UsageWorkScheduler {
    var scheduled = 0
    var cancelled = 0
    override fun ensureScheduled() { scheduled++ }
    override fun cancel() { cancelled++ }
}

private class WorkAuthorization : RequestAuthorization {
    override val principal = RequestPrincipal.DEVICE
    override suspend fun <T> execute(request: suspend (authorization: String) -> T) = request("Bearer token")
}

@Suppress("UNCHECKED_CAST")
private fun workApi(handler: (String, Array<out Any?>) -> Any?): HabitsApi = Proxy.newProxyInstance(
    HabitsApi::class.java.classLoader, arrayOf(HabitsApi::class.java),
) { _, method, arguments -> handler(method.name, arguments.orEmpty()) } as HabitsApi

private fun workRequest() = UsageSnapshotRequest(
    snapshotId = "snapshot-1", capturedAt = "2026-10-16T20:00:00Z", date = "2026-10-16",
    periodStartAt = "2026-10-16T03:00:00Z", periodEndAt = "2026-10-16T20:00:00Z",
    timezone = "America/Argentina/Buenos_Aires", coverageStatus = "UNKNOWN",
    totalUsageMinutes = 10, sessionCount = 1, nightUsageMinutes = 0, maxSessionMinutes = 10, unlockCount = 1,
    applications = emptyList(),
    metricStatuses = UsageMetricStatusesDto("MEASURED", "MEASURED", "MEASURED", "MEASURED", "MEASURED", "MEASURED"),
    nightWindow = null,
)

private fun workRead() = DailyUsageReadDto(
    id = "usage-1", profileId = "profile-1", date = "2026-10-16",
    totalUsageMinutes = 10, sessionCount = 1, nightUsageMinutes = 0,
    maxSessionMinutes = 10, unlockCount = 1, applications = emptyList(),
    metricStatuses = UsageMetricStatusesDto("MEASURED", "MEASURED", "MEASURED", "MEASURED", "MEASURED", "MEASURED"),
    coverageStatus = "UNKNOWN", periodStartAt = "2026-10-16T03:00:00Z",
    periodEndAt = "2026-10-16T20:00:00Z", timezone = "America/Argentina/Buenos_Aires",
    durationUnit = "MINUTES", measurementMethod = "ANDROID_USAGE_EVENTS",
    calculationVersion = "android-collector-1.2", nightWindow = null,
    periodsUniform = true, sourceCount = 1,
    createdAt = "2026-10-16T20:00:00Z", updatedAt = "2026-10-16T20:00:00Z",
)

private fun forbidden() = HttpException(
    Response.error<Unit>(403, ResponseBody.create(MediaType.parse("application/json"), "{\"detail\":\"device disabled\"}"))
)

private fun monitoringForbidden() = HttpException(
    Response.error<Unit>(403, ResponseBody.create(MediaType.parse("application/json"), "{\"detail\":\"monitoring consent required\"}"))
)

private fun workCoordinator(
    profiles: WorkProfileStore,
    identity: WorkIdentityStore,
    queue: WorkQueueStore,
    api: HabitsApi = workApi { _, _ -> error("not expected") },
) = UsageSyncCoordinator(
    profiles, identity, UsageSnapshotCollector { _, _ -> workRequest() }, { true }, api,
    WorkAuthorization(), queue, { Instant.parse("2026-10-16T20:00:00Z").toEpochMilli() },
)

class UsageSyncWorkTest {
    @Test fun `temporary adult authentication preserves child scheduling and pending queue`() = runTest {
        val profiles = WorkProfileStore()
        val session = WorkSessionStore()
        val identity = WorkIdentityStore()
        val queue = WorkQueueStore().apply {
            this.queue = UsageSnapshotQueue(entries = listOf(PendingUsageSnapshot("profile-1", workRequest())))
        }
        val scheduler = RecordingScheduler()
        val controller = UsageWorkController(session, profiles, identity, { true }, scheduler, workCoordinator(profiles, identity, queue))
        val before = queue.queue

        session.authenticateAdult("adult@example.com")
        controller.reconcile()

        assertEquals(DeviceMode.CHILD, session.session.value.mode)
        assertEquals(1, scheduler.scheduled)
        assertEquals(0, scheduler.cancelled)
        assertEquals(before, queue.queue)
        assertEquals("token-1", identity.credentials.value.accessToken)
    }

    @Test fun `only eligible child configuration keeps periodic work scheduled`() = runTest {
        val profiles = WorkProfileStore()
        val session = WorkSessionStore()
        val identity = WorkIdentityStore()
        val scheduler = RecordingScheduler()
        var permission = true
        val controller = UsageWorkController(session, profiles, identity, { permission }, scheduler, workCoordinator(profiles, identity, WorkQueueStore()))

        controller.reconcile()
        assertEquals(1, scheduler.scheduled)

        session.setMode(DeviceMode.ADULT)
        controller.reconcile()
        profiles.profile.value = profiles.profile.value!!.copy(id = "profile-2")
        session.setMode(DeviceMode.CHILD)
        controller.reconcile()
        profiles.profile.value = profiles.profile.value!!.copy(id = "profile-1")
        permission = false
        controller.reconcile()

        assertEquals(3, scheduler.cancelled)
        assertEquals(1, scheduler.scheduled)
    }

    @Test fun `authorization pause cancels work and only a new credential permits scheduling`() = runTest {
        val profiles = WorkProfileStore()
        val session = WorkSessionStore()
        val identity = WorkIdentityStore()
        val queue = WorkQueueStore()
        val scheduler = RecordingScheduler()
        val api = workApi { name, _ -> if (name == "postUsageSnapshot") throw forbidden() else error("Unexpected $name") }
        val sync = workCoordinator(profiles, identity, queue, api)
        val controller = UsageWorkController(session, profiles, identity, { true }, scheduler, sync)

        val paused = sync.synchronize()
        assertEquals(UsageAuthorizationBlockReason.DEVICE_DISABLED, paused.authorizationBlockReason)
        controller.reconcile()
        assertEquals(1, scheduler.cancelled)
        assertEquals(0, scheduler.scheduled)

        identity.credentials.value = DeviceCredentials(accessToken = "token-2")
        controller.reconcile()
        assertEquals(1, scheduler.scheduled)
    }

    @Test fun `new adult consent resumes work paused only for missing monitoring authorization`() = runTest {
        val profiles = WorkProfileStore()
        val session = WorkSessionStore()
        val identity = WorkIdentityStore()
        val queue = WorkQueueStore().apply {
            this.queue = UsageSnapshotQueue(entries = listOf(
                PendingUsageSnapshot(
                    "profile-1",
                    workRequest(),
                    state = UsageQueueEntryState.AUTHORIZATION_BLOCKED,
                    authorizationBlockReason = UsageAuthorizationBlockReason.MONITORING_NOT_AUTHORIZED,
                    blockedCredentialFingerprint = "existing-token",
                ),
            ))
        }
        val scheduler = RecordingScheduler()
        val controller = UsageWorkController(session, profiles, identity, { true }, scheduler, workCoordinator(profiles, identity, queue))

        controller.resumeAfterMonitoringAuthorization("profile-1")

        assertEquals(UsageQueueEntryState.PENDING, queue.queue.entries.single().state)
        assertEquals("snapshot-1", queue.queue.entries.single().request.snapshotId)
        assertEquals(1, scheduler.scheduled)
    }

    @Test fun `monitoring pause remains scheduled and worker reconciles remote consent after restart`() = runTest {
        val profiles = WorkProfileStore()
        val session = WorkSessionStore()
        val identity = WorkIdentityStore()
        val queue = WorkQueueStore()
        val scheduler = RecordingScheduler()
        var authorized = false
        val sent = mutableListOf<UsageSnapshotRequest>()
        val api = workApi { name, args ->
            if (name != "postUsageSnapshot") error("Unexpected $name")
            sent += args[2] as UsageSnapshotRequest
            if (!authorized) throw monitoringForbidden()
            UsageWriteResultDto("created", workRead())
        }
        val sync = workCoordinator(profiles, identity, queue, api)
        val controller = UsageWorkController(session, profiles, identity, { true }, scheduler, sync)

        assertEquals(UsageSyncStatus.AUTHORIZATION_PAUSED, sync.synchronize().status)
        controller.reconcile()
        assertEquals(1, scheduler.scheduled)
        assertEquals(0, scheduler.cancelled)

        authorized = true
        assertEquals(UsageSyncStatus.SYNCED, controller.synchronizeFromWorker()?.status)
        assertEquals(2, sent.size)
        assertEquals(sent[0], sent[1])
        assertTrue(queue.queue.entries.isEmpty())
    }
}

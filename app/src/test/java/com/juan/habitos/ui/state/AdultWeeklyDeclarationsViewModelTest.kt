package com.juan.habitos.ui.state

import com.juan.habitos.domain.model.AdultWeeklyDeclaration
import com.juan.habitos.domain.model.WeeklyDeclarationData
import com.juan.habitos.domain.model.WeeklyDeclarationDevice
import com.juan.habitos.domain.model.WeeklyDeclarationDraft
import com.juan.habitos.domain.repository.AdultAuthenticationRequiredException
import com.juan.habitos.domain.repository.AdultAuthorizationException
import com.juan.habitos.domain.repository.AdultAuthorizationFailureReason
import com.juan.habitos.domain.repository.AdultWeeklyDeclarationRepository
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeWeeklyDeclarationRepository : AdultWeeklyDeclarationRepository {
    val data = mutableMapOf<String, WeeklyDeclarationData>()
    var loadFailure: Exception? = null
    var createFailure: Exception? = null
    var revokeFailure: Exception? = null
    var createCalls = 0
    var revokeCalls = 0
    var lastProfileId: String? = null
    var lastDraft: WeeklyDeclarationDraft? = null

    override suspend fun load(profileId: String): WeeklyDeclarationData {
        lastProfileId = profileId
        loadFailure?.let { throw it }
        return data[profileId] ?: WeeklyDeclarationData(emptyList(), emptyList())
    }

    override suspend fun create(profileId: String, draft: WeeklyDeclarationDraft): AdultWeeklyDeclaration {
        createCalls++
        lastProfileId = profileId
        lastDraft = draft
        createFailure?.let { throw it }
        return weeklyDeclaration(
            id = "created-${createCalls}",
            profileId = profileId,
            deviceId = draft.deviceId,
            timeZone = draft.timeZone,
            from = draft.effectiveFrom,
            to = draft.effectiveTo,
            assignment = draft.assignmentVerified,
            shared = draft.sharedPhone,
            context = draft.contextDeclared,
        )
    }

    override suspend fun revoke(profileId: String, declarationId: String): AdultWeeklyDeclaration {
        revokeCalls++
        lastProfileId = profileId
        revokeFailure?.let { throw it }
        val existing = data[profileId]!!.declarations.first { it.id == declarationId }
        return existing.copy(
            revokedAt = Instant.parse("2026-11-25T16:00:00Z"),
            revokedEffectiveDate = LocalDate.parse("2026-11-25"),
        )
    }
}

private fun weeklyDeclaration(
    id: String = "declaration-1",
    profileId: String = "profile-1",
    deviceId: String = "device-1",
    timeZone: String = "America/Argentina/Buenos_Aires",
    from: LocalDate = LocalDate.parse("2026-11-25"),
    to: LocalDate? = null,
    assignment: Boolean = true,
    shared: Boolean = false,
    context: Boolean = false,
    revoked: Boolean = false,
) = AdultWeeklyDeclaration(
    id = id,
    profileId = profileId,
    deviceId = deviceId,
    revision = 1,
    timeZone = timeZone,
    effectiveFrom = from,
    effectiveTo = to,
    assignmentVerified = assignment,
    sharedPhone = shared,
    contextDeclared = context,
    createdAt = Instant.parse("2026-11-25T15:30:00Z"),
    revokedAt = if (revoked) Instant.parse("2026-11-25T16:00:00Z") else null,
    revokedEffectiveDate = if (revoked) LocalDate.parse("2026-11-25") else null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class AdultWeeklyDeclarationsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val clock = Clock.fixed(Instant.parse("2026-11-25T15:30:00Z"), ZoneOffset.UTC)

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `missing consent explains actual blocker without claiming missing timezone`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            loadFailure = AdultAuthorizationException(AdultAuthorizationFailureReason.MONITORING_NOT_ACTIVE)
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()
        val state = viewModel.state.value
        assertTrue(state.accessDenied)
        assertTrue(state.errorMessage!!.contains("consentimiento de monitoreo"))
        assertFalse(state.loaded)
        assertFalse(state.canShowAvailability)
        assertFalse(state.missingVerifiedTimeZone)
        assertFalse(state.adultAuthenticationRequired)
    }

    @Test fun `representative verification failure is distinct from consent failure`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            loadFailure = AdultAuthorizationException(AdultAuthorizationFailureReason.VERIFIED_PROFILE_REQUIRED)
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.errorMessage!!.contains("aprobación como adulto responsable"))
        assertFalse(viewModel.state.value.missingVerifiedTimeZone)
    }

    @Test fun `missing timezone warning requires a successful load and disappears after usage arrives`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(emptyList(), listOf(WeeklyDeclarationDevice("device-1", "ANDROID", null, null)))
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        assertFalse(viewModel.state.value.missingVerifiedTimeZone)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.missingVerifiedTimeZone)
        repository.loadFailure = IOException("offline")
        viewModel.refresh()
        advanceUntilIdle()
        assertFalse(viewModel.state.value.canShowAvailability)
        assertFalse(viewModel.state.value.missingVerifiedTimeZone)
        repository.loadFailure = null
        repository.data["profile-1"] = WeeklyDeclarationData(emptyList(), listOf(WeeklyDeclarationDevice("device-1", "ANDROID", "America/Argentina/Buenos_Aires", clock.instant())))
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.canShowAvailability)
        assertFalse(viewModel.state.value.missingVerifiedTimeZone)
    }

    @Test fun `form requires explicit device and three explicit answers including false`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(
                emptyList(),
                listOf(WeeklyDeclarationDevice("device-1", "ANDROID", "Asia/Tokyo", Instant.parse("2026-11-25T15:00:00Z"))),
            )
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()

        viewModel.beginCreate()
        assertFalse(requireNotNull(viewModel.state.value.form).complete)
        viewModel.save()
        advanceUntilIdle()
        assertEquals(0, repository.createCalls)

        viewModel.device("device-1")
        assertEquals(LocalDate.parse("2026-11-26"), viewModel.state.value.form?.effectiveFrom)
        assertNull(viewModel.state.value.form?.effectiveTo)
        viewModel.assignmentVerified(false)
        viewModel.sharedPhone(false)
        viewModel.contextDeclared(false)
        assertTrue(requireNotNull(viewModel.state.value.form).complete)
        viewModel.save()
        viewModel.save()
        advanceUntilIdle()

        assertEquals(1, repository.createCalls)
        val draft = requireNotNull(repository.lastDraft)
        assertFalse(draft.assignmentVerified)
        assertFalse(draft.sharedPhone)
        assertFalse(draft.contextDeclared)
        assertEquals("Asia/Tokyo", draft.timeZone)
        assertEquals(LocalDate.parse("2026-11-26"), draft.effectiveFrom)
        assertNull(draft.effectiveTo)
        assertNull(viewModel.state.value.form)
        assertEquals(WeeklyDeclarationStatus.CURRENT, viewModel.state.value.current?.status)
    }

    @Test fun `device without usage-series timezone cannot be selected or submitted`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(emptyList(), listOf(WeeklyDeclarationDevice("device-1", "ANDROID", null, null)))
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()

        viewModel.beginCreate()
        viewModel.device("device-1")
        viewModel.assignmentVerified(true)
        viewModel.sharedPhone(false)
        viewModel.contextDeclared(false)
        viewModel.save()
        advanceUntilIdle()

        assertNull(viewModel.state.value.form?.selectedDeviceId)
        assertEquals(0, repository.createCalls)
    }

    @Test fun `GET result separates current declaration from retained history`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(
                listOf(
                    weeklyDeclaration(id = "current", from = LocalDate.parse("2026-11-25")),
                    weeklyDeclaration(id = "old", from = LocalDate.parse("2026-11-10"), to = LocalDate.parse("2026-11-16")),
                    weeklyDeclaration(id = "revoked", revoked = true),
                ),
                listOf(WeeklyDeclarationDevice("device-1", "ANDROID", "America/Argentina/Buenos_Aires", clock.instant())),
            )
        }

        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()

        assertEquals("current", viewModel.state.value.current?.declarationId)
        assertEquals(setOf(WeeklyDeclarationStatus.EXPIRED, WeeklyDeclarationStatus.REVOKED), viewModel.state.value.history.map { it.status }.toSet())
        viewModel.beginCreate()
        assertNull(viewModel.state.value.form)
    }

    @Test fun `upcoming open declaration blocks another declaration to prevent overlap`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(
                listOf(weeklyDeclaration(id = "upcoming", from = LocalDate.parse("2026-11-26"))),
                listOf(WeeklyDeclarationDevice("device-1", "ANDROID", "America/Argentina/Buenos_Aires", clock.instant())),
            )
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.hasOpenDeclaration)
        assertEquals(WeeklyDeclarationStatus.UPCOMING, viewModel.state.value.history.single().status)
        viewModel.beginCreate()
        assertNull(viewModel.state.value.form)
        assertEquals(0, repository.createCalls)
    }

    @Test fun `revocation is single-flight and keeps record in history`() = runTest(dispatcher) {
        val current = weeklyDeclaration()
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(
                listOf(current),
                listOf(WeeklyDeclarationDevice("device-1", "ANDROID", current.timeZone, clock.instant())),
            )
        }
        val viewModel = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        advanceUntilIdle()

        viewModel.requestRevoke(current.id)
        viewModel.confirmRevoke()
        viewModel.confirmRevoke()
        advanceUntilIdle()

        assertEquals(1, repository.revokeCalls)
        assertNull(viewModel.state.value.current)
        assertEquals(WeeklyDeclarationStatus.REVOKED, viewModel.state.value.history.single().status)
        assertEquals(LocalDate.parse("2026-11-25"), viewModel.state.value.history.single().revokedEffectiveDate)
        assertTrue(requireNotNull(viewModel.state.value.successMessage).contains("historial"))
    }

    @Test fun `network authentication and authorization errors remain distinct`() = runTest(dispatcher) {
        val offline = FakeWeeklyDeclarationRepository().apply { loadFailure = IOException("offline secret") }
        val offlineVm = AdultWeeklyDeclarationsViewModel(offline, "profile-1", false, clock)
        advanceUntilIdle()
        assertEquals("No pudimos consultar las declaraciones semanales.", offlineVm.state.value.errorMessage)

        val expired = FakeWeeklyDeclarationRepository().apply { loadFailure = AdultAuthenticationRequiredException() }
        val expiredVm = AdultWeeklyDeclarationsViewModel(expired, "profile-1", false, clock)
        advanceUntilIdle()
        assertTrue(expiredVm.state.value.adultAuthenticationRequired)

        val forbidden = FakeWeeklyDeclarationRepository().apply { loadFailure = AdultAuthorizationException() }
        val forbiddenVm = AdultWeeklyDeclarationsViewModel(forbidden, "profile-1", false, clock)
        advanceUntilIdle()
        assertTrue(forbiddenVm.state.value.accessDenied)
        assertFalse(forbiddenVm.state.value.adultAuthenticationRequired)
    }

    @Test fun `profile-specific ViewModels never mix devices or declarations`() = runTest(dispatcher) {
        val repository = FakeWeeklyDeclarationRepository().apply {
            data["profile-1"] = WeeklyDeclarationData(listOf(weeklyDeclaration(profileId = "profile-1")), listOf(WeeklyDeclarationDevice("device-1", "ANDROID", "UTC", clock.instant())))
            data["profile-2"] = WeeklyDeclarationData(emptyList(), listOf(WeeklyDeclarationDevice("device-2", "IOS", "Europe/Madrid", clock.instant())))
        }

        val first = AdultWeeklyDeclarationsViewModel(repository, "profile-1", false, clock)
        val second = AdultWeeklyDeclarationsViewModel(repository, "profile-2", false, clock)
        advanceUntilIdle()

        assertEquals("Dispositivo Android", first.state.value.devices.single().title)
        assertEquals("Dispositivo iOS", second.state.value.devices.single().title)
        assertNull(second.state.value.current)
        assertEquals("profile-2", repository.lastProfileId)
    }
}

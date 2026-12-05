package com.juan.habitos.data.remote

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.juan.habitos.domain.model.DeviceCredentials
import com.juan.habitos.domain.model.WeeklyDeclarationDraft
import com.juan.habitos.domain.repository.AdultAuthenticationRequiredException
import com.juan.habitos.domain.repository.AdultAuthorizationException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class AdultWeeklyDeclarationRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var credentials: TestAdultCredentialStore
    private lateinit var repository: RemoteAdultWeeklyDeclarationRepository
    private val clock = Clock.fixed(Instant.parse("2026-11-25T15:30:00Z"), ZoneOffset.UTC)

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        credentials = TestAdultCredentialStore("adult-jwt")
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create(GsonBuilder().serializeNulls().create()))
            .build().create(HabitsApi::class.java)
        repository = RemoteAdultWeeklyDeclarationRepository(api, AdultRequestAuthorization(credentials), clock)
    }

    @After fun tearDown() { server.shutdown() }

    @Test fun `GET loads history and resolves each active device timezone from its latest usage source`() = runTest {
        server.enqueue(json(declarationListJson()))
        server.enqueue(json(devicesJson()))
        server.enqueue(json(usageJson()))

        val loaded = repository.load(PROFILE_ID)
        val requests = List(3) { server.takeRequest() }

        assertEquals(listOf(2, 1), loaded.declarations.map { it.revision })
        assertEquals("America/Argentina/Buenos_Aires", loaded.declarations.first().timeZone)
        assertEquals(listOf(DEVICE_1, DEVICE_2), loaded.devices.map { it.id })
        assertEquals("America/Argentina/Buenos_Aires", loaded.devices[0].timeZone)
        assertEquals(Instant.parse("2026-11-25T12:00:00Z"), loaded.devices[0].lastCapturedAt)
        assertFalse(loaded.devices[0].f12TimeZoneVerified)
        assertNull(loaded.devices[1].timeZone)
        assertEquals("/api/v1/profiles/$PROFILE_ID/weekly-declarations", requests[0].path)
        assertEquals("/api/v1/profiles/$PROFILE_ID/devices", requests[1].path)
        assertTrue(requests[2].path!!.startsWith("/api/v1/profiles/$PROFILE_ID/usage?"))
        assertTrue(requests[2].path!!.contains("date_from=2026-08-27"))
        assertTrue(requests[2].path!!.contains("date_to=2026-11-26"))
        assertTrue(requests.all { it.getHeader("Authorization") == "Bearer adult-jwt" })
    }

    @Test fun `POST preserves explicit false values device zone and open-ended local period`() = runTest {
        server.enqueue(json(singleDeclarationJson(revision = 3, assignment = false, shared = false, context = false), 201))
        val draft = WeeklyDeclarationDraft(
            DEVICE_1,
            "America/Argentina/Buenos_Aires",
            LocalDate.parse("2026-11-25"),
            null,
            assignmentVerified = false,
            sharedPhone = false,
            contextDeclared = false,
        )

        val saved = repository.create(PROFILE_ID, draft)
        val request = server.takeRequest()
        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject

        assertEquals("POST", request.method)
        assertEquals("/api/v1/profiles/$PROFILE_ID/weekly-declarations", request.path)
        assertEquals("Bearer adult-jwt", request.getHeader("Authorization"))
        assertEquals(DEVICE_1, body["device_id"].asString)
        assertEquals("America/Argentina/Buenos_Aires", body["time_zone"].asString)
        assertEquals("2026-11-25", body["effective_from"].asString)
        assertTrue(body["effective_to"].isJsonNull)
        assertFalse(body["assignment_verified"].asBoolean)
        assertFalse(body["shared_phone"].asBoolean)
        assertFalse(body["context_declared"].asBoolean)
        assertEquals(3, saved.revision)
    }

    @Test fun `repository rejects retroactive date invalid zone and non-week period before HTTP`() {
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                repository.create(PROFILE_ID, WeeklyDeclarationDraft(DEVICE_1, "Not/AZone", LocalDate.parse("2026-11-25"), null, true, false, false))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                repository.create(PROFILE_ID, WeeklyDeclarationDraft(DEVICE_1, "UTC", LocalDate.parse("2026-11-24"), null, true, false, false))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                repository.create(PROFILE_ID, WeeklyDeclarationDraft(DEVICE_1, "UTC", LocalDate.parse("2026-11-25"), LocalDate.parse("2026-12-02"), true, false, false))
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun `DELETE revokes exact declaration under selected profile and retains returned history record`() = runTest {
        server.enqueue(json(singleDeclarationJson(revision = 2, revoked = true)))

        val revoked = repository.revoke(PROFILE_ID, DECLARATION_ID)
        val request = server.takeRequest()

        assertEquals("DELETE", request.method)
        assertEquals("/api/v1/profiles/$PROFILE_ID/weekly-declarations/$DECLARATION_ID", request.path)
        assertEquals("Bearer adult-jwt", request.getHeader("Authorization"))
        assertEquals(LocalDate.parse("2026-11-25"), revoked.revokedEffectiveDate)
        assertEquals(Instant.parse("2026-11-25T16:00:00Z"), revoked.revokedAt)
    }

    @Test fun `401 clears adult session 403 stays authorization error and DeviceBearer is rejected`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        assertTrue(runCatching { repository.load(PROFILE_ID) }.exceptionOrNull() is AdultAuthenticationRequiredException)
        assertNull(credentials.adultAccessToken.value)

        credentials.adultAccessToken.value = "adult-jwt"
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        assertTrue(runCatching { repository.load(PROFILE_ID) }.exceptionOrNull() is AdultAuthorizationException)

        assertThrows(IllegalArgumentException::class.java) {
            RemoteAdultWeeklyDeclarationRepository(
                Retrofit.Builder().baseUrl(server.url("/")).addConverterFactory(GsonConverterFactory.create()).build().create(HabitsApi::class.java),
                DeviceRequestAuthorization(TestDeviceCredentialStore(DeviceCredentials(accessToken = "device-jwt"))),
                clock,
            )
        }
    }

    private fun json(body: String, code: Int = 200) = MockResponse()
        .setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun declarationListJson() = "[${singleDeclarationJson(2)},${singleDeclarationJson(1, revoked = true)}]"

    private fun singleDeclarationJson(
        revision: Int,
        assignment: Boolean = true,
        shared: Boolean = false,
        context: Boolean = true,
        revoked: Boolean = false,
    ) = """{
        "id":"$DECLARATION_ID","profile_id":"$PROFILE_ID","device_id":"$DEVICE_1",
        "created_by_adult_id":"11111111-1111-4111-8111-111111111111","revision":$revision,
        "time_zone":"America/Argentina/Buenos_Aires","effective_from":"2026-11-25","effective_to":null,
        "assignment_verified":$assignment,"shared_phone":$shared,"context_declared":$context,
        "created_at":"2026-11-25T15:30:00Z","revoked_at":${if (revoked) "\"2026-11-25T16:00:00Z\"" else "null"},
        "revoked_effective_date":${if (revoked) "\"2026-11-25\"" else "null"},
        "revoked_by_adult_id":${if (revoked) "\"11111111-1111-4111-8111-111111111111\"" else "null"}
    }"""

    private fun devicesJson() = """[
        {"id":"$DEVICE_1","profile_id":"$PROFILE_ID","installation_id":"hidden-1","platform":"ANDROID","active":true},
        {"id":"$DEVICE_2","profile_id":"$PROFILE_ID","installation_id":"hidden-2","platform":"ANDROID","active":true},
        {"id":"33333333-3333-4333-8333-333333333333","profile_id":"$PROFILE_ID","installation_id":"hidden-3","platform":"ANDROID","active":false}
    ]"""

    private fun usageJson() = """[{
        "id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","profile_id":"$PROFILE_ID","date":"2026-11-25",
        "total_usage_minutes":10,"session_count":1,"night_usage_minutes":0,"last_night_activity_at":null,
        "max_session_minutes":10,"unlock_count":1,"applications":[],
        "metric_statuses":{"total_usage_minutes":"MEASURED","session_count":"MEASURED","night_usage_minutes":"MEASURED","max_session_minutes":"MEASURED","unlock_count":"MEASURED","applications":"MEASURED","last_night_activity_at":"UNAVAILABLE"},
        "coverage_status":"PARTIAL","period_start_at":"2026-11-25T03:00:00Z","period_end_at":"2026-11-25T12:00:00Z",
        "timezone":"America/Argentina/Buenos_Aires","duration_unit":"MINUTES","measurement_method":"ANDROID_USAGE_STATS_AGGREGATES",
        "calculation_version":"android-collector-1.0","night_window":null,"periods_uniform":true,"source_count":2,
        "sources":[
          {"snapshot_id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","device_id":"$DEVICE_1","captured_at":"2026-11-24T10:00:00Z","period_start_at":"2026-11-24T00:00:00Z","period_end_at":"2026-11-24T10:00:00Z","timezone":"UTC","duration_unit":"MINUTES","measurement_method":"ANDROID_USAGE_STATS_AGGREGATES","calculation_version":"android-collector-1.0","coverage_status":"PARTIAL","total_usage_minutes":1,"session_count":1,"night_usage_minutes":0,"last_night_activity_at":null,"max_session_minutes":1,"unlock_count":1,"applications":[],"metric_statuses":{"total_usage_minutes":"MEASURED","session_count":"MEASURED","night_usage_minutes":"MEASURED","max_session_minutes":"MEASURED","unlock_count":"MEASURED","applications":"MEASURED","last_night_activity_at":"UNAVAILABLE"},"night_window":null},
          {"snapshot_id":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","device_id":"$DEVICE_1","captured_at":"2026-11-25T12:00:00Z","period_start_at":"2026-11-25T03:00:00Z","period_end_at":"2026-11-25T12:00:00Z","timezone":"America/Argentina/Buenos_Aires","duration_unit":"MINUTES","measurement_method":"ANDROID_USAGE_STATS_AGGREGATES","calculation_version":"android-collector-1.0","coverage_status":"PARTIAL","total_usage_minutes":10,"session_count":1,"night_usage_minutes":0,"last_night_activity_at":null,"max_session_minutes":10,"unlock_count":1,"applications":[],"metric_statuses":{"total_usage_minutes":"MEASURED","session_count":"MEASURED","night_usage_minutes":"MEASURED","max_session_minutes":"MEASURED","unlock_count":"MEASURED","applications":"MEASURED","last_night_activity_at":"UNAVAILABLE"},"night_window":null}
        ],"created_at":"2026-11-25T12:00:00Z","updated_at":"2026-11-25T12:00:00Z"
    }]"""

    private companion object {
        const val PROFILE_ID = "4ff83bca-72b1-4a9d-b944-b07985053947"
        const val DEVICE_1 = "11111111-2222-4333-8444-555555555555"
        const val DEVICE_2 = "22222222-2222-4222-8222-222222222222"
        const val DECLARATION_ID = "99999999-9999-4999-8999-999999999999"
    }
}

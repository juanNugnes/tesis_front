package com.juan.habitos.data.remote

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.juan.habitos.domain.model.Profile
import com.juan.habitos.domain.repository.ProfileLocalStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class ProfileUpdateHttpTest {
    @Test fun `editing a profile sends only supported fields and retains server active state`() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                // Match the backend ProfileUpdate contract, which forbids extra fields.
                if (body.keySet() != setOf("alias", "age", "avatar")) return MockResponse().setResponseCode(422)
                return MockResponse().setHeader("Content-Type", "application/json").setBody(
                    """{"id":"profile-test","alias":"Updated","age":10,"avatar":"frog","active":false}""",
                )
            }
        }
        server.start()
        try {
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create(GsonBuilder().serializeNulls().create()))
                .build().create(HabitsApi::class.java)
            val original = Profile("Test", "fox", 9, id = "profile-test", active = false, sleepStart = "22:00", sleepEnd = "07:00")
            val local = object : ProfileLocalStore {
                override val profile = MutableStateFlow<Profile?>(original)
                override val onboardingComplete = MutableStateFlow(true)
                override suspend fun save(profile: Profile) { this.profile.value = profile }
                override suspend fun completeOnboarding() { onboardingComplete.value = true }
            }
            val repository = CachedProfileRepository(local, api, AdultRequestAuthorization(TestAdultCredentialStore("local-adult-test")))
            val result = repository.update(original.copy(name = "Updated", age = 10, avatar = "🐸"))
            val request = server.takeRequest()
            assertEquals("PUT", request.method)
            assertEquals("/api/v1/profiles/profile-test", request.path)
            assertEquals("Bearer local-adult-test", request.getHeader("Authorization"))
            assertEquals("Updated", result.name)
            assertEquals(10, result.age)
            assertEquals("🐸", result.avatar)
            assertFalse(result.active)
            assertEquals(original.sleepStart, result.sleepStart)
            assertEquals(original.sleepEnd, result.sleepEnd)
            assertEquals(result, local.profile.value)
        } finally {
            server.shutdown()
        }
    }
}

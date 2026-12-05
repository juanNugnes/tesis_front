package com.juan.habitos

import com.juan.habitos.domain.model.DeviceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileNavigationTest {
    @Test fun `back then adult selection reuses the authenticated session`() {
        assertEquals("adultLink", adultEntryRoute(authenticated = true, hasCredential = true))
    }

    @Test fun `adult entry requests authentication if either the session or credential is missing`() {
        assertEquals("adultAuth", adultEntryRoute(authenticated = false, hasCredential = false))
        assertEquals("adultAuth", adultEntryRoute(authenticated = false, hasCredential = true))
        assertEquals("adultAuth", adultEntryRoute(authenticated = true, hasCredential = false))
    }

    @Test fun `child device without profile opens create or link choice`() {
        assertEquals(CHILD_PROFILE_SETUP_ROUTE, childEntryRoute(profileId = null, onboardingComplete = false))
    }

    @Test fun `create profile choice opens existing onboarding`() {
        assertEquals("profile", childSetupDestination(linkExistingProfile = false))
    }

    @Test fun `link profile choice opens temporary code screen`() {
        assertEquals(DEVICE_PROFILE_LINK_ROUTE, childSetupDestination(linkExistingProfile = true))
    }

    @Test fun `stored profile never opens recovery choice`() {
        assertEquals("profile", childEntryRoute(profileId = "profile-1", onboardingComplete = false))
        assertEquals("child", childEntryRoute(profileId = "profile-1", onboardingComplete = true))
        assertNotEquals(CHILD_PROFILE_SETUP_ROUTE, childEntryRoute(profileId = "profile-1", onboardingComplete = true))
    }

    @Test fun `adult OTP returns to same-device authorization only for a child device`() {
        assertEquals(SAME_DEVICE_MONITORING_ROUTE, postAdultAuthenticationDestination(DeviceMode.CHILD))
        assertEquals("adultLink", postAdultAuthenticationDestination(DeviceMode.ADULT))
        assertEquals("adultLink", postAdultAuthenticationDestination(null))
    }

    @Test fun `real preferences use persisted habits instead of silently falling back to simulation`() {
        // The protected panel uses Adult authorization on either device mode.
        // Missing credentials are handled by the repository/login flow.
        assertTrue(experimentalPmumEnabledFor(flag = true, demoMode = false))
        assertFalse(experimentalPmumEnabledFor(flag = false, demoMode = false))
        assertFalse(experimentalPmumEnabledFor(flag = true, demoMode = true))
        assertFalse(experimentalPmumEnabledFor(flag = false, demoMode = true))
    }
}

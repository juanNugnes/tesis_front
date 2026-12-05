package com.juan.habitos.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OnboardingPermissionDefinitionTest {
    @Test fun `onboarding requests only real required Android capabilities`() {
        assertEquals(3, onboardingPermissionItems.size)
        assertFalse(onboardingPermissionItems.any { "administrador" in it.title.lowercase() })
        assertEquals(
            listOf("Estadísticas de uso", "Mostrar sobre otras apps", "Notificaciones"),
            onboardingPermissionItems.map(PermissionItem::title),
        )
    }
}

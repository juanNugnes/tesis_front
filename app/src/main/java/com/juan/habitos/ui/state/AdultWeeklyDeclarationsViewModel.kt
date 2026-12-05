package com.juan.habitos.ui.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.juan.habitos.domain.model.AdultWeeklyDeclaration
import com.juan.habitos.domain.model.WeeklyDeclarationDevice
import com.juan.habitos.domain.model.WeeklyDeclarationDraft
import com.juan.habitos.domain.repository.AdultAuthenticationRequiredException
import com.juan.habitos.domain.repository.AdultAuthorizationException
import com.juan.habitos.domain.repository.AdultAuthorizationFailureReason
import com.juan.habitos.domain.repository.AdultWeeklyDeclarationRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import retrofit2.HttpException

data class WeeklyDeclarationDeviceUi(
    internal val deviceId: String,
    val title: String,
    val timeZone: String?,
    val lastCapturedAt: Instant?,
    val f12TimeZoneVerified: Boolean,
)

enum class WeeklyDeclarationStatus { CURRENT, UPCOMING, EXPIRED, REVOKED, UNKNOWN }

data class WeeklyDeclarationUiItem(
    internal val declarationId: String,
    val revision: Int,
    val deviceTitle: String,
    val timeZone: String?,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val assignmentVerified: Boolean,
    val sharedPhone: Boolean,
    val contextDeclared: Boolean,
    val status: WeeklyDeclarationStatus,
    val revokedEffectiveDate: LocalDate?,
    val canRevoke: Boolean,
)

data class WeeklyDeclarationFormState(
    val selectedDeviceId: String? = null,
    val assignmentVerified: Boolean? = null,
    val sharedPhone: Boolean? = null,
    val contextDeclared: Boolean? = null,
    val effectiveFrom: LocalDate? = null,
    val effectiveTo: LocalDate? = null,
) {
    val complete: Boolean
        get() = selectedDeviceId != null && assignmentVerified != null && sharedPhone != null &&
            contextDeclared != null && effectiveFrom != null
}

data class AdultWeeklyDeclarationsUiState(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val submitting: Boolean = false,
    val revokingId: String? = null,
    val confirmationId: String? = null,
    val devices: List<WeeklyDeclarationDeviceUi> = emptyList(),
    val current: WeeklyDeclarationUiItem? = null,
    val history: List<WeeklyDeclarationUiItem> = emptyList(),
    val form: WeeklyDeclarationFormState? = null,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val adultAuthenticationRequired: Boolean = false,
    val accessDenied: Boolean = false,
    val demoMode: Boolean = false,
) {
    val canShowAvailability: Boolean
        get() = loaded && !loading && !refreshing && errorMessage == null && !accessDenied && !adultAuthenticationRequired
    val missingVerifiedTimeZone: Boolean
        get() = canShowAvailability && devices.none { it.timeZone != null }
    val hasOpenDeclaration: Boolean
        get() = (listOfNotNull(current) + history).any {
            it.canRevoke && (it.effectiveTo == null || it.status == WeeklyDeclarationStatus.CURRENT || it.status == WeeklyDeclarationStatus.UPCOMING)
        }
}

class AdultWeeklyDeclarationsViewModel(
    private val repository: AdultWeeklyDeclarationRepository,
    private val profileId: String,
    private val demoMode: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) : ViewModel() {
    private val _state = MutableStateFlow(AdultWeeklyDeclarationsUiState(demoMode = demoMode))
    val state = _state.asStateFlow()

    init {
        if (demoMode) _state.update { it.copy(loading = false) } else refresh()
    }

    fun refresh() {
        if (demoMode || _state.value.loading || _state.value.refreshing || _state.value.submitting || _state.value.revokingId != null) return
        val initial = !_state.value.loaded
        _state.update {
            it.copy(
                loading = initial,
                refreshing = !initial,
                errorMessage = null,
                successMessage = null,
                adultAuthenticationRequired = false,
                accessDenied = false,
            )
        }
        viewModelScope.launch {
            try {
                val loaded = repository.load(profileId)
                val devices = loaded.devices.toUiDevices()
                val items = loaded.declarations.toUiItems(devices, clock.instant())
                val currentItem = items.firstOrNull { item -> item.status == WeeklyDeclarationStatus.CURRENT }
                val selected = _state.value.form?.selectedDeviceId
                _state.update {
                    it.copy(
                        loaded = true,
                        loading = false,
                        refreshing = false,
                        devices = devices,
                        current = currentItem,
                        history = items.filterNot { item -> item.declarationId == currentItem?.declarationId },
                        form = it.form?.takeIf { form -> devices.any { device -> device.deviceId == selected && device.timeZone != null } },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                fail(exception, "No pudimos consultar las declaraciones semanales.")
            }
        }
    }

    fun beginCreate() {
        val current = _state.value
        if (demoMode || current.hasOpenDeclaration || current.loading || current.refreshing || current.submitting || current.revokingId != null) return
        _state.update { it.copy(form = WeeklyDeclarationFormState(), errorMessage = null, successMessage = null) }
    }

    fun dismissForm() {
        if (!_state.value.submitting) _state.update { it.copy(form = null) }
    }

    fun device(deviceId: String) {
        val option = _state.value.devices.firstOrNull { it.deviceId == deviceId && it.timeZone != null } ?: return
        val from = LocalDate.now(clock.withZone(ZoneId.of(requireNotNull(option.timeZone))))
        updateForm { copy(selectedDeviceId = deviceId, effectiveFrom = from, effectiveTo = null) }
    }

    fun assignmentVerified(value: Boolean) = updateForm { copy(assignmentVerified = value) }
    fun sharedPhone(value: Boolean) = updateForm { copy(sharedPhone = value) }
    fun contextDeclared(value: Boolean) = updateForm { copy(contextDeclared = value) }

    fun save() {
        val current = _state.value
        val form = current.form ?: return
        if (!form.complete || current.submitting || current.refreshing || current.revokingId != null) return
        val device = current.devices.firstOrNull { it.deviceId == form.selectedDeviceId && it.timeZone != null } ?: return
        val zone = ZoneId.of(requireNotNull(device.timeZone))
        val from = LocalDate.now(clock.withZone(zone))
        val draft = WeeklyDeclarationDraft(
            deviceId = device.deviceId,
            timeZone = zone.id,
            effectiveFrom = from,
            effectiveTo = null,
            assignmentVerified = requireNotNull(form.assignmentVerified),
            sharedPhone = requireNotNull(form.sharedPhone),
            contextDeclared = requireNotNull(form.contextDeclared),
        )
        _state.update {
            it.copy(
                submitting = true,
                form = form.copy(effectiveFrom = draft.effectiveFrom, effectiveTo = draft.effectiveTo),
                errorMessage = null,
                successMessage = null,
            )
        }
        viewModelScope.launch {
            try {
                val saved = repository.create(profileId, draft)
                val declarations = (_state.value.current?.let { listOf(it) }.orEmpty() + _state.value.history)
                    .map(WeeklyDeclarationUiItem::declarationId)
                require(saved.id !in declarations) { "Backend returned an existing declaration id" }
                val savedItem = listOf(saved).toUiItems(_state.value.devices, clock.instant()).single()
                val oldItems = listOfNotNull(_state.value.current) + _state.value.history
                val all = (listOf(savedItem) + oldItems).sortedByDescending(WeeklyDeclarationUiItem::revision)
                val currentItem = all.firstOrNull { item -> item.status == WeeklyDeclarationStatus.CURRENT }
                _state.update {
                    it.copy(
                        submitting = false,
                        form = null,
                        current = currentItem,
                        history = all.filterNot { item -> item.declarationId == currentItem?.declarationId },
                        successMessage = "Declaración semanal registrada.",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                fail(exception, createFailureMessage(exception), submitting = false)
            }
        }
    }

    fun requestRevoke(declarationId: String) {
        val item = (listOfNotNull(_state.value.current) + _state.value.history)
            .firstOrNull { it.declarationId == declarationId && it.canRevoke } ?: return
        if (_state.value.submitting || _state.value.revokingId != null) return
        _state.update { it.copy(confirmationId = item.declarationId, errorMessage = null, successMessage = null) }
    }

    fun cancelRevoke() {
        if (_state.value.revokingId == null) _state.update { it.copy(confirmationId = null) }
    }

    fun confirmRevoke() {
        val id = _state.value.confirmationId ?: return
        if (_state.value.revokingId != null || _state.value.submitting) return
        _state.update { it.copy(revokingId = id, errorMessage = null, successMessage = null) }
        viewModelScope.launch {
            try {
                val revoked = repository.revoke(profileId, id)
                require(revoked.id == id && revoked.revokedAt != null) { "Backend did not confirm revocation" }
                val updated = listOf(revoked).toUiItems(_state.value.devices, clock.instant()).single()
                val all = (listOfNotNull(_state.value.current) + _state.value.history)
                    .map { if (it.declarationId == id) updated else it }
                    .sortedByDescending(WeeklyDeclarationUiItem::revision)
                val currentItem = all.firstOrNull { item -> item.status == WeeklyDeclarationStatus.CURRENT }
                _state.update {
                    it.copy(
                        revokingId = null,
                        confirmationId = null,
                        current = currentItem,
                        history = all.filterNot { item -> item.declarationId == currentItem?.declarationId },
                        successMessage = "Declaración revocada. El historial se conserva.",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                fail(exception, revokeFailureMessage(exception), revoking = false)
            }
        }
    }

    private fun updateForm(transform: WeeklyDeclarationFormState.() -> WeeklyDeclarationFormState) {
        if (_state.value.submitting) return
        _state.update { it.copy(form = it.form?.transform(), errorMessage = null, successMessage = null) }
    }

    private fun fail(
        exception: Exception,
        fallback: String,
        submitting: Boolean = _state.value.submitting,
        revoking: Boolean = _state.value.revokingId != null,
    ) {
        _state.update {
            it.copy(
                loading = false,
                refreshing = false,
                submitting = submitting,
                revokingId = if (revoking) it.revokingId else null,
                confirmationId = if (revoking) it.confirmationId else null,
                errorMessage = when (exception) {
                    is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."
                    is AdultAuthorizationException -> when (exception.reason) {
                        AdultAuthorizationFailureReason.MONITORING_NOT_ACTIVE -> "El consentimiento de monitoreo de este perfil no está activo. Revisalo en Autorización de monitoreo."
                        AdultAuthorizationFailureReason.VERIFIED_PROFILE_REQUIRED -> "Falta la aprobación como adulto responsable de este perfil. Revisá su verificación."
                        else -> "No tenés autorización para administrar declaraciones de este perfil."
                    }
                    else -> fallback
                },
                adultAuthenticationRequired = exception is AdultAuthenticationRequiredException,
                accessDenied = exception is AdultAuthorizationException,
            )
        }
    }

    private fun createFailureMessage(exception: Exception) = when ((exception as? HttpException)?.code()) {
        422 -> "El backend rechazó el dispositivo, la zona horaria o la fecha efectiva. Actualizá la información."
        503 -> "El backend no pudo guardar la declaración. Intentá nuevamente."
        else -> "No pudimos guardar la declaración semanal."
    }

    private fun revokeFailureMessage(exception: Exception) = when ((exception as? HttpException)?.code()) {
        404 -> "La declaración ya no está disponible. Actualizá el historial."
        409 -> "La declaración no puede revocarse porque no tiene una zona horaria auditable."
        503 -> "El backend no pudo revocar la declaración. Intentá nuevamente."
        else -> "No pudimos revocar la declaración semanal."
    }
}

private fun List<WeeklyDeclarationDevice>.toUiDevices(): List<WeeklyDeclarationDeviceUi> {
    val totals = groupingBy { it.platform.uppercase() }.eachCount()
    val positions = mutableMapOf<String, Int>()
    return map { device ->
        val platform = device.platform.uppercase()
        val position = (positions[platform] ?: 0) + 1
        positions[platform] = position
        val base = when (platform) {
            "ANDROID" -> "Dispositivo Android"
            "IOS" -> "Dispositivo iOS"
            else -> "Dispositivo móvil"
        }
        WeeklyDeclarationDeviceUi(
            device.id,
            if ((totals[platform] ?: 0) > 1) "$base $position" else base,
            device.timeZone,
            device.lastCapturedAt,
            device.f12TimeZoneVerified,
        )
    }
}

private fun List<AdultWeeklyDeclaration>.toUiItems(
    devices: List<WeeklyDeclarationDeviceUi>,
    now: Instant,
): List<WeeklyDeclarationUiItem> = sortedByDescending(AdultWeeklyDeclaration::revision).map { declaration ->
    val today = declaration.timeZone?.let { zone -> now.atZone(ZoneId.of(zone)).toLocalDate() }
    val revoked = declaration.revokedAt != null
    val status = when {
        revoked -> WeeklyDeclarationStatus.REVOKED
        today == null -> WeeklyDeclarationStatus.UNKNOWN
        today.isBefore(declaration.effectiveFrom) -> WeeklyDeclarationStatus.UPCOMING
        declaration.effectiveTo != null && today.isAfter(declaration.effectiveTo) -> WeeklyDeclarationStatus.EXPIRED
        declaration.revokedEffectiveDate != null && !today.isBefore(declaration.revokedEffectiveDate) -> WeeklyDeclarationStatus.REVOKED
        else -> WeeklyDeclarationStatus.CURRENT
    }
    WeeklyDeclarationUiItem(
        declarationId = declaration.id,
        revision = declaration.revision,
        deviceTitle = devices.firstOrNull { it.deviceId == declaration.deviceId }?.title ?: "Dispositivo vinculado",
        timeZone = declaration.timeZone,
        effectiveFrom = declaration.effectiveFrom,
        effectiveTo = declaration.effectiveTo,
        assignmentVerified = declaration.assignmentVerified,
        sharedPhone = declaration.sharedPhone,
        contextDeclared = declaration.contextDeclared,
        status = status,
        revokedEffectiveDate = declaration.revokedEffectiveDate,
        canRevoke = !revoked,
    )
}

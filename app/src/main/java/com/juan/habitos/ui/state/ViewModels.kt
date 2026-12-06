package com.juan.habitos.ui.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.juan.habitos.domain.model.*
import com.juan.habitos.domain.repository.*
import com.juan.habitos.data.mock.AdultDashboardDemoFixture
import com.juan.habitos.data.mock.dashboardDemoFixture
import com.juan.habitos.ui.components.resolveApplicationDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

data class ProfileUiState(
    val name: String = "",
    val avatar: String? = null,
    val age: Int? = null,
    val schoolSchedules: Set<SchoolSchedule> = emptySet(),
    val sleepStart: String = "22:00",
    val sleepEnd: String = "07:00",
    val submitting: Boolean = false,
    val profileCreatedDevicePending: Boolean = false,
    val errorMessage: String? = null,
) {
    val sleepScheduleValid get() = isValidScheduleTime(sleepStart) && isValidScheduleTime(sleepEnd) && sleepStart != sleepEnd
    val valid get() = name.trim().isNotEmpty() && avatar != null && age in 6..12 && schoolSchedules.isNotEmpty() && sleepScheduleValid
}
class ProfileViewModel(
    private val repository: ProfileRepository,
    private val deviceRepository: DeviceRepository? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(ProfileUiState()); val state = _state.asStateFlow()
    init {
        if (deviceRepository != null) viewModelScope.launch {
            repository.profile.first()?.takeIf { it.id != null }?.let { profile ->
                _state.update {
                    it.copy(
                        name = profile.name,
                        avatar = profile.avatar,
                        age = profile.age,
                        schoolSchedules = profile.schoolSchedules,
                        sleepStart = profile.sleepStart ?: it.sleepStart,
                        sleepEnd = profile.sleepEnd ?: it.sleepEnd,
                        profileCreatedDevicePending = true,
                    )
                }
            }
        }
    }
    fun setName(value: String) { _state.update { it.copy(name = value, errorMessage = null) } }
    fun selectAvatar(value: String) { _state.update { it.copy(avatar = value, errorMessage = null) } }
    fun selectAge(value: Int) { if (value in 6..12) _state.update { it.copy(age = value, errorMessage = null) } }
    fun toggleSchoolSchedule(value: SchoolSchedule) { _state.update { it.copy(schoolSchedules = if (value in it.schoolSchedules) it.schoolSchedules - value else it.schoolSchedules + value, errorMessage = null) } }
    fun sleepStart(value: String) { _state.update { it.copy(sleepStart = value, errorMessage = null) } }
    fun sleepEnd(value: String) { _state.update { it.copy(sleepEnd = value, errorMessage = null) } }
    fun save(onSaved: () -> Unit) = persist(remote = false, onSaved)
    fun create(onCreated: () -> Unit) = persist(remote = true, onCreated)

    private fun persist(remote: Boolean, onSuccess: () -> Unit) {
        val current = state.value
        if (!current.valid || current.submitting) return
        val profile = Profile(
            name = current.name.trim(),
            avatar = current.avatar!!,
            age = current.age!!,
            schoolSchedules = current.schoolSchedules,
            sleepStart = current.sleepStart,
            sleepEnd = current.sleepEnd,
        )
        _state.update { it.copy(submitting = true, errorMessage = null) }
        viewModelScope.launch {
            var profileCreated = false
            try {
                if (remote) {
                    val pending = deviceRepository?.let { repository.profile.first()?.takeIf { cached -> cached.id != null } }
                    val created = pending ?: repository.create(profile)
                    profileCreated = true
                    val profileId = requireNotNull(created.id) { "Backend profile response did not include id" }
                    deviceRepository?.registerDevice(profileId)
                } else {
                    repository.save(profile)
                }
                _state.update { it.copy(submitting = false, profileCreatedDevicePending = false) }
                onSuccess()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val devicePending = remote && deviceRepository != null && (profileCreated || repository.profile.first()?.id != null)
                val message = when {
                    devicePending && exception is DeviceLinkException && exception.reason == DeviceLinkFailureReason.BOOTSTRAP_EXPIRED ->
                        "La autorización para registrar este dispositivo venció. El perfil quedó guardado."
                    devicePending && exception is DeviceLinkException && exception.reason == DeviceLinkFailureReason.INSTALLATION_CONFLICT ->
                        "No pudimos registrar este dispositivo para el perfil."
                    devicePending ->
                        "El perfil se creó, pero no pudimos registrar este dispositivo. Revisá la conexión e intentá nuevamente."
                    else -> "No pudimos guardar el perfil. Revisá la conexión e intentá nuevamente."
                }
                _state.update { it.copy(submitting = false, profileCreatedDevicePending = devicePending, errorMessage = message) }
            }
        }
    }
}

data class ProfileScheduleUiState(
    val profile: Profile? = null,
    val saved: Boolean = false,
    val submitting: Boolean = false,
    val errorMessage: String? = null,
    val deviceAuthenticationRequired: Boolean = false,
    val adultAuthenticationRequired: Boolean = false,
) {
    val valid: Boolean get() = profile?.let {
        listOf(it.schoolStart, it.schoolEnd, it.sleepStart, it.sleepEnd).all(::isValidScheduleTime) &&
            it.schoolStart != it.schoolEnd && it.sleepStart != it.sleepEnd
    } == true
}
class ProfileScheduleViewModel(
    private val repository: ProfileRepository,
    private val demoMode: Boolean,
) : ViewModel() {
    private val _state = MutableStateFlow(ProfileScheduleUiState()); val state = _state.asStateFlow()
    init {
        viewModelScope.launch {
            val cached = repository.profile.first()
            cached?.let(::showProfile)
            if (!demoMode && cached?.id != null) {
                try {
                    repository.refreshSettings()?.let(::showProfile)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    _state.update { it.copy(
                        errorMessage = when (exception) { is DeviceAuthenticationRequiredException -> "Este dispositivo necesita volver a vincularse."; is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."; else -> "No pudimos actualizar los horarios. Podés seguir usando los datos guardados." },
                        deviceAuthenticationRequired = exception is DeviceAuthenticationRequiredException,
                        adultAuthenticationRequired = exception is AdultAuthenticationRequiredException,
                    ) }
                }
            }
        }
    }
    fun schoolStart(value: String) = update { copy(schoolStart = value.take(5)) }
    fun schoolEnd(value: String) = update { copy(schoolEnd = value.take(5)) }
    fun sleepStart(value: String) = update { copy(sleepStart = value.take(5)) }
    fun sleepEnd(value: String) = update { copy(sleepEnd = value.take(5)) }
    fun save() {
        val current = state.value
        val profile = current.profile ?: return
        if (!current.valid || current.submitting) return
        viewModelScope.launch {
            _state.update { it.copy(submitting = true, saved = false, errorMessage = null) }
            try {
                val saved = if (demoMode) {
                    repository.save(profile)
                    profile
                } else {
                    repository.updateSettings(profile)
                }
                showProfile(saved, saved = true)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                _state.update { it.copy(
                    submitting = false,
                    saved = false,
                    errorMessage = when (exception) { is DeviceAuthenticationRequiredException -> "Este dispositivo necesita volver a vincularse."; is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."; else -> "No pudimos guardar los horarios. Intentá nuevamente." },
                    deviceAuthenticationRequired = exception is DeviceAuthenticationRequiredException,
                    adultAuthenticationRequired = exception is AdultAuthenticationRequiredException,
                ) }
            }
        }
    }
    fun consumeSaved() { _state.update { it.copy(saved = false) } }
    private fun showProfile(profile: Profile, saved: Boolean = false) {
        _state.value = ProfileScheduleUiState(
            profile = profile.copy(
                schoolStart = displayScheduleTime(profile.schoolStart),
                schoolEnd = displayScheduleTime(profile.schoolEnd),
                sleepStart = displayScheduleTime(profile.sleepStart),
                sleepEnd = displayScheduleTime(profile.sleepEnd),
            ),
            saved = saved,
        )
    }
    private fun update(transform: Profile.() -> Profile) { _state.update { current -> current.copy(profile = current.profile?.transform(), saved = false, errorMessage = null) } }
}
private fun displayScheduleTime(value: String?): String? = value?.trim()?.split(":")?.takeIf { it.size >= 2 }?.let { "${it[0]}:${it[1]}" }
private fun isValidScheduleTime(value: String?): Boolean { val parts = value?.split(":") ?: return false; if (parts.size != 2 || parts.any { it.length != 2 }) return false; val hour = parts[0].toIntOrNull() ?: return false; val minute = parts[1].toIntOrNull() ?: return false; return hour in 0..23 && minute in 0..59 }

data class PinUiState(val digits: String = "", val error: Boolean = false)
class PinViewModel(private val pinStore: PinStore) : ViewModel() {
    private val _state = MutableStateFlow(PinUiState()); val state = _state.asStateFlow()
    fun digit(value: Int, create: Boolean, onComplete: () -> Unit) { if (_state.value.digits.length < 4) { val pin = _state.value.digits + value; _state.value = PinUiState(pin); if (pin.length == 4) viewModelScope.launch { if (create) { pinStore.save(pin); onComplete() } else if (pinStore.verify(pin)) onComplete() else _state.value = PinUiState(error = true) } } }
    fun delete() { _state.update { it.copy(digits = it.digits.dropLast(1), error = false) } }
    fun clear() { _state.value = PinUiState() }
}

data class ChangePinUiState(
    val currentPin: String = "",
    val newPin: String = "",
    val confirmation: String = "",
    val submitting: Boolean = false,
    val saved: Boolean = false,
    val errorMessage: String? = null,
) {
    val canSubmit: Boolean
        get() = currentPin.length == 4 && newPin.length == 4 && confirmation.length == 4 && !submitting
}

class ChangePinViewModel(private val pinStore: PinStore) : ViewModel() {
    private val _state = MutableStateFlow(ChangePinUiState())
    val state = _state.asStateFlow()

    fun currentPin(value: String) = updatePin { copy(currentPin = value) }
    fun newPin(value: String) = updatePin { copy(newPin = value) }
    fun confirmation(value: String) = updatePin { copy(confirmation = value) }

    fun save() {
        val current = _state.value
        if (current.submitting) return
        val error = when {
            current.currentPin.length != 4 || current.newPin.length != 4 || current.confirmation.length != 4 ->
                "Ingresá los tres PIN de cuatro dígitos."
            current.newPin != current.confirmation -> "El PIN nuevo y su confirmación no coinciden."
            current.newPin == current.currentPin -> "El PIN nuevo debe ser diferente del actual."
            else -> null
        }
        if (error != null) {
            _state.value = current.copy(saved = false, errorMessage = error)
            return
        }
        _state.value = current.copy(submitting = true, saved = false, errorMessage = null)
        viewModelScope.launch {
            try {
                if (!pinStore.verify(current.currentPin)) {
                    _state.value = current.copy(currentPin = "", errorMessage = "El PIN actual no es correcto.")
                    return@launch
                }
                pinStore.save(current.newPin)
                _state.value = ChangePinUiState(saved = true)
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                _state.value = current.copy(submitting = false, saved = false, errorMessage = "No pudimos cambiar el PIN. Intentá nuevamente.")
            }
        }
    }

    private fun updatePin(transform: ChangePinUiState.() -> ChangePinUiState) {
        _state.update { state ->
            val transformed = state.transform()
            transformed.copy(
                currentPin = transformed.currentPin.filter(Char::isDigit).take(4),
                newPin = transformed.newPin.filter(Char::isDigit).take(4),
                confirmation = transformed.confirmation.filter(Char::isDigit).take(4),
                saved = false,
                errorMessage = null,
            )
        }
    }
}

class DeviceModeViewModel(private val repository: DeviceSessionRepository) : ViewModel() {
    fun select(mode: DeviceMode, onSelected: () -> Unit) = viewModelScope.launch { repository.setMode(mode); onSelected() }
}

data class AdultAuthUiState(val email: String = "", val code: String = "", val emailError: Boolean = false, val codeError: Boolean = false, val loading: Boolean = false, val devCode: String? = null, val errorMessage: String? = null)
class AdultAuthViewModel(private val authRepository: AuthRepository, private val sessionRepository: DeviceSessionRepository, private val showDevCode: Boolean = false) : ViewModel() {
    private val _state = MutableStateFlow(AdultAuthUiState()); val state = _state.asStateFlow()
    fun email(value: String) { _state.update { it.copy(email = value.trim(), emailError = false, errorMessage = null) } }
    fun code(value: String) { _state.update { it.copy(code = value.filter(Char::isDigit).take(6), codeError = false, errorMessage = null) } }
    fun requestCode(onSent: () -> Unit) { val email = state.value.email; if (!isValidEmail(email)) { _state.update { it.copy(emailError = true) }; return }; viewModelScope.launch {
        _state.update { it.copy(loading = true, errorMessage = null) }
        try {
            val challenge = authRepository.requestVerificationCode(email)
            _state.update { it.copy(loading = false, devCode = challenge.devCode.takeIf { showDevCode }) }
            onSent()
        } catch (exception: CancellationException) { throw exception }
        catch (_: Exception) { _state.update { it.copy(loading = false, errorMessage = "No pudimos enviar el código. Intentá nuevamente.") } }
    } }
    fun verify(onVerified: () -> Unit) = viewModelScope.launch {
        val current = state.value
        if (!current.code.matches(Regex("\\d{6}"))) { _state.update { it.copy(codeError = true) }; return@launch }
        _state.update { it.copy(loading = true, codeError = false, errorMessage = null) }
        try {
            if (authRepository.verifyCode(current.email, current.code)) {
                sessionRepository.authenticateAdult(current.email)
                _state.update { it.copy(loading = false) }
                onVerified()
            } else _state.update { it.copy(loading = false, codeError = true) }
        } catch (exception: CancellationException) { throw exception }
        catch (_: Exception) { _state.update { it.copy(loading = false, errorMessage = "No pudimos verificar el código. Intentá nuevamente.") } }
    }
    companion object { fun isValidEmail(value: String) = value.matches(Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) }
}

data class LinkDeviceUiState(
    val code: String = "",
    val profiles: List<Profile> = emptyList(),
    val foundProfile: Profile? = null,
    val errorMessage: String? = null,
    val profilesErrorMessage: String? = null,
    val loading: Boolean = false,
    val linking: Boolean = false,
    val loaded: Boolean = false,
    val authenticationRequired: Boolean = false,
) {
    val showEmptyProfiles: Boolean get() = loaded && !loading && !authenticationRequired &&
        profilesErrorMessage == null && profiles.isEmpty()
}

class LinkDeviceViewModel(
    private val repository: LinkRepository,
    adultCredentials: AdultCredentialStore? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(LinkDeviceUiState())
    val state = _state.asStateFlow()
    private val refreshes = MutableStateFlow(0)

    init {
        viewModelScope.launch {
            var previousCredential: String? = null
            combine(refreshes, adultCredentials?.adultAccessToken?.distinctUntilChanged() ?: flowOf(null)) { _, credential -> credential }
                .collectLatest { credential ->
                    val sessionChanged = credential != previousCredential
                    previousCredential = credential
                    _state.update { current ->
                        if (sessionChanged) LinkDeviceUiState(loading = true)
                        else current.copy(loading = true, profilesErrorMessage = null, authenticationRequired = false)
                    }
                    try {
                        // Never suspend inside StateFlow.update: its transform can be retried.
                        val profiles = repository.profiles()
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        _state.update { it.copy(profiles = profiles, loading = false, loaded = true,
                            profilesErrorMessage = null, authenticationRequired = false) }
                    } catch (exception: CancellationException) { throw exception }
                    catch (exception: Exception) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        _state.update { it.copy(loading = false,
                            authenticationRequired = exception is AdultAuthenticationRequiredException,
                            profilesErrorMessage = when (exception) {
                                is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."
                                is AdultAuthorizationException -> "No tenés permiso para consultar estos perfiles."
                                else -> "No pudimos cargar los perfiles vinculados. Revisá la conexión e intentá nuevamente."
                            }) }
                    }
                }
        }
    }

    fun code(value: String) { _state.update { it.copy(code = value.filter(Char::isDigit).take(6), errorMessage = null, foundProfile = null) } }
    fun refreshProfiles() {
        if (!state.value.loading && !state.value.linking) refreshes.update { it + 1 }
    }

    fun find() {
        val current = state.value
        if (!current.code.matches(Regex("\\d{6}")) || current.loading || current.linking) return
        _state.update { it.copy(linking = true, errorMessage = null) }
        viewModelScope.launch {
            var linked = false
            try {
                val profile = repository.findProfile(current.code)
                linked = profile != null
                _state.update { it.copy(foundProfile = profile,
                    errorMessage = if (profile == null) "El código no es válido o venció. Generá uno nuevo e intentá nuevamente." else null) }
            } catch (exception: CancellationException) { throw exception }
            catch (exception: Exception) { _state.update { it.copy(
                authenticationRequired = exception is AdultAuthenticationRequiredException,
                errorMessage = when (exception) {
                    is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."
                    is AdultLinkException -> if (exception.reason == AdultLinkFailureReason.REVOKED_LINK)
                        "No pudimos volver a vincular este perfil automáticamente."
                        else "El código no es válido o venció. Generá uno nuevo e intentá nuevamente."
                    is AdultAuthorizationException -> "No tenés permiso para vincular este perfil."
                    else -> "No pudimos vincular el perfil. Intentá nuevamente."
                }) }
            } finally { _state.update { it.copy(linking = false) } }
            if (linked) refreshProfiles()
        }
    }
    fun confirm(onLinked: () -> Unit) { state.value.foundProfile?.let { open(it, onLinked) } }
    fun open(profile: Profile, onLinked: () -> Unit) = viewModelScope.launch {
        try { repository.link(profile); onLinked() }
        catch (exception: CancellationException) { throw exception }
        catch (_: Exception) { _state.update { it.copy(errorMessage = "No pudimos abrir el perfil.") } }
    }
}

data class AdultProfileLinkCodeUiState(val loading: Boolean = true, val code: String? = null, val validForMinutes: Long? = null, val errorMessage: String? = null)
class AdultProfileLinkCodeViewModel(
    private val repository: DeviceRepository,
    private val now: () -> Instant = Instant::now,
) : ViewModel() {
    private val _state = MutableStateFlow(AdultProfileLinkCodeUiState()); val state = _state.asStateFlow()
    init { generate() }
    fun generate() = viewModelScope.launch {
        _state.value = AdultProfileLinkCodeUiState(loading = true)
        try {
            val link = repository.createAdultProfileLinkCode()
            val minutes = runCatching { Duration.between(now(), Instant.parse(link.expiresAt)).toMinutes().coerceAtLeast(1) }.getOrNull()
            _state.value = AdultProfileLinkCodeUiState(loading = false, code = link.code, validForMinutes = minutes)
        } catch (exception: CancellationException) { throw exception }
        catch (exception: DeviceAuthenticationRequiredException) { _state.value = AdultProfileLinkCodeUiState(loading = false, errorMessage = "Este dispositivo necesita volver a vincularse.") }
        catch (_: Exception) { _state.value = AdultProfileLinkCodeUiState(loading = false, errorMessage = "No pudimos generar el código. Intentá nuevamente.") }
    }
}

data class ChildPreferencesUiState(
    val childName: String = "",
    val profileId: String? = null,
    val age: Int? = null,
    val simulatedScreenHabits: ParentalScreenTimeSelections = ParentalScreenTimeSelections(),
    val preferences: ChildPreferences = ChildPreferences(),
    val today: LocalDate = LocalDate.now(),
    val loaded: Boolean = false,
    val saved: Boolean = false,
    val refreshing: Boolean = false,
    val submitting: Boolean = false,
    val errorMessage: String? = null,
    val dirty: Boolean = false,
    val deviceAuthenticationRequired: Boolean = false,
    val adultAuthenticationRequired: Boolean = false,
    val originalPreferences: ChildPreferences? = null,
) {
    val hasChanges: Boolean get() = originalPreferences != null && preferences != originalPreferences
    val valid: Boolean get() = preferences.considerations.values.all { preference ->
        preference.durationType != ConsiderationDuration.TEMPORARY ||
            preference.validUntil?.let { !it.isBefore(today) } == true
    }
}
class ChildPreferencesViewModel(
    private val repository: ChildPreferencesRepository,
    private val profileRepository: ProfileRepository,
    private val demoMode: Boolean,
    private val currentDate: () -> LocalDate = LocalDate::now,
) : ViewModel() {
    private val _state = MutableStateFlow(ChildPreferencesUiState(today = currentDate())); val state = _state.asStateFlow()
    init {
        viewModelScope.launch { profileRepository.profile.filterNotNull().collect { profile -> _state.update { it.copy(
            childName = profile.name, profileId = profile.id, age = profile.age,
            simulatedScreenHabits = if (it.profileId == profile.id) it.simulatedScreenHabits else ParentalScreenTimeSelections(),
        ) } } }
        viewModelScope.launch {
            val cached = repository.preferences.first()
            _state.update { it.copy(preferences = cached, originalPreferences = cached, loaded = true, dirty = false) }
            if (!demoMode) {
                _state.update { it.copy(refreshing = true, errorMessage = null) }
                try {
                    val remote = repository.refresh()
                    _state.update { current -> current.copy(preferences = if (current.dirty) current.preferences else remote, originalPreferences = remote, refreshing = false) }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    _state.update { it.copy(
                        refreshing = false,
                        errorMessage = when (exception) { is DeviceAuthenticationRequiredException -> "Este dispositivo necesita volver a vincularse."; is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."; is AdultAuthorizationException -> "Esta cuenta adulta no tiene permiso para acceder a las preferencias de este perfil."; is ProfileFormException -> exception.message; else -> "No pudimos actualizar las preferencias. Revisá tu conexión e intentá nuevamente." },
                        deviceAuthenticationRequired = exception is DeviceAuthenticationRequiredException,
                        adultAuthenticationRequired = exception is AdultAuthenticationRequiredException,
                    ) }
                }
            }
        }
    }
    /** Demonstration only: never changes dirty/saved, persistence payloads or recommendations. */
    fun simulateScreenHabits(selections: ParentalScreenTimeSelections) {
        _state.update { it.copy(simulatedScreenHabits = selections) }
    }
    /** Reauthentication keeps the same form instance and its unsaved edits. */
    fun refreshPreservingEdits() {
        if (state.value.refreshing || state.value.submitting) return
        _state.update { it.copy(refreshing = true, saved = false, errorMessage = null) }
        viewModelScope.launch {
            try {
                profileRepository.refresh()
                val remote = repository.refresh()
                _state.update { it.copy(preferences = if (it.dirty) it.preferences else remote,
                    originalPreferences = remote, loaded = true, refreshing = false,
                    adultAuthenticationRequired = false, deviceAuthenticationRequired = false) }
            } catch (exception: CancellationException) { throw exception }
            catch (exception: Exception) {
                _state.update { it.copy(refreshing = false, errorMessage = when (exception) {
                    is AdultAuthenticationRequiredException -> "Tu sesión adulta venció. Volvé a iniciar sesión."
                    is AdultAuthorizationException -> "Esta cuenta adulta no tiene permiso para acceder a las preferencias de este perfil."
                    is DeviceAuthenticationRequiredException -> "Este dispositivo necesita volver a vincularse."
                    is ProfileFormException -> exception.message.orEmpty()
                    else -> "No pudimos actualizar las preferencias. Revisá tu conexión e intentá nuevamente."
                }, adultAuthenticationRequired = exception is AdultAuthenticationRequiredException,
                    deviceAuthenticationRequired = exception is DeviceAuthenticationRequiredException) }
            }
        }
    }
    fun toggleInterest(value: ChildInterest) = update { copy(interests = interests.toggle(value)) }
    fun omitConsiderations() = update { copy(considerationsAnswered = false, considerations = emptyMap()) }
    fun selectNoConsiderations() = update { copy(considerationsAnswered = true, considerations = emptyMap()) }
    fun toggleConsideration(value: ChildConsideration) = update {
        copy(
            considerationsAnswered = true,
            considerations = if (value in considerations) considerations - value
            else considerations + (value to ConsiderationPreference()),
        )
    }
    fun considerationDuration(value: ChildConsideration, duration: ConsiderationDuration) = update {
        val current = considerations[value] ?: return@update this
        copy(considerations = considerations + (value to current.copy(
            durationType = duration,
            validUntil = current.validUntil.takeIf { duration == ConsiderationDuration.TEMPORARY },
        )))
    }
    fun considerationValidUntil(value: ChildConsideration, date: LocalDate) = update {
        val current = considerations[value] ?: return@update this
        copy(considerations = considerations + (value to current.copy(validUntil = date)))
    }
    fun toggleRestriction(value: ActivityRestriction) = update {
        val selected = if (value == ActivityRestriction.NONE) {
            setOf(value)
        } else {
            activitiesToAvoid.minus(ActivityRestriction.NONE).toggle(value).ifEmpty { setOf(ActivityRestriction.NONE) }
        }
        copy(activitiesToAvoid = selected)
    }
    fun notes(value: String) = update {
        val limit = if (additionalNotes.orEmpty().length > 240) 500 else 240
        copy(additionalNotes = value.take(limit))
    }
    fun save(onSaved: () -> Unit = {}) {
        val current = state.value
        if (!current.loaded || !current.valid || current.submitting || current.refreshing || current.adultAuthenticationRequired || current.deviceAuthenticationRequired) return
        _state.update { it.copy(submitting = true, saved = false, errorMessage = null) }
        viewModelScope.launch {
            try {
                val saved = if (demoMode) {
                    repository.save(current.preferences)
                    current.preferences
                } else {
                    repository.update(current.preferences)
                }
                _state.update { it.copy(preferences = if (it.preferences == current.preferences) saved else it.preferences,
                    originalPreferences = saved, submitting = false, saved = true,
                    dirty = it.preferences != current.preferences) }
                onSaved()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                _state.update { it.copy(
                    submitting = false,
                    saved = false,
                    errorMessage = when (exception) { is DeviceAuthenticationRequiredException -> "Este dispositivo necesita volver a vincularse."; is AdultAuthenticationRequiredException -> "La sesión adulta venció. Iniciá sesión nuevamente."; is AdultAuthorizationException -> "Esta cuenta adulta no tiene permiso para guardar las preferencias de este perfil."; is ProfileFormException -> exception.message; else -> "No pudimos guardar las preferencias. Intentá nuevamente." },
                    deviceAuthenticationRequired = exception is DeviceAuthenticationRequiredException,
                    adultAuthenticationRequired = exception is AdultAuthenticationRequiredException,
                ) }
            }
        }
    }
    fun consumeSaved() { _state.update { it.copy(saved = false) } }
    private fun update(transform: ChildPreferences.() -> ChildPreferences) { _state.update { it.copy(preferences = it.preferences.transform(), saved = false, errorMessage = null, dirty = true) } }
    private fun <T> Set<T>.toggle(value: T): Set<T> = if (value in this) this - value else this + value
}

enum class DayPeriod { MORNING, AFTERNOON, NIGHT }
data class DayPeriodUsageUiModel(val period: DayPeriod, val minutes: Int)
data class SuggestedActivityUiModel(
    val activityId: String,
    val emoji: String,
    val title: String,
    val description: String,
    val category: String = "",
)
sealed interface ActivityState {
    data object Loading : ActivityState
    data object PreferencesRequired : ActivityState
    data object NoEligibleActivities : ActivityState
    data class Error(val message: String) : ActivityState
    data class Suggested(val activity: SuggestedActivityUiModel) : ActivityState
    data class Running(val activity: SuggestedActivityUiModel) : ActivityState
}
data class ChildHomeUiState(
    val profile: Profile = Profile("", "🦊", 9),
    val usage: DailyUsage = DailyUsage(null, null, null),
    val habitualUsageMinutes: Int? = null,
    val periodUsage: List<DayPeriodUsageUiModel> = emptyList(),
    val apps: List<AppUsage>? = null,
    val applicationsStatus: UsageMetricStatus = UsageMetricStatus.UNAVAILABLE,
    val dashboardDemoActive: Boolean = false,
    val activityState: ActivityState = ActivityState.Loading,
    val chosenActivities: Int? = null,
    val selectionRegistrationFailed: Boolean = false,
    val showCompletionCelebration: Boolean = false,
    val completionCelebrationId: Long = 0,
    val automaticOffer: Boolean = false,
    val automaticOfferChannel: String? = null,
)
internal const val COMPLETION_CELEBRATION_MILLIS = 2_600L
class ChildViewModel(
    profileRepo: ProfileRepository,
    private val usageRepo: UsageRepository,
    private val activitySuggestionRepository: ActivitySuggestionRepository,
    private val selectionId: () -> String = { UUID.randomUUID().toString() },
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    private val currentDate: () -> LocalDate = LocalDate::now,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val dashboardDemo: Boolean = false,
    private val automaticOfferRepository: AutomaticOfferRepository? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(ChildHomeUiState()); val state = _state.asStateFlow()
    private var suggestedActivities: List<SuggestedActivityUiModel> = emptyList()
    private var currentOfferId: String? = null
    private var pendingSelection: ActivitySelection? = null
    private var selectionRegistrationInFlight = false
    private var selectionCountRequestId = 0
    private var completionCelebrationJob: Job? = null
    private var latestRealUsageOverview: UsageOverview? = null
    private var automaticOfferId: String? = null
    init {
        viewModelScope.launch {
            profileRepo.profile.filterNotNull().collect { profile ->
                _state.update { it.copy(profile = profile) }
                applyUsagePresentation()
            }
        }
        viewModelScope.launch {
            runCatching { usageRepo.overview() }.onSuccess { overview ->
                latestRealUsageOverview = overview
                applyUsagePresentation()
            }.onFailure {
                latestRealUsageOverview = UsageOverview(
                    usage = DailyUsage(null, null, null, informationMessage = "No pudimos obtener las métricas del dispositivo."),
                    applications = null,
                    applicationsStatus = UsageMetricStatus.UNAVAILABLE,
                    recordCount = 0,
                )
                applyUsagePresentation()
            }
        }
        loadActivitySuggestions()
        automaticOfferRepository?.let { repository ->
            viewModelScope.launch {
                repository.pendingOffer.collect { offer ->
                    if (offer == null) return@collect
                    val presentable = offer.activities.filter { !it.title.isNullOrBlank() }.map {
                        SuggestedActivityUiModel(it.id, activityEmoji(it.id), requireNotNull(it.title), it.description.orEmpty(), it.category.orEmpty())
                    }
                    if (presentable.isEmpty()) return@collect
                    automaticOfferId = offer.activityOfferId
                    currentOfferId = offer.activityOfferId
                    suggestedActivities = presentable
                    _state.update { state -> state.copy(
                        activityState = ActivityState.Suggested(presentable.first()),
                        automaticOffer = true,
                        automaticOfferChannel = offer.channel,
                    ) }
                }
            }
        }
    }

    private fun applyUsagePresentation() {
        val dashboardDemoActive = dashboardDemo && dashboardDemoFixture.matches(state.value.profile)
        val overview = if (dashboardDemoActive) {
            dashboardDemoFixture.overview(DashboardPeriod.TODAY)
        } else latestRealUsageOverview
        _state.update {
            it.copy(
                usage = overview?.usage ?: DailyUsage(null, null, null),
                apps = overview?.applications,
                applicationsStatus = overview?.applicationsStatus ?: UsageMetricStatus.UNAVAILABLE,
                dashboardDemoActive = dashboardDemoActive,
            )
        }
    }
    fun loadActivitySuggestions() = viewModelScope.launch {
        _state.update { it.copy(activityState = ActivityState.Loading) }
        try {
            val offer = activitySuggestionRepository.suggestions()
            currentOfferId = offer.offerId
            suggestedActivities = offer.activities.map { it.toUiModel() }
            _state.update {
                it.copy(
                    activityState = suggestedActivities.firstOrNull()?.let(ActivityState::Suggested)
                        ?: when (offer.reason) {
                            ELIGIBILITY_UNKNOWN -> ActivityState.PreferencesRequired
                            NO_ELIGIBLE_ACTIVITIES -> ActivityState.NoEligibleActivities
                            else -> ActivityState.Error(TECHNICAL_ACTIVITY_MESSAGE)
                        }
                )
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            currentOfferId = null
            suggestedActivities = emptyList()
            _state.update {
                it.copy(activityState = ActivityState.Error(TECHNICAL_ACTIVITY_MESSAGE))
            }
        }
    }
    fun onPreferencesUpdated() {
        if (state.value.activityState !is ActivityState.Running) loadActivitySuggestions()
    }
    // Also recheck when returning from another screen/app: preferences can have
    // been completed on the adult's device. Eligibility still comes from the API.
    fun onChildResumed() {
        if (state.value.activityState == ActivityState.PreferencesRequired) loadActivitySuggestions()
    }
    fun showAnotherActivity() {
        val current = (state.value.activityState as? ActivityState.Suggested)?.activity ?: return
        if (suggestedActivities.isEmpty()) return
        val nextIndex = (suggestedActivities.indexOf(current) + 1).mod(suggestedActivities.size)
        _state.update { it.copy(activityState = ActivityState.Suggested(suggestedActivities[nextIndex])) }
    }
    fun startActivity() {
        val activity = (state.value.activityState as? ActivityState.Suggested)?.activity ?: return
        pendingSelection = currentOfferId?.let { offerId ->
            ActivitySelection(
                selectionId = selectionId(),
                offerId = offerId,
                activityId = activity.activityId,
                selectedAtEpochMillis = nowEpochMillis(),
            )
        }
        _state.update {
            it.copy(
                activityState = ActivityState.Running(activity),
                selectionRegistrationFailed = false,
            )
        }
        sendPendingSelection()
    }
    fun confirmAutomaticOverlayPresented() {
        if (!state.value.automaticOffer || state.value.automaticOfferChannel != "overlay") return
        viewModelScope.launch {
            runCatching { automaticOfferRepository?.confirmDelivered("overlay") }
        }
    }
    fun finishActivity() {
        val activity = (state.value.activityState as? ActivityState.Running)?.activity ?: return
        val celebrationId = state.value.completionCelebrationId + 1
        _state.update {
            it.copy(
                activityState = ActivityState.Suggested(activity),
                showCompletionCelebration = true,
                completionCelebrationId = celebrationId,
            )
        }
        completionCelebrationJob?.cancel()
        completionCelebrationJob = viewModelScope.launch {
            delay(COMPLETION_CELEBRATION_MILLIS)
            _state.update { current ->
                if (current.completionCelebrationId == celebrationId) {
                    current.copy(showCompletionCelebration = false)
                } else current
            }
        }
    }
    fun retryActivitySelection() = sendPendingSelection()

    private fun sendPendingSelection() {
        val selection = pendingSelection ?: return
        if (selectionRegistrationInFlight) return
        selectionRegistrationInFlight = true
        viewModelScope.launch {
            try {
                if (state.value.automaticOffer && selection.offerId == automaticOfferId) {
                    requireNotNull(automaticOfferRepository).registerSelection(selection)
                } else activitySuggestionRepository.registerSelection(selection)
                if (pendingSelection == selection) {
                    pendingSelection = null
                    _state.update { it.copy(selectionRegistrationFailed = false) }
                    refreshActivitySelectionCount()
                    automaticOfferId = null
                    _state.update { it.copy(automaticOffer = false, automaticOfferChannel = null) }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                if (pendingSelection == selection) {
                    _state.update { it.copy(selectionRegistrationFailed = true) }
                }
            } finally {
                selectionRegistrationInFlight = false
            }
        }
    }

    fun refreshActivitySelectionCount() = viewModelScope.launch {
        val requestId = ++selectionCountRequestId
        val today = currentDate()
        val zone = zoneId()
        val dayStartEpochMillis = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEndEpochMillis = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        try {
            val count = activitySuggestionRepository.selectionCount(dayStartEpochMillis, dayEndEpochMillis)
            if (requestId == selectionCountRequestId) {
                _state.update { it.copy(chosenActivities = count) }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            // Keep the last backend-confirmed value, or null when none has been loaded yet.
        }
    }

    private fun ActivitySuggestion.toUiModel() = SuggestedActivityUiModel(
        activityId = id,
        emoji = activityEmoji(id),
        title = title,
        description = description,
        category = category,
    )

    private companion object {
        const val ELIGIBILITY_UNKNOWN = "eligibility_unknown"
        const val NO_ELIGIBLE_ACTIVITIES = "no_eligible_activities"
        const val TECHNICAL_ACTIVITY_MESSAGE = "No pudimos cargar una actividad en este momento. Intentá nuevamente."
    }
}

/** Visuales del catálogo profesional de Analytics en el commit 831d433. */
internal val professionalActivityEmojiById: Map<String, String> = mapOf(
    "movement_dance_01" to "🎵",
    "movement_sequence_01" to "👋",
    "movement_ball_01" to "⚽",
    "creative_character_story_01" to "🎭",
    "creative_animal_01" to "🐾",
    "creative_favorite_01" to "🖍️",
    "reading_choose_01" to "📖",
    "reading_favorite_01" to "📕",
    "free_play_nearby_01" to "🧸",
    "free_play_build_01" to "🧱",
    "free_play_story_01" to "🪆",
    "social_play_01" to "🧑‍🤝‍🧑",
    "social_conversation_story_01" to "💬",
    "social_create_together_01" to "🤝",
    "quiet_story_ending_01" to "🔀",
    "quiet_draw_01" to "✏️",
)

internal fun activityEmoji(activityId: String): String = professionalActivityEmojiById[activityId] ?: "✨"

data class AdultAppUsageUiModel(val name: String, val packageName: String, val icon: String, val minutes: Int)
data class CategoryUsageUiModel(val name: String, val percentage: Int)
data class AdultAppsTabUiState(
    val applications: List<AdultAppUsageUiModel> = emptyList(),
    val categories: List<CategoryUsageUiModel> = emptyList(),
    val comparisonApp: String? = null,
    val comparisonTodayMinutes: Int? = null,
    val comparisonHabitualMinutes: Int? = null,
    val informationMessage: String? = "Todavía no hay información de aplicaciones.",
    val periodLabel: String = "hoy",
)
data class NightUsageDayUiModel(val label: String, val minutes: Int)
data class AdultNightTabUiState(
    val bedtime: String? = null,
    val restEnd: String? = null,
    val usageAfterBedtimeMinutes: Int? = null,
    val lastActivity: String? = null,
    val activeNightsThisWeek: Int? = null,
    val recentDays: List<NightUsageDayUiModel> = emptyList(),
    val informationMessage: String? = "Todavía no hay información nocturna.",
)
data class AnalysisFactorUiModel(val icon: String, val title: String, val description: String)
data class BehaviorComparisonUiModel(val label: String, val value: String, val detail: String? = null)
data class AdultAttentionTabUiState(
    val factors: List<AnalysisFactorUiModel> = emptyList(),
    val comparisons: List<BehaviorComparisonUiModel> = emptyList(),
    val informationMessage: String? = "Todavía no hay información suficiente para identificar cambios en los hábitos de uso.",
)
data class AdultDashboardUiState(
    val profile: Profile = Profile("", "🦊", 9),
    val period: DashboardPeriod = DashboardPeriod.TODAY,
    val usage: DailyUsage = DailyUsage(null, null, null),
    val apps: List<AppUsage> = emptyList(),
    val alerts: List<Alert> = emptyList(),
    val alertsDemo: Boolean = false,
    val dashboardDemoRequested: Boolean = false,
    val dashboardDemoActive: Boolean = false,
    val appsTab: AdultAppsTabUiState = AdultAppsTabUiState(),
    val nightTab: AdultNightTabUiState = AdultNightTabUiState(),
    val attentionTab: AdultAttentionTabUiState = AdultAttentionTabUiState(),
)

private fun formatNightTime(value: String?): String? = value?.let {
    runCatching { LocalTime.parse(it).format(DateTimeFormatter.ofPattern("HH:mm")) }.getOrNull()
}

internal fun formatLastNightActivity(instant: Instant?, timezone: String?, includeDate: Boolean = false): String? {
    if (instant == null || timezone.isNullOrBlank()) return null
    val zone = runCatching { ZoneId.of(timezone) }.getOrNull() ?: return null
    return DateTimeFormatter.ofPattern(if (includeDate) "dd/MM HH:mm" else "HH:mm").format(instant.atZone(zone))
}

internal fun dashboardDemoAttentionState(
    fixture: AdultDashboardDemoFixture = dashboardDemoFixture,
): AdultAttentionTabUiState {
    val duration = fixture.durationComparison
    val sessions = fixture.sessionsComparison
    val rest = fixture.restComparison
    return AdultAttentionTabUiState(
        factors = listOf(
            AnalysisFactorUiModel(
                "📈", "Duración diaria",
                "Pasó de ${duration.habitual} a ${duration.recent} min por día: ${duration.difference} min más por día (+${duration.percentage} %).",
            ),
            AnalysisFactorUiModel(
                "📱", "Frecuencia",
                "Pasó de ${sessions.habitual} a ${sessions.recent} sesiones por día: ${sessions.difference} más por día (+${sessions.percentage} %).",
            ),
            AnalysisFactorUiModel(
                "🌙", "Descanso configurado",
                "Pasó de ${rest.habitual} a ${rest.recent} min por noche: ${rest.difference} min más por noche (+${rest.percentage} %).",
            ),
        ),
        comparisons = listOf(
            BehaviorComparisonUiModel(
                "Duración diaria",
                "${duration.habitual} → ${duration.recent} min/día",
                "+${duration.difference} min/día (+${duration.percentage} %)",
            ),
            BehaviorComparisonUiModel(
                "Sesiones",
                "${sessions.habitual} → ${sessions.recent} por día",
                "+${sessions.difference} (+${sessions.percentage} %)",
            ),
            BehaviorComparisonUiModel(
                "Uso nocturno",
                "${rest.habitual} → ${rest.recent} min/noche",
                "+${rest.difference} min (+${rest.percentage} %)",
            ),
        ),
        informationMessage = null,
    )
}

class AdultViewModel(
    profileRepo: ProfileRepository,
    private val usageRepo: UsageRepository,
    private val alertRepo: AlertRepository,
    alertsDemo: Boolean = false,
    private val dashboardDemo: Boolean = false,
    private val now: () -> Instant = Instant::now,
) : ViewModel() {
    private val _state = MutableStateFlow(
        AdultDashboardUiState(alertsDemo = alertsDemo, dashboardDemoRequested = dashboardDemo),
    ); val state = _state.asStateFlow()
    private var requestId = 0
    private var observedProfile = false
    init {
        viewModelScope.launch {
            profileRepo.profile.filterNotNull().collect { profile ->
                val dashboardDemoActive = dashboardDemo && dashboardDemoFixture.matches(profile)
                val changed = !observedProfile || state.value.profile.id != profile.id ||
                    state.value.dashboardDemoActive != dashboardDemoActive
                observedProfile = true
                _state.update {
                    it.copy(
                        profile = profile,
                        dashboardDemoActive = dashboardDemoActive,
                    )
                }
                if (changed) load()
            }
        }
    }
    fun period(value: DashboardPeriod) { _state.update { it.copy(period = value) }; load() }
    private fun load() = viewModelScope.launch {
        val activeRequest = ++requestId
        val selectedPeriod = state.value.period
        try {
            val dashboardDemoActive = state.value.dashboardDemoActive
            val overview = if (dashboardDemoActive) dashboardDemoFixture.overview(selectedPeriod) else usageRepo.overview(selectedPeriod)
            val alerts = alertRepo.alerts()
            if (activeRequest != requestId) return@launch
            val apps = overview.applications.orEmpty()
            _state.update {
                it.copy(
                    usage = overview.usage,
                    apps = apps,
                    alerts = alerts,
                    appsTab = AdultAppsTabUiState(
                        applications = apps.map { app ->
                            AdultAppUsageUiModel(
                                name = resolveApplicationDisplayName(app.name, app.packageName, installedLabel = null),
                                packageName = app.packageName,
                                icon = app.icon,
                                minutes = app.minutes,
                            )
                        },
                        periodLabel = if (selectedPeriod == DashboardPeriod.TODAY) "hoy" else "los últimos 7 días",
                        informationMessage = when {
                            overview.applications == null -> metricUnavailableMessage(overview.applicationsStatus)
                            overview.usage.informationMessage != null -> overview.usage.informationMessage
                            else -> null
                        },
                    ),
                    nightTab = AdultNightTabUiState(
                        bedtime = formatNightTime(overview.nightWindowStart),
                        restEnd = formatNightTime(overview.nightWindowEnd),
                        usageAfterBedtimeMinutes = overview.usage.nightUsageMinutes,
                        lastActivity = if (dashboardDemoActive) dashboardDemoFixture.lastActivityLocalTime else {
                            formatLastNightActivity(
                                overview.lastNightActivityAt,
                                overview.lastNightActivityTimezone,
                                includeDate = selectedPeriod == DashboardPeriod.WEEK ||
                                    overview.lastNightActivityAt?.let { instant ->
                                        overview.lastNightActivityTimezone?.let { zone ->
                                            runCatching { instant.atZone(ZoneId.of(zone)).toLocalDate() != now().atZone(ZoneId.of(zone)).toLocalDate() }.getOrDefault(false)
                                        }
                                    } == true,
                            ).takeIf { overview.lastNightActivityStatus == UsageMetricStatus.MEASURED }
                        },
                        informationMessage = if (dashboardDemoActive) null else {
                            overview.usage.informationMessage
                                ?: when {
                                    overview.usage.nightUsageMinutes == null -> metricUnavailableMessage(overview.usage.metricStatuses.nightUsageMinutes)
                                    overview.lastNightActivityAt == null -> metricUnavailableMessage(overview.usage.metricStatuses.lastNightActivityAt)
                                    else -> null
                                }
                        },
                    ),
                    attentionTab = if (dashboardDemoActive) dashboardDemoAttentionState() else AdultAttentionTabUiState(),
                )
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            if (activeRequest == requestId) _state.update {
                it.copy(
                    usage = DailyUsage(null, null, null, informationMessage = "No pudimos obtener las métricas del perfil."),
                    apps = emptyList(),
                    appsTab = AdultAppsTabUiState(informationMessage = "No pudimos obtener las aplicaciones."),
                    nightTab = AdultNightTabUiState(informationMessage = "No pudimos obtener el uso nocturno."),
                )
            }
        }
    }

    private fun metricUnavailableMessage(status: UsageMetricStatus) = when (status) {
        UsageMetricStatus.PERMISSION_DENIED -> "El dispositivo infantil no otorgó permiso de acceso al uso."
        UsageMetricStatus.CAPTURE_ERROR -> "El dispositivo infantil no pudo capturar esta métrica."
        UsageMetricStatus.INCOMPLETE -> "La información disponible es parcial."
        else -> "Todavía no hay información disponible."
    }
}

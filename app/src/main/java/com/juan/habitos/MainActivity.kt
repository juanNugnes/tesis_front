package com.juan.habitos

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.navOptions
import androidx.navigation.compose.*
import com.juan.habitos.domain.model.DeviceMode
import com.juan.habitos.domain.model.DeviceSession
import com.juan.habitos.permission.AndroidPermissionManager
import com.juan.habitos.ui.adult.AdultDashboardScreen
import com.juan.habitos.ui.adult.*
import com.juan.habitos.ui.child.*
import com.juan.habitos.ui.onboarding.*
import com.juan.habitos.ui.state.*
import com.juan.habitos.ui.theme.AppTheme
import com.juan.habitos.ui.components.ModeraStartupScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val EDIT_PROFILE_ROUTE = "editProfile"
internal const val CHILD_PROFILE_SETUP_ROUTE = "childProfileSetup"
internal const val COMPLETE_PREFERENCES_PIN_ROUTE = "completePreferencesPin"
internal const val PREFERENCES_ROUTE = "preferencesAdult"
internal const val PREFERENCES_ROUTE_PATTERN = "$PREFERENCES_ROUTE?returnToChild={returnToChild}"
internal const val PREFERENCES_FROM_CHILD_ROUTE = "$PREFERENCES_ROUTE?returnToChild=true"
internal const val PREFERENCES_UPDATED_KEY = "preferencesUpdated"
internal const val PREFERENCES_REAUTH_ENTRY_KEY = "preferencesReauthEntry"
internal const val PREFERENCES_REAUTHENTICATED_KEY = "preferencesReauthenticated"
internal const val DEVICE_PROFILE_LINK_ROUTE = "deviceProfileLink"
internal const val SAME_DEVICE_MONITORING_ROUTE = "sameDeviceMonitoring"
internal const val CHANGE_PIN_ROUTE = "changePin"

internal fun childEntryRoute(profileId: String?, onboardingComplete: Boolean): String = when {
    profileId == null -> CHILD_PROFILE_SETUP_ROUTE
    onboardingComplete -> "child"
    else -> "profile"
}
internal fun childSetupDestination(linkExistingProfile: Boolean): String =
    if (linkExistingProfile) DEVICE_PROFILE_LINK_ROUTE else "profile"
internal fun postAdultAuthenticationDestination(mode: DeviceMode?): String =
    if (mode == DeviceMode.CHILD) SAME_DEVICE_MONITORING_ROUTE else "adultLink"

internal fun experimentalPmumEnabledFor(flag: Boolean, mode: DeviceMode, adultAuthenticated: Boolean): Boolean =
    flag && mode == DeviceMode.ADULT && adultAuthenticated

internal fun adultPanelNavigationOptions() = navOptions { launchSingleTop = true }
internal fun adultProfileListNavigationOptions() = navOptions {
    popUpTo("adult") { inclusive = true }
    launchSingleTop = true
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { AppTheme { HabitosApp() } } }
    override fun onResume() {
        super.onResume()
        if (!BuildConfig.DEMO_MODE) lifecycleScope.launch {
            (application as HabitosApplication).usageWorkController.reconcile()
            (application as HabitosApplication).f12HistoricalWorkController.reconcile()
            (application as HabitosApplication).automaticOfferOpportunityWorkController.reconcile()
        }
    }
}

private inline fun <reified T : ViewModel> factory(crossinline create: () -> T) = object : ViewModelProvider.Factory { @Suppress("UNCHECKED_CAST") override fun <V : ViewModel> create(modelClass: Class<V>): V = create() as V }

@Composable fun HabitosApp() {
    val app = LocalContext.current.applicationContext as HabitosApplication
    val scope = rememberCoroutineScope()
    var start by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        app.initializeDemoIfNeeded()
        val session = app.deviceSessionRepository.session.first()
        val childOnboardingDone = app.profileRepository.onboardingComplete.first()
        val storedProfileId = app.profileRepository.profile.first()?.id
        val adultSessionValid = if (!BuildConfig.DEMO_MODE && session.mode == DeviceMode.ADULT && session.adultAuthenticated) {
            runCatching { app.authRepository.validateSession() }.isSuccess
        } else session.adultAuthenticated
        start = when {
            BuildConfig.DEMO_MODE -> "child"
            session.mode == DeviceMode.ADULT && adultSessionValid -> "adultLink"
            session.mode == DeviceMode.ADULT -> "adultAuth"
            session.mode == DeviceMode.CHILD -> childEntryRoute(storedProfileId, childOnboardingDone)
            childOnboardingDone && storedProfileId != null -> { app.deviceSessionRepository.setMode(DeviceMode.CHILD); "child" }
            else -> "deviceMode"
        }
    }
    val startRoute = start
    if (startRoute == null) {
        ModeraStartupScreen()
        return
    }
    val nav = rememberNavController()
    NavHost(nav, startRoute) {
        composable("deviceMode") { val vm: DeviceModeViewModel = viewModel(factory = factory { DeviceModeViewModel(app.deviceSessionRepository) }); DeviceModeSelectionScreen { mode -> vm.select(mode) { nav.navigate(if (mode == DeviceMode.CHILD) CHILD_PROFILE_SETUP_ROUTE else "adultAuth") } } }
        composable(CHILD_PROFILE_SETUP_ROUTE) { ChildProfileSetupScreen({ nav.navigate(childSetupDestination(false)) }, { nav.navigate(childSetupDestination(true)) }) }
        composable(DEVICE_PROFILE_LINK_ROUTE) { val vm: DeviceProfileLinkViewModel = viewModel(factory = factory { DeviceProfileLinkViewModel(app.deviceRepository, app.profileRepository, app.childPreferencesRepository) }); val state by vm.state.collectAsStateWithLifecycle(); DeviceProfileLinkScreen(state, vm::code, { vm.submit { nav.navigate("child") { popUpTo(CHILD_PROFILE_SETUP_ROUTE) { inclusive = true } } } }, { nav.popBackStack() }) }
        navigation(startDestination = "adultEmail", route = "adultAuth") {
            composable("adultEmail") { entry -> val parent = remember(entry) { nav.getBackStackEntry("adultAuth") }; val vm: AdultAuthViewModel = viewModel(parent, factory = factory { AdultAuthViewModel(app.authRepository, app.deviceSessionRepository, BuildConfig.DEBUG) }); val state by vm.state.collectAsStateWithLifecycle(); AdultEmailScreen(state, vm::email) { vm.requestCode { nav.navigate("adultVerification") } } }
            composable("adultVerification") { entry ->
                val parent = remember(entry) { nav.getBackStackEntry("adultAuth") }
                val vm: AdultAuthViewModel = viewModel(parent, factory = factory { AdultAuthViewModel(app.authRepository, app.deviceSessionRepository, BuildConfig.DEBUG) })
                val state by vm.state.collectAsStateWithLifecycle()
                AdultVerificationScreen(state, vm::code, {
                    vm.verify {
                        scope.launch {
                            val returnEntryId = parent.savedStateHandle.get<String>(PREFERENCES_REAUTH_ENTRY_KEY)
                            val preferencesEntry = if (returnEntryId != null) runCatching { nav.getBackStackEntry(PREFERENCES_ROUTE_PATTERN) }.getOrNull() else null
                            if (preferencesEntry != null && preferencesEntry.id == returnEntryId) {
                                preferencesEntry.savedStateHandle[PREFERENCES_REAUTHENTICATED_KEY] = true
                                nav.popBackStack(PREFERENCES_ROUTE_PATTERN, false)
                            } else {
                                val mode = app.deviceSessionRepository.session.first().mode
                                nav.navigate(postAdultAuthenticationDestination(mode)) { popUpTo("adultAuth") { inclusive = true } }
                            }
                        }
                    }
                }, { nav.popBackStack() })
            }
        }
        composable("adultLink") { val vm: LinkDeviceViewModel = viewModel(factory = factory { LinkDeviceViewModel(app.linkRepository) }); val state by vm.state.collectAsStateWithLifecycle(); LaunchedEffect(state.authenticationRequired) { if (state.authenticationRequired) nav.navigate("adultAuth") { popUpTo("adultLink") { inclusive = true } } }; val openPanel: (com.juan.habitos.domain.model.Profile) -> Unit = { profile -> vm.open(profile) { nav.navigate("adult", adultPanelNavigationOptions()) }; Unit }; AdultLinkProfileScreen(state, vm::code, vm::find, { vm.confirm { nav.navigate("adult", adultPanelNavigationOptions()) } }, openPanel) }
        composable("profile") { val vm: ProfileViewModel = viewModel(factory = factory { ProfileViewModel(app.profileRepository, app.deviceRepository) }); val state by vm.state.collectAsStateWithLifecycle(); ProfileScreen(state, vm::setName, vm::selectAvatar, vm::selectAge, vm::toggleSchoolSchedule, vm::sleepStart, vm::sleepEnd) { if (BuildConfig.DEMO_MODE) vm.save { nav.navigate("createPin") } else vm.create { nav.navigate("createPin") } } }
        composable("createPin") { val vm: PinViewModel = viewModel(factory = factory { PinViewModel(app.pinStore) }); val state by vm.state.collectAsStateWithLifecycle(); CreatePinScreen(state, { vm.digit(it, true) { nav.navigate("permissions") } }, vm::delete) }
        composable("permissions") {
            val manager = remember { AndroidPermissionManager(app) }
            var granted by remember { mutableStateOf(manager.grantedPermissions()) }
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, manager) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) granted = manager.grantedPermissions()
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            PermissionsScreen(granted, manager::request, { nav.navigate("preferencesIntro") })
        }
        composable("preferencesIntro") { val profile by app.profileRepository.profile.collectAsStateWithLifecycle(initialValue = null); PreferencesOnboardingIntro(profile?.name.orEmpty(), { nav.navigate("preferencesOnboarding") }, { scope.launch { app.profileRepository.completeOnboarding(); nav.navigate("child") { popUpTo("profile") { inclusive = true } } } }) }
        composable("preferencesOnboarding") { val vm: ChildPreferencesViewModel = viewModel(factory = factory { ChildPreferencesViewModel(app.childPreferencesRepository, app.profileRepository, BuildConfig.DEMO_MODE) }); val state by vm.state.collectAsStateWithLifecycle(); ChildPreferencesScreen(state, vm::toggleInterest, vm::omitConsiderations, vm::selectNoConsiderations, vm::toggleConsideration, vm::considerationDuration, vm::considerationValidUntil, vm::toggleRestriction, vm::notes, { vm.save { scope.launch { app.profileRepository.completeOnboarding(); nav.navigate("child") { popUpTo("profile") { inclusive = true } } } } }, { nav.popBackStack() }, onSimulatedScreenHabits = vm::simulateScreenHabits) }
        composable("child") { entry ->
            val vm: ChildViewModel = viewModel(factory = factory {
                ChildViewModel(
                    app.profileRepository,
                    app.usageRepository,
                    app.activitySuggestionRepository,
                    dashboardDemo = app.dashboardDemoEnabled,
                    automaticOfferRepository = if (BuildConfig.AUTOMATIC_OFFER_OPPORTUNITIES_ENABLED) app.automaticOfferRepository else null,
                )
            })
            val state by vm.state.collectAsStateWithLifecycle()
            val preferencesUpdated by entry.savedStateHandle.getStateFlow(PREFERENCES_UPDATED_KEY, false).collectAsStateWithLifecycle()
            LaunchedEffect(Unit) { vm.refreshActivitySelectionCount() }
            LaunchedEffect(preferencesUpdated) {
                if (preferencesUpdated) { entry.savedStateHandle[PREFERENCES_UPDATED_KEY] = false; vm.onPreferencesUpdated() }
            }
            LaunchedEffect(state.automaticOffer, state.automaticOfferChannel, state.activityState) {
                if (state.automaticOffer && state.automaticOfferChannel == "overlay" && state.activityState is ActivityState.Suggested) {
                    vm.confirmAutomaticOverlayPresented()
                }
            }
            // Read the actual selected profile, not ChildHomeUiState's initial placeholder.
            val demoProfile = if (app.automaticActivitiesDemoEnabled) {
                val profile by app.profileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
                profile
            } else null
            ChildHomeScreen(
                state, { nav.navigate("adultPin") }, vm::showAnotherActivity, vm::startActivity, vm::finishActivity,
                vm::loadActivitySuggestions, vm::retryActivitySelection,
                onCompletePreferences = { nav.navigate(COMPLETE_PREFERENCES_PIN_ROUTE) },
                // MVP: do not compose developer controls in the child's activity list.
                // The simulator and its dialog remain independent of real activities.
            )
            if (app.automaticActivitiesDemoEnabled && demoProfile?.id == state.profile.id) {
                demoProfile?.id?.let { AutomaticActivitiesDemoSection(it) }
            }
        }
        composable("adultPin") { val vm: PinViewModel = viewModel(factory = factory { PinViewModel(app.pinStore) }); val state by vm.state.collectAsStateWithLifecycle(); DisposableEffect(Unit) { vm.clear(); onDispose {} }; AdultPinScreen(state, { vm.digit(it, false) { nav.navigate("adult") { popUpTo("adultPin") { inclusive = true } } } }, vm::delete) { nav.popBackStack() } }
        composable(COMPLETE_PREFERENCES_PIN_ROUTE) { val vm: PinViewModel = viewModel(factory = factory { PinViewModel(app.pinStore) }); val state by vm.state.collectAsStateWithLifecycle(); DisposableEffect(Unit) { vm.clear(); onDispose {} }; AdultPinScreen(state, { vm.digit(it, false) { nav.navigate(PREFERENCES_FROM_CHILD_ROUTE) { popUpTo(COMPLETE_PREFERENCES_PIN_ROUTE) { inclusive = true } } } }, vm::delete) { nav.popBackStack() } }
        composable("adult") {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode ?: return@composable
            val profileRepository = if (mode == DeviceMode.ADULT) app.adultProfileRepository else app.profileRepository
            val usageRepository = if (mode == DeviceMode.ADULT) app.adultUsageRepository else app.usageRepository
            val vm: AdultViewModel = viewModel(key = "adult-dashboard-$mode", factory = factory {
                AdultViewModel(
                    profileRepository,
                    usageRepository,
                    app.alertRepository,
                    alertsDemo = app.alertsDemoEnabled,
                    dashboardDemo = app.dashboardDemoEnabled,
                )
            })
            val state by vm.state.collectAsStateWithLifecycle()
            val selectedProfile by profileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
            val dashboardMessagesDemoActive = app.dashboardDemoActiveFor(selectedProfile)
            var messagesVm: AdultMessagesViewModel? = null
            var historicalEvaluationsVm: AdultHistoricalEvaluationsViewModel? = null
            val visibleMessages = when {
                dashboardMessagesDemoActive -> dashboardDemoMessagesState(requireNotNull(selectedProfile))
                selectedProfile == null -> AdultMessagesUiState()
                else -> {
                    val remoteMessagesVm: AdultMessagesViewModel = viewModel(
                        key = "adult-messages-$mode",
                        factory = factory {
                            AdultMessagesViewModel(
                                profileRepository,
                                app.adultMessagesRepository,
                                BuildConfig.DEMO_MODE || app.adultMessagesDemoEnabled,
                                suppressRemoteForProfile = app::dashboardDemoActiveFor,
                            )
                        },
                    )
                    messagesVm = remoteMessagesVm
                    val messages by remoteMessagesVm.state.collectAsStateWithLifecycle()
                    if (messages.profileId == selectedProfile?.id) messages else AdultMessagesUiState(
                        profileId = selectedProfile?.id,
                        loading = true,
                        demo = BuildConfig.DEMO_MODE || app.adultMessagesDemoEnabled,
                    )
                }
            }
            val visibleHistoricalEvaluations = if (selectedProfile == null) {
                AdultHistoricalEvaluationsUiState()
            } else {
                val remoteHistoricalEvaluationsVm: AdultHistoricalEvaluationsViewModel = viewModel(
                    key = "adult-historical-evaluations-$mode",
                    factory = factory {
                        AdultHistoricalEvaluationsViewModel(
                            profileRepository,
                            app.adultHistoricalEvaluationsRepository,
                        )
                    },
                )
                historicalEvaluationsVm = remoteHistoricalEvaluationsVm
                val historicalEvaluations by remoteHistoricalEvaluationsVm.state.collectAsStateWithLifecycle()
                if (historicalEvaluations.profileId == selectedProfile?.id) historicalEvaluations
                else AdultHistoricalEvaluationsUiState(profileId = selectedProfile?.id, loading = true)
            }
            val returnToProfiles = { nav.navigate("adultLink", adultProfileListNavigationOptions()) }
            BackHandler(enabled = mode == DeviceMode.ADULT, onBack = returnToProfiles)
            AdultDashboardScreen(
                state = state,
                onPeriod = vm::period,
                onProfile = { nav.navigate("adultProfile") },
                messages = visibleMessages,
                onRetryMessages = { messagesVm?.retry() },
                onMessagesSignIn = { nav.navigate("adultAuth") },
                historicalEvaluations = visibleHistoricalEvaluations,
                onRefreshHistoricalEvaluations = { historicalEvaluationsVm?.refresh() },
                onHistoricalEvaluationsSignIn = { nav.navigate("adultAuth") },
            ) {
                if (mode == DeviceMode.CHILD) nav.navigate("child") { popUpTo("child") { inclusive = true } }
                else returnToProfiles()
            }
        }
        composable("adultProfile") {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode ?: return@composable
            val profileRepository = if (mode == DeviceMode.ADULT) app.adultProfileRepository else app.profileRepository
            val profile by profileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
            profile?.let {
                AdultProfileScreen(
                    profile = it,
                    onEditProfile = { nav.navigate(EDIT_PROFILE_ROUTE) },
                    onSchedules = { nav.navigate("profileSchedules") },
                    onPreferences = { nav.navigate(PREFERENCES_ROUTE) },
                    onContexts = if (session.mode == DeviceMode.ADULT) ({ nav.navigate("profileContexts") }) else null,
                    onLinkedDevices = if (session.mode == DeviceMode.ADULT) ({ nav.navigate("linkedDevices") }) else null,
                    onMonitoringConsent = when (session.mode) {
                        DeviceMode.ADULT -> ({ nav.navigate("monitoringConsent") })
                        DeviceMode.CHILD -> ({ nav.navigate(SAME_DEVICE_MONITORING_ROUTE) })
                        null -> null
                    },
                    onAdultLinkCode = if (session.mode == DeviceMode.CHILD) ({ nav.navigate("adultProfileLinkCode") }) else null,
                    onChangePin = { nav.navigate(CHANGE_PIN_ROUTE) },
                    onUsageDiagnostics = null, // Hidden in the MVP UI, including DEBUG builds.
                    onBack = { nav.popBackStack() },
                )
            }
        }
        composable(CHANGE_PIN_ROUTE) {
            val vm: ChangePinViewModel = viewModel(factory = factory { ChangePinViewModel(app.pinStore) })
            val state by vm.state.collectAsStateWithLifecycle()
            ChangePinScreen(
                state = state,
                onCurrentPin = vm::currentPin,
                onNewPin = vm::newPin,
                onConfirmation = vm::confirmation,
                onSave = vm::save,
                onSaved = { nav.popBackStack() },
                onBack = { nav.popBackStack() },
            )
        }
        composable("adultProfileLinkCode") { val vm: AdultProfileLinkCodeViewModel = viewModel(factory = factory { AdultProfileLinkCodeViewModel(app.deviceRepository) }); val state by vm.state.collectAsStateWithLifecycle(); AdultProfileLinkCodeScreen(state, vm::generate) { nav.popBackStack() } }
        composable(EDIT_PROFILE_ROUTE) {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode ?: return@composable
            val adultActor = mode == DeviceMode.ADULT
            val repository = if (adultActor) app.adultProfileRepository else app.profileRepository
            val vm: EditProfileViewModel = viewModel(key = "edit-profile-$mode", factory = factory { EditProfileViewModel(repository, BuildConfig.DEMO_MODE) })
            val state by vm.state.collectAsStateWithLifecycle()
            LaunchedEffect(state.adultAuthenticationRequired) { if (state.adultAuthenticationRequired) nav.navigate("adultAuth") { popUpTo("adult") { inclusive = true } } }
            EditProfileScreen(state, vm::name, vm::age, vm::avatar, { vm.save { nav.popBackStack() } }) { nav.popBackStack() }
        }
        composable("profileSchedules") {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode ?: return@composable
            val adultActor = mode == DeviceMode.ADULT
            val repository = if (adultActor) app.adultProfileRepository else app.profileRepository
            val vm: ProfileScheduleViewModel = viewModel(key = "profile-schedules-$mode", factory = factory { ProfileScheduleViewModel(repository, BuildConfig.DEMO_MODE) })
            val state by vm.state.collectAsStateWithLifecycle()
            LaunchedEffect(state.adultAuthenticationRequired) { if (state.adultAuthenticationRequired) nav.navigate("adultAuth") { popUpTo("adult") { inclusive = true } } }
            ProfileScheduleScreen(state, vm::schoolStart, vm::schoolEnd, vm::sleepStart, vm::sleepEnd, vm::save) { nav.popBackStack() }
        }
        composable(PREFERENCES_ROUTE_PATTERN, arguments = listOf(navArgument("returnToChild") { type = NavType.BoolType; defaultValue = false })) { entry ->
            val returnToChild = entry.arguments?.getBoolean("returnToChild") == true
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode ?: return@composable
            val adultActor = mode == DeviceMode.ADULT
            val profileRepository = if (adultActor) app.adultProfileRepository else app.profileRepository
            val profile by profileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
            val selectedProfile = profile ?: return@composable
            val preferencesRepository = remember(mode, selectedProfile.id) {
                selectedProfile.id?.let { app.preferencesForProfile(it, adultActor) }
                    ?: if (adultActor) app.adultPreferencesRepository else app.childPreferencesRepository
            }
            val vm: ChildPreferencesViewModel = viewModel(key = "profile-preferences-$mode-${selectedProfile.id}", factory = factory { ChildPreferencesViewModel(preferencesRepository, profileRepository, BuildConfig.DEMO_MODE) })
            val state by vm.state.collectAsStateWithLifecycle()
            val pmumEnabled = experimentalPmumEnabledFor(
                BuildConfig.EXPERIMENTAL_PMUM_ENABLED,
                mode,
                session.adultAuthenticated,
            )
            val parentalVm: ParentalScreenTimeViewModel? = if (pmumEnabled) {
                val profileId = requireNotNull(selectedProfile.id)
                viewModel(
                    key = "parental-screen-time-$profileId",
                    factory = factory { ParentalScreenTimeViewModel(app.parentalScreenTimeRepository, profileId, selectedProfile.age) },
                )
            } else null
            val parentalState = if (parentalVm != null) parentalVm.state.collectAsStateWithLifecycle().value else null
            val automaticSettingsVm: AutomaticOfferSettingsViewModel? = if (
                BuildConfig.AUTOMATIC_OFFER_OPPORTUNITIES_ENABLED && adultActor && session.adultAuthenticated
            ) {
                val profileId = requireNotNull(selectedProfile.id)
                viewModel(key = "automatic-offer-settings-$profileId", factory = factory {
                    AutomaticOfferSettingsViewModel(app.automaticOfferSettingsRepository, profileId)
                })
            } else null
            val automaticSettingsState = automaticSettingsVm?.state?.collectAsStateWithLifecycle()?.value
            LaunchedEffect(automaticSettingsState?.authenticationRequired) {
                if (automaticSettingsState?.authenticationRequired == true) {
                    nav.navigate("adultAuth") { launchSingleTop = true }
                    nav.getBackStackEntry("adultAuth").savedStateHandle[PREFERENCES_REAUTH_ENTRY_KEY] = entry.id
                }
            }
            val formVm: PreferencesFormViewModel = viewModel(
                key = "preferences-form-$mode-${selectedProfile.id}-$pmumEnabled",
                factory = factory { PreferencesFormViewModel(vm, parentalVm) },
            )
            val formState by formVm.state.collectAsStateWithLifecycle()
            val reauthenticated by entry.savedStateHandle.getStateFlow(PREFERENCES_REAUTHENTICATED_KEY, false).collectAsStateWithLifecycle()
            LaunchedEffect(reauthenticated) {
                if (reauthenticated) {
                    formVm.refresh()
                    entry.savedStateHandle[PREFERENCES_REAUTHENTICATED_KEY] = false
                }
            }
            ChildPreferencesScreen(state, vm::toggleInterest, vm::omitConsiderations, vm::selectNoConsiderations, vm::toggleConsideration, vm::considerationDuration, vm::considerationValidUntil, vm::toggleRestriction, vm::notes,
                { formVm.save { if (returnToChild) { nav.getBackStackEntry("child").savedStateHandle[PREFERENCES_UPDATED_KEY] = true; nav.popBackStack("child", false) } } },
                { nav.popBackStack() }, onSimulatedScreenHabits = vm::simulateScreenHabits, formState = formState,
                parentalScreenTimeState = parentalState,
                onParentalSex = { parentalVm?.sex(it) },
                onParentalWeekday = { parentalVm?.weekday(it) },
                onParentalWeekend = { parentalVm?.weekend(it) },
                onLogin = {
                    nav.navigate("adultAuth") { launchSingleTop = true }
                    nav.getBackStackEntry("adultAuth").savedStateHandle[PREFERENCES_REAUTH_ENTRY_KEY] = entry.id
                }, onRetry = formVm::refresh,
                automaticOfferSettings = automaticSettingsState,
                onAutomaticOffersEnabled = { automaticSettingsVm?.automaticEnabled(it) },
                onSharedPhone = { automaticSettingsVm?.sharedPhone(it) },
                onSaveAutomaticOfferSettings = { automaticSettingsVm?.save() },
            )
        }
        composable("profileContexts") {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode ?: return@composable
            if (mode == DeviceMode.ADULT) {
                val profile by app.adultProfileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
                val profileId = profile?.id ?: return@composable
                val vm: ProfileContextViewModel = viewModel(key = "profile-contexts-$profileId", factory = factory { ProfileContextViewModel(app.profileContextRepository, BuildConfig.DEMO_MODE) })
                val state by vm.state.collectAsStateWithLifecycle()
                val declarationsVm: AdultWeeklyDeclarationsViewModel = viewModel(
                    key = "weekly-declarations-$profileId",
                    factory = factory { AdultWeeklyDeclarationsViewModel(app.adultWeeklyDeclarationRepository, profileId, BuildConfig.DEMO_MODE) },
                )
                val declarationsState by declarationsVm.state.collectAsStateWithLifecycle()
                LaunchedEffect(state.adultAuthenticationRequired, declarationsState.adultAuthenticationRequired) {
                    if (state.adultAuthenticationRequired || declarationsState.adultAuthenticationRequired) {
                        nav.navigate("adultAuth") { popUpTo("adult") { inclusive = true } }
                    }
                }
                ProfileContextScreen(
                    state, declarationsState,
                    vm::beginCreate, vm::beginEdit, vm::delete, vm::type, vm::startDate, vm::endDate, vm::description, vm::save, vm::dismissForm,
                    declarationsVm::refresh, declarationsVm::beginCreate, declarationsVm::dismissForm, declarationsVm::device,
                    declarationsVm::assignmentVerified, declarationsVm::sharedPhone, declarationsVm::contextDeclared, declarationsVm::save,
                    declarationsVm::requestRevoke, declarationsVm::confirmRevoke, declarationsVm::cancelRevoke,
                ) { nav.popBackStack() }
            }
        }
        composable(SAME_DEVICE_MONITORING_ROUTE) {
            val vm: SameDeviceMonitoringViewModel = viewModel(
                factory = factory {
                    SameDeviceMonitoringViewModel(
                        app.profileRepository,
                        app.deviceRepository,
                        app.linkRepository,
                        BuildConfig.DEMO_MODE,
                    )
                },
            )
            val state by vm.state.collectAsStateWithLifecycle()
            LaunchedEffect(state.adultAuthenticationRequired) {
                if (state.adultAuthenticationRequired) {
                    nav.navigate("adultAuth") { popUpTo(SAME_DEVICE_MONITORING_ROUTE) { inclusive = true } }
                }
            }
            LaunchedEffect(state.ready) {
                if (state.ready) {
                    nav.navigate("monitoringConsent") { popUpTo(SAME_DEVICE_MONITORING_ROUTE) { inclusive = true } }
                }
            }
            SameDeviceMonitoringSetupScreen(state, vm::prepare) { nav.popBackStack() }
        }
        composable("monitoringConsent") {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            val mode = session.mode
            val adultActor = mode == DeviceMode.ADULT
            val allowed = adultActor || (mode == DeviceMode.CHILD && (session.adultAuthenticated || BuildConfig.DEMO_MODE))
            if (allowed) {
                val profileRepository = if (adultActor) app.adultProfileRepository else app.profileRepository
                val profile by profileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
                val profileId = profile?.id ?: return@composable
                val vm: MonitoringConsentViewModel = viewModel(
                    key = "monitoring-consent-$profileId",
                    factory = factory {
                        MonitoringConsentViewModel(
                            app.monitoringConsentRepository,
                            profileId,
                            BuildConfig.DEMO_MODE,
                            { authorizedProfileId ->
                                app.usageWorkController.resumeAfterMonitoringAuthorization(authorizedProfileId)
                                app.f12HistoricalWorkController.resumeAfterMonitoringAuthorization(authorizedProfileId)
                                app.f12RawEvidenceWorkController.resumeAfterMonitoringAuthorization(authorizedProfileId)
                            },
                        )
                    },
                )
                val state by vm.state.collectAsStateWithLifecycle()
                LaunchedEffect(state.adultAuthenticationRequired) {
                    if (state.adultAuthenticationRequired) {
                        val popUpRoute = if (mode == DeviceMode.CHILD) "monitoringConsent" else "adult"
                        nav.navigate("adultAuth") { popUpTo(popUpRoute) { inclusive = true } }
                    }
                }
                DisposableEffect(vm) {
                    vm.clearAcceptance()
                    onDispose { vm.clearAcceptance() }
                }
                MonitoringConsentScreen(state, vm::grant, vm::requestRevoke, vm::confirmRevoke, vm::cancelRevoke,
                    vm::setAcceptance, vm::showDataTreatmentInformation, vm::hideDataTreatmentInformation) { nav.popBackStack() }
            }
        }
        composable("linkedDevices") {
            val session by app.deviceSessionRepository.session.collectAsStateWithLifecycle(initialValue = DeviceSession())
            if (session.mode == DeviceMode.ADULT) {
                val profile by app.adultProfileRepository.profile.collectAsStateWithLifecycle(initialValue = null)
                val profileId = profile?.id ?: return@composable
                val vm: LinkedDevicesViewModel = viewModel(
                    key = "linked-devices-$profileId",
                    factory = factory { LinkedDevicesViewModel(app.adultDeviceRepository, profileId, BuildConfig.DEMO_MODE) },
                )
                val state by vm.state.collectAsStateWithLifecycle()
                LaunchedEffect(state.adultAuthenticationRequired) {
                    if (state.adultAuthenticationRequired) nav.navigate("adultAuth") { popUpTo("adult") { inclusive = true } }
                }
                LinkedDevicesScreen(state, vm::refresh, vm::requestDeactivate, vm::confirmDeactivate, vm::cancelDeactivate) { nav.popBackStack() }
            }
        }
    }
}

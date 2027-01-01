package org.compass.cng

import android.media.AudioManager
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import org.compass.cng.update.pollForUpdates
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.compass.cng.navigation.shouldOfferNavigationPip
import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.Location
import android.location.LocationListener
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.app.PictureInPictureParams
import android.util.Rational
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.navigation.NavigationForegroundService
import org.compass.cng.navigation.FollowLocationPolicy
import org.compass.cng.navigation.FollowLocationStabilizer
import org.compass.cng.navigation.NavigationLocation
import org.compass.cng.ui.route.LocationActivationDialog
import org.compass.cng.ui.route.PlannerStage
import org.compass.cng.ui.settings.FuelOnboarding
import org.compass.cng.ui.route.RoutePlannerScreen
import org.compass.cng.ui.route.RoutePlannerViewModel
import org.compass.cng.ui.theme.CompassTheme
import org.compass.cng.ui.theme.LocalCompassDarkTheme
import org.compass.cng.update.ClientUpdateDialog
import org.compass.cng.update.ClientUpdateViewModel

class MainActivity : FragmentActivity() {
    private val clientUpdateViewModel: ClientUpdateViewModel by viewModels()
    private val routePlannerViewModel: RoutePlannerViewModel by viewModels {
        val application = application as CompassApplication
        RoutePlannerViewModel.Factory(
            routingRepository = application.container.routingRepository,
            navigationSession = application.container.navigationSession,
            vehicleProfileRepository = application.container.vehicleProfileRepository,
            favoritePlaceRepository = application.container.favoritePlaceRepository,
            serverConnectionRepository = application.container.serverConnectionRepository,
            appPreferencesRepository = application.container.appPreferencesRepository,
            backendSystemInfoRepository = application.container.backendSystemInfoRepository,
            eventLogger = application.container.plannerEventLogger,
            backendAvailability = application.container.backendAvailability,
            offlineRoutingStatus = application.container.offlineRouting.status,
            offlinePlaceSearch = application.container.offlineRouting::searchPlaces,
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val followLocationStabilizer = FollowLocationStabilizer()
    private var followPollingActive = false
    private var registeredFollowProviders: Set<String> = emptySet()
    private val followCurrentLocationSignals = mutableListOf<CancellationSignal>()
    private val followLocationPoll = object : Runnable {
        override fun run() {
            if (!followPollingActive) return
            refreshFollowProviderSubscriptions()
            requestFreshFollowLocation()
            mainHandler.postDelayed(this, FollowLocationPolicy.POLL_INTERVAL_MILLIS)
        }
    }

    private val followLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            submitFollowLocation(location)
        }

        override fun onProviderEnabled(provider: String) {
            mainHandler.post { refreshFollowProviderSubscriptions() }
        }

        override fun onProviderDisabled(provider: String) {
            mainHandler.post { refreshFollowProviderSubscriptions() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as CompassApplication).container.offlineAssets.checkOnStartup()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                pollForUpdates { clientUpdateViewModel.check() }
            }
        }
        volumeControlStream = AudioManager.STREAM_MUSIC
        lifecycleScope.launch {
            combine(routePlannerViewModel.uiState, routePlannerViewModel.navigationState) { ui, nav ->
                shouldOfferNavigationPip(ui.stage == PlannerStage.NAVIGATION_PREVIEW, nav.phase)
            }.distinctUntilChanged().collect { updatePipParams() }
        }
        lifecycleScope.launch {
            routePlannerViewModel.arrivalNotice.collect { arrived ->
                if (arrived) {
                    routePlannerViewModel.completeArrival()
                    startFollowLocationUpdates()
                }
            }
        }
        window.decorView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updatePipParams()
        }
        enableEdgeToEdge()
        val systemBars = WindowCompat.getInsetsController(window, window.decorView)
        setContent {
            val plannerState by routePlannerViewModel.uiState.collectAsStateWithLifecycle()
            val navigationPermissions = remember {
                buildList {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
            }
            val locationPermissions = remember {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            }
            val navigationPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                val locationGranted = hasLocationPermission()
                val notificationsGranted = hasNotificationPermission()
                if (locationGranted && notificationsGranted) {
                    startNavigationService()
                } else {
                    routePlannerViewModel.navigationPermissionDenied(
                        locationGranted = locationGranted,
                        notificationsGranted = notificationsGranted,
                    )
                }
            }
            var locationActivationVisible by rememberSaveable { mutableStateOf(false) }
            val locationSettingsLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult(),
            ) {
                // The settings screen reports no result: useCurrentLocation checks the providers.
                useCurrentLocation()
            }
            val requestCurrentLocation = {
                if (enabledLocationProviders().isEmpty()) locationActivationVisible = true
                else useCurrentLocation()
            }
            val locationPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) { grants ->
                val locationGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
                if (locationGranted) {
                    startFollowLocationUpdates()
                    requestCurrentLocation()
                }
                else routePlannerViewModel.currentLocationUnavailable()
            }
            val followPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) { grants ->
                val locationGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
                if (locationGranted) startFollowLocationUpdates()
                else routePlannerViewModel.currentLocationUnavailable()
            }
            LaunchedEffect(Unit) {
                if (routePlannerViewModel.shouldResumeRestoredNavigation) {
                    if (hasNavigationPermissions()) {
                        startNavigationService(NavigationForegroundService.ACTION_START)
                    } else {
                        pendingStartAction = NavigationForegroundService.ACTION_START
                        navigationPermissionLauncher.launch(navigationPermissions)
                    }
                }
            }
            LaunchedEffect(plannerState.stage, plannerState.manualFuelPreference) {
                if (
                    plannerState.manualFuelPreference != null &&
                    plannerState.stage == PlannerStage.FOLLOW &&
                    !routePlannerViewModel.shouldResumeRestoredNavigation
                ) {
                    if (hasLocationPermission()) startFollowLocationUpdates()
                    else followPermissionLauncher.launch(locationPermissions)
                }
            }
            CompassTheme(themePreference = plannerState.appTheme) {
                val darkTheme = LocalCompassDarkTheme.current
                SideEffect {
                    systemBars.isAppearanceLightStatusBars = !darkTheme
                    systemBars.isAppearanceLightNavigationBars = !darkTheme
                }
                // The window theme follows the system; keep it on the app theme so that no frame
                // between two screens exposes a background of the opposite brightness.
                val windowBackground = MaterialTheme.colorScheme.background.toArgb()
                LaunchedEffect(windowBackground) {
                    window.setBackgroundDrawable(ColorDrawable(windowBackground))
                }
                if (plannerState.manualFuelPreference == null) {
                    FuelOnboarding(
                        error = plannerState.message,
                        liquidNotice = plannerState.liquidFuelSelectionNotice,
                        onComplete = routePlannerViewModel::updateManualFuels,
                    )
                    return@CompassTheme
                }
                if (locationActivationVisible) {
                    LocationActivationDialog(
                        onActivate = {
                            locationActivationVisible = false
                            try {
                                locationSettingsLauncher.launch(
                                    Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS),
                                )
                            } catch (_: ActivityNotFoundException) {
                                routePlannerViewModel.currentLocationUnavailable()
                            }
                        },
                        onDismiss = {
                            locationActivationVisible = false
                            routePlannerViewModel.currentLocationUnavailable()
                        },
                    )
                }
                ClientUpdateDialog(
                    viewModel = clientUpdateViewModel,
                    allowed = plannerState.stage != PlannerStage.NAVIGATION_PREVIEW,
                )
                RoutePlannerScreen(
                    viewModel = routePlannerViewModel,
                    onStartNavigation = {
                        if (hasNavigationPermissions()) {
                            startNavigationService(NavigationForegroundService.ACTION_START)
                        } else {
                            pendingStartAction = NavigationForegroundService.ACTION_START
                            navigationPermissionLauncher.launch(navigationPermissions)
                        }
                    },
                    onStartNavigationReplay = {
                        if (hasNavigationPermissions()) {
                            startNavigationService(NavigationForegroundService.ACTION_START_REPLAY)
                        } else {
                            pendingStartAction = NavigationForegroundService.ACTION_START_REPLAY
                            navigationPermissionLauncher.launch(navigationPermissions)
                        }
                    },
                    onRequestRouteUpdate = {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService.ACTION_TRIGGER_ROUTE_UPDATE
                            },
                        )
                    },
                    onRemoveNextStop = {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService.ACTION_REMOVE_NEXT_STOP
                            },
                        )
                    },
                    onPauseNavigationForRouteEditing = {
                        stopService(Intent(this, NavigationForegroundService::class.java))
                    },
                    onSimulateOffRoute = {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService.ACTION_SIMULATE_OFF_ROUTE
                            },
                        )
                    },
                    onReplaceUnavailableFuelStop = {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService
                                    .ACTION_REPLACE_UNAVAILABLE_FUEL_STOP
                            },
                        )
                    },
                    onVoiceGuidanceEnabledChange = { enabled ->
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService.ACTION_SET_VOICE_GUIDANCE
                                putExtra(
                                    NavigationForegroundService.EXTRA_VOICE_GUIDANCE_ENABLED,
                                    enabled,
                                )
                            },
                        )
                    },
                    onCompleteFuelStop = {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService.ACTION_COMPLETE_FUEL_STOP
                            },
                        )
                    },
                    onCompleteIntermediateStop = {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationForegroundService::class.java).apply {
                                action = NavigationForegroundService
                                    .ACTION_COMPLETE_INTERMEDIATE_STOP
                            },
                        )
                    },
                    onUseCurrentLocation = { endpoint ->
                        routePlannerViewModel.currentLocationRequested(endpoint)
                        if (hasLocationPermission()) {
                            requestCurrentLocation()
                        } else {
                            locationPermissionLauncher.launch(locationPermissions)
                        }
                    },
                    onStopNavigation = ::stopNavigationService,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as CompassApplication).container.backendAvailabilityMonitor.start()
        if (
            hasLocationPermission() &&
            routePlannerViewModel.uiState.value.stage == PlannerStage.FOLLOW
        ) {
            startFollowLocationUpdates()
        }
    }

    override fun onResume() {
        super.onResume()
        updatePipParams()
    }

    private fun supportsPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        val bounds = Rect()
        if (window.decorView.getGlobalVisibleRect(bounds) && !isInPictureInPictureMode) {
            builder.setSourceRectHint(bounds)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(isActiveNavigation())
            builder.setSeamlessResizeEnabled(false)
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (!supportsPip() || isFinishing || isDestroyed) return
        try {
            setPictureInPictureParams(pipParams())
        } catch (error: RuntimeException) {
            Log.w("CompassPiP", "Unable to update PiP parameters", error)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ prepares gesture-driven entry before this callback.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (!supportsPip() || !isActiveNavigation() || isInPictureInPictureMode || isFinishing) return
        try {
            if (!enterPictureInPictureMode(pipParams())) {
                Log.w("CompassPiP", "PiP entry declined by system; check app PiP permission")
            }
        } catch (error: RuntimeException) {
            Log.w("CompassPiP", "PiP entry unavailable", error)
        }
    }

    private fun isActiveNavigation(): Boolean = shouldOfferNavigationPip(
        routePlannerViewModel.uiState.value.stage == PlannerStage.NAVIGATION_PREVIEW,
        routePlannerViewModel.navigationState.value.phase,
    )

    override fun onStop() {
        (application as CompassApplication).container.backendAvailabilityMonitor.stop()
        stopFollowLocationUpdates()
        super.onStop()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun enabledLocationProviders(): List<String> {
        val manager = getSystemService(LocationManager::class.java)
        return enabledFollowLocationProviders(
            gpsEnabled = manager.isProviderEnabled(LocationManager.GPS_PROVIDER),
            networkEnabled = manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER),
        )
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNavigationPermissions(): Boolean =
        hasLocationPermission() && hasNotificationPermission()

    private var pendingStartAction: String = NavigationForegroundService.ACTION_START

    @SuppressLint("MissingPermission")
    private fun useCurrentLocation() {
        if (!hasLocationPermission()) {
            routePlannerViewModel.currentLocationUnavailable()
            return
        }
        val manager = getSystemService(LocationManager::class.java)
        val providers = enabledLocationProviders()
        if (providers.isEmpty()) {
            routePlannerViewModel.currentLocationUnavailable()
            return
        }
        val delivered = AtomicBoolean(false)
        val pending = AtomicInteger(providers.size)
        val cancellationSignals = providers.associateWith { CancellationSignal() }
        try {
            providers.forEach { provider ->
                LocationManagerCompat.getCurrentLocation(
                    manager,
                    provider,
                    requireNotNull(cancellationSignals[provider]),
                    ContextCompat.getMainExecutor(this),
                ) { location ->
                    if (location != null && delivered.compareAndSet(false, true)) {
                        cancellationSignals.values.forEach(CancellationSignal::cancel)
                        routePlannerViewModel.useCurrentLocation(
                            Coordinate(location.latitude, location.longitude),
                        )
                    } else if (pending.decrementAndGet() == 0 && !delivered.get()) {
                        routePlannerViewModel.currentLocationUnavailable()
                    }
                }
            }
        } catch (_: SecurityException) {
            // Runtime permission may be revoked between the explicit check and this call.
            routePlannerViewModel.currentLocationUnavailable()
        }
    }

    private fun startNavigationService(action: String = pendingStartAction) {
        pendingStartAction = NavigationForegroundService.ACTION_START
        stopFollowLocationUpdates()
        routePlannerViewModel.startNavigation()
        ContextCompat.startForegroundService(
            this,
            Intent(this, NavigationForegroundService::class.java).apply {
                this.action = action
            },
        )
    }

    private fun stopNavigationService() {
        routePlannerViewModel.stopNavigation()
        stopService(Intent(this, NavigationForegroundService::class.java))
        startFollowLocationUpdates()
    }

    @SuppressLint("MissingPermission")
    private fun startFollowLocationUpdates() {
        if (!hasLocationPermission()) return
        if (followPollingActive) return
        followLocationStabilizer.reset()
        followPollingActive = true
        refreshFollowProviderSubscriptions()
        requestFreshFollowLocation(force = true)
        mainHandler.removeCallbacks(followLocationPoll)
        mainHandler.postDelayed(followLocationPoll, FollowLocationPolicy.POLL_INTERVAL_MILLIS)
    }

    @SuppressLint("MissingPermission")
    private fun refreshFollowProviderSubscriptions() {
        if (!followPollingActive || !hasLocationPermission()) return
        val manager = getSystemService(LocationManager::class.java)
        val enabledProviders = enabledFollowLocationProviders(
            gpsEnabled = manager.isProviderEnabled(LocationManager.GPS_PROVIDER),
            networkEnabled = manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER),
        ).toSet()
        if (enabledProviders.isEmpty()) {
            manager.removeUpdates(followLocationListener)
            registeredFollowProviders = emptySet()
            routePlannerViewModel.followLocationUnavailable()
            return
        }
        try {
            if (enabledProviders != registeredFollowProviders) {
                manager.removeUpdates(followLocationListener)
                enabledProviders.forEach { provider ->
                    manager.requestLocationUpdates(
                        provider,
                        FOLLOW_LOCATION_INTERVAL_MILLIS,
                        FOLLOW_LOCATION_MINIMUM_DISTANCE_METERS,
                        followLocationListener,
                        Looper.getMainLooper(),
                    )
                }
                registeredFollowProviders = enabledProviders
            }
            val now = System.currentTimeMillis()
            enabledProviders.mapNotNull(manager::getLastKnownLocation)
                .filter { it.isUsableFollowFix(now) }
                .maxWithOrNull(compareBy<Location> { it.time }.thenBy { -it.accuracy })
                ?.let(::submitFollowLocation)
        } catch (_: SecurityException) {
            routePlannerViewModel.currentLocationUnavailable()
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestFreshFollowLocation(force: Boolean = false) {
        if (!followPollingActive || !hasLocationPermission()) return
        val current = routePlannerViewModel.uiState.value.followLocation
        if (!force && !FollowLocationPolicy.shouldRepoll(current, System.currentTimeMillis())) return
        val manager = getSystemService(LocationManager::class.java)
        val providers = registeredFollowProviders.ifEmpty {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter(manager::isProviderEnabled)
                .toSet()
        }
        followCurrentLocationSignals.forEach(CancellationSignal::cancel)
        followCurrentLocationSignals.clear()
        try {
            providers.forEach { provider ->
                val signal = CancellationSignal()
                followCurrentLocationSignals += signal
                LocationManagerCompat.getCurrentLocation(
                    manager,
                    provider,
                    signal,
                    ContextCompat.getMainExecutor(this),
                ) { location ->
                    location?.let(::submitFollowLocation)
                }
            }
        } catch (_: SecurityException) {
            routePlannerViewModel.currentLocationUnavailable()
        }
    }

    private fun stopFollowLocationUpdates() {
        followPollingActive = false
        mainHandler.removeCallbacks(followLocationPoll)
        followCurrentLocationSignals.forEach(CancellationSignal::cancel)
        followCurrentLocationSignals.clear()
        getSystemService(LocationManager::class.java).removeUpdates(followLocationListener)
        registeredFollowProviders = emptySet()
        followLocationStabilizer.reset()
    }

    private fun submitFollowLocation(location: Location) {
        if (!followPollingActive) return
        if (!location.isUsableFollowFix(System.currentTimeMillis())) return
        followLocationStabilizer.update(location.toNavigationLocation())
            ?.let(routePlannerViewModel::updateFollowLocation)
    }

    private fun Location.toNavigationLocation() = NavigationLocation(
        coordinate = Coordinate(latitude, longitude),
        accuracyMeters = accuracy.toDouble(),
        speedMetersPerSecond = speed.takeIf { hasSpeed() }?.toDouble(),
        bearingDegrees = bearing.takeIf { hasBearing() }?.toDouble(),
        timestampEpochMillis = time,
        receivedAtEpochMillis = System.currentTimeMillis(),
    )

    private fun Location.isUsableFollowFix(nowEpochMillis: Long): Boolean =
        latitude.isFinite() && longitude.isFinite() && accuracy.isFinite() &&
            accuracy in 0f..FollowLocationPolicy.CAMERA_MAXIMUM_ACCURACY_METERS.toFloat() &&
            time in (nowEpochMillis - FollowLocationPolicy.CAMERA_FIX_MAX_AGE_MILLIS)..
            (nowEpochMillis + FollowLocationPolicy.MAXIMUM_FUTURE_SKEW_MILLIS)

    private companion object {
        const val FOLLOW_LOCATION_INTERVAL_MILLIS = 1_000L
        const val FOLLOW_LOCATION_MINIMUM_DISTANCE_METERS = 0f
    }
}

internal fun enabledFollowLocationProviders(gpsEnabled: Boolean, networkEnabled: Boolean): List<String> = buildList {
    if (gpsEnabled) add(LocationManager.GPS_PROVIDER)
    if (networkEnabled) add(LocationManager.NETWORK_PROVIDER)
}

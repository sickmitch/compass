package org.compass.cng.ui.map

import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.compass.cng.R
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.NavigationTiming
import org.compass.cng.navigation.GpsStatus
import org.compass.cng.navigation.NavigationCameraController
import org.compass.cng.navigation.NavigationCameraMode
import org.compass.cng.navigation.NavigationPosition
import org.compass.cng.navigation.NavigationRoute
import org.compass.cng.navigation.NavigationState
import org.compass.cng.navigation.VisualRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NavigationFrameRendererTest {
    @Test
    fun framesMoveTheFollowCameraAtTheExistingAnchorAndStopWhenHidden() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val origin = Coordinate(45.0, 9.0)
        val destination = Coordinate(45.0, 9.004)
        val route = NavigationRoute(
            routeId = "frame-renderer",
            origin = origin,
            destination = destination,
            totalDistanceMeters = 315.0,
            drivingDurationSeconds = 25.0,
            totalTripDurationSeconds = 25.0,
            geometry = listOf(origin, destination),
            legs = emptyList(),
            maneuvers = emptyList(),
            fuelStops = emptyList(),
            timing = NavigationTiming.legacy(drivingDurationSeconds = 25.0),
            provider = "fixture",
        )
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var mapView: MapView
            lateinit var renderer: NavigationFrameRenderer
            lateinit var map: MapLibreMap
            val loaded = CountDownLatch(1)
            val camera = NavigationCameraController()
            scenario.onActivity { activity ->
                mapView = MapView(activity)
                val puck = NavigationPuckView(activity)
                puck.appearance(R.drawable.ic_navigation_vehicle)
                activity.setContentView(FrameLayout(activity).apply {
                    addView(mapView, FrameLayout.LayoutParams(-1, -1))
                    addView(puck, FrameLayout.LayoutParams(-1, -1))
                })
                mapView.onCreate(Bundle())
                mapView.onStart()
                mapView.onResume()
                renderer = NavigationFrameRenderer(
                    VisualRoute(route.geometry, origin), camera, puck, NavigationRouteLine(route.geometry),
                )
                mapView.getMapAsync { ready ->
                    map = ready
                    map.setStyle(org.maplibre.android.maps.Style.Builder().fromJson(EMPTY_STYLE)) {
                        renderer.attach(map)
                        renderer.setVisible(true)
                        loaded.countDown()
                    }
                }
            }
            try {
                assertTrue("local map style loaded", loaded.await(10, TimeUnit.SECONDS))
                val moved = CountDownLatch(1)
                val now = System.currentTimeMillis()
                instrumentation.runOnMainSync {
                    map.addOnCameraMoveListener {
                        if ((map.cameraPosition.target?.longitude ?: 0.0) > origin.longitude + 0.00002) {
                            moved.countDown()
                        }
                    }
                    renderer.input(
                        NavigationState(
                            route = route,
                            navigationPosition = NavigationPosition(origin, 0, 14.0, 90.0, 5.0, now),
                            gpsStatus = GpsStatus.ACTIVE,
                        ),
                        NavigationCameraMode.FOLLOW, 32, false, null,
                    )
                }
                assertTrue("camera moved from predicted progress", moved.await(5, TimeUnit.SECONDS))
                var stoppedAt = 0.0
                instrumentation.runOnMainSync {
                    val target = requireNotNull(map.cameraPosition.target)
                    val point = map.projection.toScreenLocation(target)
                    assertEquals(map.width / 2f, point.x, 3f)
                    assertEquals((map.height - 32) * 0.75f, point.y, 3f)
                    renderer.setVisible(false)
                    stoppedAt = target.longitude
                }
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    assertEquals(stoppedAt, requireNotNull(map.cameraPosition.target).longitude, 0.0)
                }
            } finally {
                scenario.onActivity {
                    renderer.dispose()
                    mapView.onPause()
                    mapView.onStop()
                    mapView.onDestroy()
                }
            }
        }
    }

    private companion object {
        const val EMPTY_STYLE = """{"version":8,"sources":{},"layers":[]}"""
    }
}

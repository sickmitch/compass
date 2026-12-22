package org.compass.cng.ui.map

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.Choreographer
import android.view.View
import org.compass.cng.navigation.GpsStatus
import org.compass.cng.navigation.NavigationCameraController
import org.compass.cng.navigation.NavigationCameraMode
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationState
import org.compass.cng.navigation.NavigationVisualMotion
import org.compass.cng.navigation.OffRouteStatus
import org.compass.cng.navigation.VisualRoute
import org.compass.cng.navigation.followTopPaddingPixels
import org.compass.cng.navigation.resolvedBearingDegrees
import org.compass.cng.navigation.tracksVehiclePosition
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap

/** Screen-space drawing of the existing puck. No GeoJSON is serialized on a display frame. */
internal class NavigationPuckView(context: Context) : View(context) {
    private var arrow: Drawable? = null
    private var x = 0f
    private var y = 0f
    private var angle = 0f
    private var scale = 1f
    private var ready = false

    fun appearance(drawableRes: Int) {
        arrow = context.getDrawable(drawableRes)?.apply {
            setBounds(-intrinsicWidth / 2, -intrinsicHeight / 2,
                intrinsicWidth - intrinsicWidth / 2, intrinsicHeight - intrinsicHeight / 2)
        }
        invalidate()
    }

    fun place(x: Float, y: Float, angle: Float, scale: Float) {
        if (ready && x == this.x && y == this.y && angle == this.angle && scale == this.scale) return
        this.x = x
        this.y = y
        this.angle = angle
        this.scale = scale
        ready = true
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!ready) return
        val save = canvas.save()
        canvas.translate(x, y)
        canvas.rotate(angle)
        canvas.scale(scale, scale)
        arrow?.draw(canvas)
        canvas.restoreToCount(save)
    }
}

/** UI-thread renderer. Only the frame callback moves the follow camera and splits the route line. */
internal class NavigationFrameRenderer(
    private val route: VisualRoute,
    private val cameraController: NavigationCameraController,
    private val puck: NavigationPuckView,
    private val routeLine: NavigationRouteLine,
) : Choreographer.FrameCallback {
    private val motion = NavigationVisualMotion(route, cameraController.visualConfig)
    private val choreographer = Choreographer.getInstance()
    private val coordinate = LatLng()
    private val cameraBuilder = CameraPosition.Builder()
    private val cameraListener = MapLibreMap.OnCameraMoveListener {
        if (visible && (!mode.tracksVehiclePosition || gesture)) drawPuck()
    }
    private var pending = false
    private var visible = false
    private var map: MapLibreMap? = null
    private var mode = NavigationCameraMode.FOLLOW
    private var obstruction = 0
    private var gesture = false
    private var manualZoom: Double? = null
    private var lastCamera: CameraPosition? = null
    private var lastState: NavigationState? = null

    fun attach(map: MapLibreMap) {
        if (this.map === map) return
        this.map?.removeOnCameraMoveListener(cameraListener)
        this.map = map
        map.addOnCameraMoveListener(cameraListener)
        requestFrame()
    }

    fun setVisible(visible: Boolean) {
        if (this.visible == visible) return
        this.visible = visible
        if (visible) requestFrame() else {
            choreographer.removeFrameCallback(this)
            pending = false
            motion.freeze()
        }
    }

    fun dispose() {
        setVisible(false)
        map?.removeOnCameraMoveListener(cameraListener)
        map = null
    }

    fun input(state: NavigationState, mode: NavigationCameraMode, obstruction: Int,
              gesture: Boolean, manualZoom: Double?) {
        val cameraChanged = this.mode != mode || this.obstruction != obstruction ||
            this.gesture != gesture || this.manualZoom != manualZoom
        val previous = lastState
        if (!this.mode.tracksVehiclePosition && mode.tracksVehiclePosition) {
            map?.cameraPosition?.let { motion.seedOptics(it.zoom, it.tilt) }
        }
        this.mode = mode
        this.obstruction = obstruction
        this.gesture = gesture
        this.manualZoom = manualZoom
        if (manualZoom != null) motion.pose.zoom = manualZoom
        lastState = state
        val targetChanged = previous == null ||
            previous.navigationPosition != state.navigationPosition ||
            previous.distanceToNextManeuverMeters != state.distanceToNextManeuverMeters ||
            previous.currentManeuver != state.currentManeuver ||
            previous.nextManeuver != state.nextManeuver
        val eligibilityChanged = previous?.gpsStatus != state.gpsStatus ||
            previous.offRouteStatus != state.offRouteStatus || previous.phase != state.phase
        if (!cameraChanged && !targetChanged && !eligibilityChanged) return
        if (cameraChanged) lastCamera = null
        if (targetChanged || cameraChanged) {
            val instruction = cameraController.instruction(state)
            motion.optics(instruction.zoom, if (mode == NavigationCameraMode.NORTH_UP) 0.0
                else instruction.pitchDegrees, instruction.bearingDegrees)
        }
        val position = state.navigationPosition
        val tracking = state.gpsStatus == GpsStatus.ACTIVE && state.offRouteStatus == OffRouteStatus.ON_ROUTE &&
            state.phase !in pausedPhases
        if (tracking && position != null) {
            val receivedAt = state.rawLocation
                ?.takeIf { it.timestampEpochMillis == position.timestampEpochMillis }
                ?.receivedAtEpochMillis
                ?: position.timestampEpochMillis
            motion.accept(position, System.nanoTime(), System.currentTimeMillis() - receivedAt)
        } else {
            // Show a matched anchor even before the first live fix (preview or restored navigation).
            if (previous == null && position != null) motion.accept(position, System.nanoTime(), 0)
            motion.freeze()
        }
        requestFrame()
    }

    fun requestFrame() {
        if (!pending && visible && map != null) {
            motion.resetClock()
            pending = true
            choreographer.postFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        pending = false
        if (!visible || !puck.isAttachedToWindow) return
        val map = map ?: return
        val active = motion.frame(frameTimeNanos)
        val pose = motion.pose
        coordinate.latitude = pose.latitude
        coordinate.longitude = pose.longitude
        if (mode.tracksVehiclePosition && !gesture) {
            val config = cameraController.config
            val height = map.height.toInt()
            val bottom = obstruction.coerceIn(0, height)
            val top = followTopPaddingPixels(height, config.followPuckVerticalFraction, bottom)
            val bearing = requireNotNull(mode.resolvedBearingDegrees(pose.heading))
            val previous = lastCamera
            val zoom = manualZoom ?: pose.zoom
            if (previous == null || previous.target?.latitude != pose.latitude ||
                previous.target?.longitude != pose.longitude || previous.bearing != bearing ||
                previous.zoom != zoom || previous.tilt != pose.pitch ||
                previous.padding?.get(1) != top || previous.padding?.get(3) != bottom.toDouble()
            ) {
                val camera = cameraBuilder.target(LatLng(pose.latitude, pose.longitude))
                    .bearing(bearing).zoom(zoom).tilt(pose.pitch)
                    .padding(0.0, top, 0.0, bottom.toDouble()).build()
                lastCamera = camera
                map.moveCamera(CameraUpdateFactory.newCameraPosition(camera))
            }
        }
        drawPuck()
        // Same pose as the puck, so the remaining line never trails behind it.
        map.style?.takeIf { it.isFullyLoaded }?.let {
            routeLine.update(it, route.segmentAt(pose.distance), pose.latitude, pose.longitude)
        }
        if (active) {
            pending = true
            choreographer.postFrameCallback(this)
        }
    }

    private fun drawPuck() {
        val map = map ?: return
        val following = mode.tracksVehiclePosition && !gesture
        val camera = if (following) lastCamera ?: map.cameraPosition else map.cameraPosition
        val fraction = ((camera.zoom - NAVIGATION_PUCK_MIN_SCALE_ZOOM) /
            (NAVIGATION_PUCK_FULL_SCALE_ZOOM - NAVIGATION_PUCK_MIN_SCALE_ZOOM)).coerceIn(0.0, 1.0)
        val scale = NAVIGATION_PUCK_MIN_ICON_SCALE +
            (NAVIGATION_PUCK_ICON_SCALE - NAVIGATION_PUCK_MIN_ICON_SCALE) * fraction.toFloat()
        val point = if (following) null else map.projection.toScreenLocation(coordinate)
        val angle = if (following && mode == NavigationCameraMode.FOLLOW) 0f
            else (motion.pose.heading - camera.bearing).toFloat()
        puck.place(
            point?.x ?: map.width / 2f,
            point?.y ?: (map.height - obstruction.toFloat().coerceIn(0f, map.height)) *
                cameraController.config.followPuckVerticalFraction.toFloat(),
            angle, scale,
        )
    }

    private companion object {
        val pausedPhases = setOf(NavigationPhase.AT_FUEL_STOP, NavigationPhase.AT_INTERMEDIATE_STOP,
            NavigationPhase.REROUTING, NavigationPhase.GPS_LOST, NavigationPhase.ARRIVED)
    }
}

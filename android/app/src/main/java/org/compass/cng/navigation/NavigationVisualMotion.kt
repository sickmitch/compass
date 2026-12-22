package org.compass.cng.navigation

import org.compass.cng.domain.model.Coordinate
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

internal data class NavigationVisualConfig(
    /** Time over which the gap between puck and dead-reckoned estimate is closed. */
    val correctionSeconds: Double = 0.9,
    val velocityResponseSeconds: Double = 0.3,
    val speedSmoothingSeconds: Double = 0.6,
    val headingSmoothingSeconds: Double = 0.55,
    val opticsSmoothingSeconds: Double = 1.5,
    /** Dead reckoning continues this long after a fix, so 1 Hz or missed fixes never stall the puck. */
    val maximumPredictionSeconds: Double = 3.0,
    val maximumPredictionMeters: Double = 120.0,
    val stopSpeed: Double = 0.7,
    val resumeSpeed: Double = 1.3,
    val stationaryDeadbandMeters: Double = 4.5,
    val discontinuityMeters: Double = 250.0,
    /** The puck only moves backward when a fix lands this far behind it. */
    val backwardToleranceMeters: Double = 20.0,
    val maximumFrameSeconds: Double = 0.05,
    val headingLookAheadSeconds: Double = 0.35,
    /** Share of route progress between fixes blended into the reported GPS speed. */
    val progressSpeedWeight: Double = 0.3,
    val predictionBrakeMetersPerSecondSquared: Double = 40.0,
)

internal class VisualNavigationPose {
    var latitude = 0.0
    var longitude = 0.0
    var heading = 0.0
    var zoom = 0.0
    var pitch = 0.0
    var distance = 0.0
    var speed = 0.0
}

/** Geometry indexed once per route. Fixes project only onto their matched segment. */
internal class VisualRoute(geometry: List<Coordinate>, origin: Coordinate) {
    private val points = if (geometry.size >= 2) geometry else listOf(origin, origin)
    private val offsets = DoubleArray(points.size).apply {
        for (i in 1 until size) this[i] = this[i - 1] + distanceMeters(points[i - 1], points[i])
    }
    val length = offsets.last()

    fun distanceAt(position: NavigationPosition): Double {
        val i = position.routeSegmentIndex.coerceIn(0, points.lastIndex - 1)
        val a = points[i]
        val b = points[i + 1]
        val dx = b.longitude - a.longitude
        val dy = b.latitude - a.latitude
        val scale = kotlin.math.cos(Math.toRadians(a.latitude))
        val denominator = dx * dx * scale * scale + dy * dy
        val fraction = if (denominator > 0) {
            ((position.coordinate.longitude - a.longitude) * dx * scale * scale +
                (position.coordinate.latitude - a.latitude) * dy) / denominator
        } else 0.0
        return offsets[i] + (offsets[i + 1] - offsets[i]) * fraction.coerceIn(0.0, 1.0)
    }

    /** Index of the segment (vertex i to i + 1) that contains [distance] along the route. */
    fun segmentAt(distance: Double): Int {
        val found = offsets.binarySearch(distance.coerceIn(0.0, length))
        return (if (found >= 0) found else -found - 2).coerceIn(0, points.lastIndex - 1)
    }

    fun sample(distance: Double, into: VisualNavigationPose) {
        val d = distance.coerceIn(0.0, length)
        val i = segmentAt(d)
        val a = points[i]
        val b = points[i + 1]
        val segment = offsets[i + 1] - offsets[i]
        val fraction = if (segment > 0) (d - offsets[i]) / segment else 0.0
        into.latitude = a.latitude + (b.latitude - a.latitude) * fraction
        into.longitude = a.longitude + (b.longitude - a.longitude) * fraction
    }
}

/**
 * Pure display clock. The puck dead-reckons continuously from the latest matched fix at the
 * measured speed and steers towards that estimate, so it keeps moving between fixes instead of
 * waiting for them. Neither predicted nor corrected progress is sent back to navigation.
 */
internal class NavigationVisualMotion(
    private val route: VisualRoute,
    private val config: NavigationVisualConfig = NavigationVisualConfig(),
) {
    val pose = VisualNavigationPose()
    private val lookAheadPose = VisualNavigationPose()
    private var timestamp: Long? = null
    private var fixAt = 0L
    private var frameAt = 0L
    private var fixDistance = 0.0
    private var rawFixDistance = 0.0
    private var measuredSpeed = 0.0
    private var filteredSpeed = 0.0
    private var velocity = 0.0
    private var horizon = 0.0
    private var predictionLimit = 0.0
    private var standing = true
    private var tracking = false
    private var headingTarget = 0.0
    private var zoomTarget = 0.0
    private var pitchTarget = 0.0
    private var opticsInitialized = false

    init { route.sample(0.0, pose) }

    fun optics(zoom: Double, pitch: Double, initialHeading: Double) {
        zoomTarget = zoom
        pitchTarget = pitch
        if (!opticsInitialized) {
            opticsInitialized = true
            pose.zoom = zoom
            pose.pitch = pitch
            if (timestamp == null) pose.heading = initialHeading
        }
    }

    fun seedOptics(zoom: Double, pitch: Double) {
        pose.zoom = zoom
        pose.pitch = pitch
    }

    fun accept(position: NavigationPosition, now: Long, ageMillis: Long) {
        val previous = timestamp
        if (previous != null && position.timestampEpochMillis <= previous) return
        val distance = route.distanceAt(position)
        val gpsSpeed = position.speedMetersPerSecond.takeIf { it.isFinite() }?.coerceIn(0.0, 65.0) ?: 0.0
        val accuracy = position.horizontalAccuracyMeters.takeIf { it.isFinite() }?.coerceIn(0.0, 50.0)
            ?: 50.0
        val deadband = (config.stationaryDeadbandMeters + (accuracy - 8.0) * 0.08)
            .coerceIn(4.0, 8.0)
        standing = if (standing) gpsSpeed < config.resumeSpeed else gpsSpeed <= config.stopSpeed
        val reset = previous == null || abs(distance - pose.distance) > config.discontinuityMeters
        val fixSeconds = previous?.let { (position.timestampEpochMillis - it) / 1000.0 }
        // Route length and ground speed can disagree slightly (polyline shortcuts, Doppler bias).
        // Blending observed progress keeps the dead-reckoned estimate aligned with later fixes.
        val speed = if (!reset && !standing && fixSeconds != null && fixSeconds in 0.2..3.0) {
            val progress = ((distance - rawFixDistance) / fixSeconds).coerceIn(0.0, 65.0)
            gpsSpeed + (progress - gpsSpeed) * config.progressSpeedWeight
        } else gpsSpeed
        timestamp = position.timestampEpochMillis
        tracking = true
        fixAt = now - ageMillis.coerceIn(0, 60_000) * 1_000_000L
        horizon = config.maximumPredictionSeconds * (1 - accuracy / 100)
        measuredSpeed = if (standing) 0.0 else speed
        predictionLimit = minOf(config.maximumPredictionMeters, measuredSpeed * horizon)
        rawFixDistance = distance
        fixDistance = if (!reset && standing && abs(distance - pose.distance) <= deadband) {
            pose.distance
        } else distance
        if (!standing || reset) headingTarget = position.bearingDegrees.takeIf { it.isFinite() } ?: pose.heading
        if (reset) {
            pose.distance = distance
            velocity = 0.0
            pose.speed = 0.0
            filteredSpeed = measuredSpeed
            pose.heading = headingTarget
            route.sample(distance, pose)
        }
    }

    fun freeze() {
        tracking = false
        velocity = 0.0
        pose.speed = 0.0
        filteredSpeed = 0.0
        frameAt = 0L
    }

    fun resetClock() { frameAt = 0L }

    /** Updates the reusable pose and returns whether another frame can improve it. */
    fun frame(now: Long): Boolean {
        val dt = if (frameAt == 0L) 0.0 else
            ((now - frameAt) / 1e9).coerceIn(0.0, config.maximumFrameSeconds)
        frameAt = now
        val age = ((now - fixAt) / 1e9).coerceAtLeast(0.0)
        val coasting = tracking && measuredSpeed > 0 && age < horizon && pose.distance < route.length
        var moving = false
        if (tracking) {
            filteredSpeed = smooth(filteredSpeed, measuredSpeed, dt, config.speedSmoothingSeconds)
            val limit = (fixDistance + predictionLimit).coerceAtMost(route.length)
            // Where the vehicle is now, dead-reckoned from the last fix at its measured speed.
            val estimate = (fixDistance + measuredSpeed * minOf(age, horizon)).coerceIn(0.0, limit)
            val error = estimate - pose.distance
            val feed = if (coasting) filteredSpeed else 0.0
            // Forward-only unless a fix lands well behind the puck: small overshoots are absorbed
            // by slowing down, never by moving backwards.
            val floor = if (error < -config.backwardToleranceMeters) -12.0 else 0.0
            val desiredSpeed = (feed + error / config.correctionSeconds).coerceIn(floor, 72.0)
            velocity = smooth(velocity, desiredSpeed, dt, config.velocityResponseSeconds)
            if (floor == 0.0) velocity = velocity.coerceAtLeast(0.0)
            // Bound the lead over the last measured fix, tapering instead of hitting the bound.
            // A puck already past the bound (the vehicle braked) decelerates instead of halting.
            val headroom = limit - pose.distance
            if (velocity > 0) {
                velocity = if (headroom > 0) {
                    velocity.coerceAtMost(sqrt(2 * config.predictionBrakeMetersPerSecondSquared * headroom))
                } else (velocity - config.predictionBrakeMetersPerSecondSquared * dt).coerceAtLeast(0.0)
            }
            val step = if (headroom > 0) (velocity * dt).coerceAtMost(headroom) else velocity * dt
            val next = (pose.distance + step).coerceIn(0.0, route.length)
            if (dt > 0) pose.speed = (next - pose.distance) / dt
            if (next != pose.distance) {
                pose.distance = next
                route.sample(next, pose)
            }
            moving = coasting || abs(pose.speed) > 0.025 || abs(error) > 0.04
            if (!standing && abs(pose.speed) > 0.3) {
                route.sample(next + (filteredSpeed * config.headingLookAheadSeconds).coerceIn(2.0, 9.0), lookAheadPose)
                val dx = (lookAheadPose.longitude - pose.longitude) *
                    kotlin.math.cos(Math.toRadians(pose.latitude))
                val dy = lookAheadPose.latitude - pose.latitude
                if (dx != 0.0 || dy != 0.0) {
                    headingTarget = Math.toDegrees(kotlin.math.atan2(dx, dy))
                }
            }
        }
        val turn = signedBearingDifference(pose.heading, headingTarget)
        pose.heading = normalizeBearing(pose.heading + turn * weight(dt, config.headingSmoothingSeconds))
        pose.zoom = smooth(pose.zoom, zoomTarget, dt, config.opticsSmoothingSeconds)
        pose.pitch = smooth(pose.pitch, pitchTarget, dt, config.opticsSmoothingSeconds)
        return moving || abs(turn) > 0.1 || abs(pose.zoom - zoomTarget) > 0.002 ||
            abs(pose.pitch - pitchTarget) > 0.05
    }

    private fun smooth(from: Double, to: Double, dt: Double, seconds: Double): Double =
        from + (to - from) * weight(dt, seconds)

    private fun weight(dt: Double, seconds: Double): Double = 1 - exp(-dt / seconds)
}

package org.compass.cng.navigation

import org.compass.cng.domain.model.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NavigationVisualMotionTest {
    @Test
    fun segmentAtLocatesTheSegmentContainingTheDistance() {
        val route = VisualRoute(listOf(at(0.0), at(100.0), at(150.0), at(400.0)), at(0.0))

        assertEquals(0, route.segmentAt(-5.0))
        assertEquals(0, route.segmentAt(40.0))
        assertEquals(1, route.segmentAt(101.0))
        assertEquals(1, route.segmentAt(120.0))
        assertEquals(2, route.segmentAt(151.0))
        // The last vertex still belongs to the final segment, so its end vertex exists.
        assertEquals(2, route.segmentAt(route.length))
        assertEquals(2, route.segmentAt(route.length + 50.0))
    }

    @Test
    fun steadySpeedSurvivesRegularAndIrregularFixes() {
        for (intervals in listOf(listOf(500), listOf(340, 630, 400, 710))) {
            val replay = Replay()
            var time = 0L
            var previousSpeed = 0.0
            repeat(24) { index ->
                replay.fix(east = time * 0.012, speed = 12.0, time = time)
                time += intervals[index % intervals.size]
                replay.advance(time) {
                    if (it > 2_000) {
                        val pose = replay.motion.pose
                        assertTrue("speed at ${it}ms: ${pose.speed}", pose.speed in 8.0..16.0)
                        assertTrue("speed change at ${it}ms: $previousSpeed -> ${pose.speed}", abs(pose.speed - previousSpeed) < 1.0)
                        assertTrue("prediction error at ${it}ms", abs(pose.distance - it * 0.012) < 3.0)
                    }
                    previousSpeed = replay.motion.pose.speed
                }
            }
        }
    }

    @Test
    fun oneHertzAndMissedFixesNeverStallThePuck() {
        // Most phones deliver GNSS at 1 Hz whatever interval is requested; fixes also go missing.
        for (intervals in listOf(listOf(1_000), listOf(1_000, 1_000, 2_000, 1_000))) {
            val replay = Replay()
            var time = 0L
            var previousSpeed = 0.0
            repeat(16) { index ->
                replay.fix(east = time * 0.025, speed = 25.0, time = time)
                time += intervals[index % intervals.size]
                replay.advance(time) {
                    if (it > 3_000) {
                        val pose = replay.motion.pose
                        assertTrue("stall at ${it}ms: ${pose.speed}", pose.speed in 21.0..29.0)
                        assertTrue("speed change at ${it}ms: $previousSpeed -> ${pose.speed}",
                            abs(pose.speed - previousSpeed) < 0.6)
                        assertTrue("lag at ${it}ms: ${pose.distance}", abs(pose.distance - it * 0.025) < 4.0)
                    }
                    previousSpeed = replay.motion.pose.speed
                }
            }
        }
    }

    @Test
    fun smallBackwardCorrectionsSlowThePuckInsteadOfReversingIt() {
        val replay = Replay()
        var time = 0L
        repeat(6) {
            replay.fix(east = 100.0 + time * 0.012, speed = 12.0, time = time)
            time += 1_000
            replay.advance(time)
        }
        val ahead = replay.motion.pose.distance
        replay.fix(east = ahead - 8.0, speed = 12.0, time = time)
        var previous = ahead
        replay.advance(time + 2_000) {
            assertTrue("moved backwards at ${it}ms", replay.motion.pose.distance >= previous)
            previous = replay.motion.pose.distance
        }
    }

    @Test
    fun stationaryNoiseAndAmbiguousSpeedDoNotRestartThePuck() {
        val replay = Replay()
        replay.fix(east = 20.0, speed = 0.0)
        val anchor = replay.motion.pose.distance
        repeat(12) { index ->
            val time = index * 500L
            replay.advance(time)
            replay.fix(east = if (index % 2 == 0) 17.0 else 24.0, speed = 1.0, time = time)
        }
        replay.advance(6_100)
        assertEquals(anchor, replay.motion.pose.distance, 0.001)
        assertEquals(0.0, replay.motion.pose.speed, 0.001)
        assertFalse(replay.motion.frame(replay.nanos(6_120)))
    }

    @Test
    fun accelerationAndBrakingPreserveProgressThroughRestarts() {
        val replay = Replay()
        val speeds = listOf(0.0, 3.0, 6.0, 9.0, 12.0, 12.0, 8.0, 4.0, 0.5, 0.0, 0.0, 0.0, 3.0, 6.0)
        var distance = 10.0
        var previousSpeed = 0.0
        speeds.forEachIndexed { index, speed ->
            val time = index * 500L
            replay.fix(east = distance, speed = speed, time = time)
            replay.advance(time + 500) {
                val visualSpeed = replay.motion.pose.speed
                assertTrue("speed change at ${it}ms: $previousSpeed -> $visualSpeed",
                    abs(visualSpeed - previousSpeed) < 5.0)
                previousSpeed = visualSpeed
            }
            distance += (speed + (speeds.getOrNull(index + 1) ?: speed)) / 4
        }
        assertTrue(replay.motion.pose.speed > 2)
    }

    @Test
    fun indexedGeometryKeepsThePuckOnCurvesAndRoundaboutSegments() {
        val points = listOf(at(0.0), at(25.0), at(35.0, 10.0), at(35.0, 20.0),
            at(25.0, 30.0), at(15.0, 30.0))
        val replay = Replay(points)
        replay.fix(east = 18.0, speed = 12.0)
        replay.advance(500)
        replay.fix(east = 24.0, speed = 12.0, time = 500)
        replay.advance(1_000)
        replay.fix(east = 28.5, north = 3.5, segment = 1, speed = 12.0, time = 1_000)
        replay.advance(1_500) {
            val pose = replay.motion.pose
            val east = pose.longitude * METERS_PER_DEGREE
            val north = pose.latitude * METERS_PER_DEGREE
            if (east > 25) assertEquals(east - 25.0, north, 0.00001)
            else assertEquals(0.0, north, 0.00001)
        }
        assertTrue(replay.motion.pose.longitude > at(25.0).longitude)
        assertTrue(replay.motion.pose.heading in 40.0..85.0)
    }

    @Test
    fun boundsLateFixesAndFreezesOnSignalLoss() {
        val replay = Replay()
        replay.fix(east = 30.0, speed = 14.0, age = 600)
        replay.advance(6_000) {
            assertTrue(replay.motion.pose.distance <= 30 + 14 * 3.0 * 0.95 + 0.03)
        }
        assertFalse(replay.motion.frame(replay.nanos(6_010)))
        replay.motion.freeze()
        val frozen = replay.motion.pose.distance
        replay.fix(east = 40.0, speed = 14.0, time = 0)
        replay.advance(7_000)
        assertEquals(frozen, replay.motion.pose.distance, 0.0)
        replay.fix(east = frozen + 8.0, speed = 14.0, time = 7_000)
        replay.advance(7_400)
        assertTrue(replay.motion.pose.distance > frozen)
    }

    @Test
    fun newRouteStartsAtItsMatchedFixAndSmoothsOpticsIndependently() {
        val replay = Replay(listOf(at(0.0, 100.0), at(500.0, 100.0)))
        val motion = replay.motion
        motion.optics(16.0, 45.0, 90.0)
        replay.fix(east = 10.0, north = 100.0, speed = 6.0)
        assertEquals(at(10.0, 100.0).latitude, motion.pose.latitude, 0.000001)
        assertEquals(at(10.0, 100.0).longitude, motion.pose.longitude, 0.000001)
        motion.optics(18.0, 0.0, 0.0)
        replay.advance(1_500)
        assertEquals(17.25, motion.pose.zoom, 0.03)
        assertEquals(16.7, motion.pose.pitch, 0.2)
    }

    @Test
    fun longRouteReplayReusesOnePose() {
        val points = List(200_000) { at(it.toDouble()) }
        val replay = Replay(points)
        val pose = replay.motion.pose
        var time = 0L
        val started = System.nanoTime()
        repeat(600) { index ->
            val distance = 10_000 + index * 6
            replay.fix(east = distance.toDouble(), speed = 12.0, time = time, segment = distance)
            time += 500L
            replay.advance(time)
        }
        val elapsedMillis = (System.nanoTime() - started) / 1e6
        println("Indexed visual motion, 200000 vertices and 18000 frames: ${elapsedMillis}ms")
        assertTrue(pose === replay.motion.pose)
        assertTrue(pose.distance > 13_500)
    }

    private class Replay(points: List<Coordinate> = listOf(at(0.0), at(2_000.0))) {
        val motion = NavigationVisualMotion(VisualRoute(points, points.first()))
        private var nextFrame = 0L

        fun fix(east: Double, speed: Double, time: Long = 0, north: Double = 0.0,
                segment: Int = 0, age: Long = 0) {
            motion.accept(NavigationPosition(at(east, north), segment, speed, 90.0, 5.0, time),
                nanos(maxOf(time, (nextFrame - 16).coerceAtLeast(0))), age)
        }

        fun advance(until: Long, onFrame: (Long) -> Unit = {}) {
            while (nextFrame < until) {
                motion.frame(nanos(nextFrame))
                onFrame(nextFrame)
                nextFrame += 16
            }
        }

        fun nanos(time: Long) = (time + 10_000) * 1_000_000
    }

    private companion object {
        const val METERS_PER_DEGREE = 111_195
        fun at(east: Double, north: Double = 0.0) =
            Coordinate(latitude = north / METERS_PER_DEGREE, longitude = east / METERS_PER_DEGREE)
    }
}

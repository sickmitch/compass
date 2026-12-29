package org.compass.cng.navigation

import java.time.OffsetDateTime
import kotlinx.coroutines.test.runTest
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.model.CngItineraryRouteLeg
import org.compass.cng.domain.model.CngRouteLeg
import org.compass.cng.domain.model.CngRouteLegKind
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.NavigationTiming
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveRangeBasis
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.routingObjective
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.SelectedCngStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationRouteRecalculatorTest {
    @Test
    fun bicycleRerouteKeepsCostingAndUsesHeadingAtCyclingSpeeds() = runTest {
        val repository = RecordingRepository()
        val route = repository.route(Coordinate(45.0, 9.0), Coordinate(44.0, 11.0))
            .copy(travelMode = RouteTravelMode.CYCLING).toNavigationRoute()
        val raw = Coordinate(45.01, 9.01)
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = route,
            rawLocation = NavigationLocation(raw, 5.0, 2.0, 90.0, 1_000),
            navigationPosition = position(route.origin),
        )
        val recalculated = CompassNavigationRouteRecalculator(repository)
            .recalculate(state, RouteUpdateReason.OFF_ROUTE)
        assertEquals(RouteTravelMode.CYCLING, repository.lastTravelMode)
        assertEquals(RouteTravelMode.CYCLING, recalculated.travelMode)
        assertEquals(raw, repository.lastOrigin)
        assertEquals(route.destination, recalculated.destination)
        assertEquals(RouteOriginDirection(90.0, 45), repository.lastOriginDirection)
    }

    @Test
    fun reroutePreservesOneOffHighwayExclusion() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val route = repository.route(origin, Coordinate(44.0, 11.0))
            .copy(allowsHighways = false, objective = RouteObjective.DISTANCE)
            .toNavigationRoute()
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = route,
            rawLocation = NavigationLocation(origin, 5.0, 10.0, 90.0, 1_000),
            navigationPosition = position(origin),
        )

        val recalculated = recalculator.recalculate(state, RouteUpdateReason.MANUAL_DEBUG)

        assertFalse(requireNotNull(repository.lastAllowHighways))
        assertFalse(recalculated.allowsHighways)
        assertEquals(RouteObjective.DISTANCE, recalculated.objective)
    }

    @Test
    fun offRouteUsesRawFixWhileConnectivityRecoveryUsesSnappedPosition() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val original = repository.route(
            Coordinate(45.0, 9.0),
            Coordinate(44.0, 11.0),
        ).toNavigationRoute()
        val raw = Coordinate(45.01, 9.02)
        val snapped = Coordinate(45.0, 9.01)
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = original,
            rawLocation = NavigationLocation(raw, 5.0, 10.0, 90.0, 1_000),
            navigationPosition = position(snapped),
        )

        recalculator.recalculate(state, RouteUpdateReason.OFF_ROUTE)
        assertEquals(raw, repository.lastOrigin)
        assertEquals(RouteOriginDirection(90.0, 45), repository.lastOriginDirection)

        recalculator.recalculate(state, RouteUpdateReason.CONNECTIVITY_RECOVERY)
        assertEquals(snapped, repository.lastOrigin)
        assertEquals(null, repository.lastOriginDirection)
        assertEquals(original.destination, repository.lastDestination)

        recalculator.recalculate(state, RouteUpdateReason.CONNECTIVITY_RECOVERY)
        assertEquals(snapped, repository.lastOrigin)
        assertEquals(original.destination, repository.lastDestination)

        recalculator.recalculate(state, RouteUpdateReason.MANUAL_DEBUG)
        assertEquals(raw, repository.lastOrigin)
        assertEquals(null, repository.lastOriginDirection)
    }

    @Test
    fun offRouteWithoutReliableMovementDoesNotConstrainDepartureHeading() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val route = repository.route(origin, Coordinate(44.0, 11.0)).toNavigationRoute()
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = route,
            rawLocation = NavigationLocation(origin, 5.0, 3.9, 270.0, 1_000),
            navigationPosition = position(origin),
        )

        recalculator.recalculate(state, RouteUpdateReason.OFF_ROUTE)

        assertEquals(null, repository.lastOriginDirection)
    }

    @Test
    fun reroutePreservesPendingIntermediateStopWithoutAddingDwellTime() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val intermediate = Coordinate(44.5, 10.0)
        val destination = Coordinate(44.0, 11.0)
        val original = repository.routeWithIntermediateStop(
            origin,
            intermediate,
            destination,
        ).toNavigationRoute()
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = original,
            rawLocation = NavigationLocation(origin, 5.0, 10.0, 90.0, 1_000),
            navigationPosition = position(origin),
            nextIntermediateStop = NavigationIntermediateStopProgress(
                stop = original.intermediateStops.single(),
                distanceRemainingMeters = 1_000.0,
            ),
        )

        val recalculated = recalculator.recalculate(state, RouteUpdateReason.OFF_ROUTE)

        assertEquals(intermediate, repository.lastIntermediateStop)
        assertEquals(RouteOriginDirection(90.0, 45), repository.lastOriginDirection)
        assertEquals(listOf(intermediate), recalculated.intermediateStops.map { it.location })
        assertEquals(
            recalculated.drivingDurationSeconds,
            recalculated.totalTripDurationSeconds,
            0.0,
        )
    }

    @Test
    fun reroutePreservesTheOrderOfOrdinaryAndCngStops() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val ordinary = Coordinate(44.8, 9.5)
        val cng = SelectedCngStop(
            mimitStationId = "1001",
            name = "Metano test",
            municipality = null,
            province = null,
            location = Coordinate(44.5, 10.0),
        )
        val destination = Coordinate(44.0, 11.0)
        val original = repository.routeWithIntermediateStops(
            origin = origin,
            intermediateStops = listOf(ordinary, cng.location),
            destination = destination,
        ).toNavigationRoute(
            listOf(
                NavigationOrderedStop(label = "Tappa ordinaria"),
                NavigationOrderedStop(label = "Metano test", cngStop = cng),
            ),
        )
        val ordinaryStop = original.intermediateStops.single()
        val fuelStop = original.fuelStops.single()
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = original,
            rawLocation = NavigationLocation(origin, 5.0, 10.0, 90.0, 1_000),
            navigationPosition = position(origin),
            nextIntermediateStop = NavigationIntermediateStopProgress(ordinaryStop, 1_000.0),
            intermediateStopProgress = listOf(
                NavigationIntermediateStopProgress(ordinaryStop, 1_000.0),
            ),
            nextFuelStop = NavigationFuelStopProgress(fuelStop, 2_000.0),
        )

        val recalculated = recalculator.recalculate(state, RouteUpdateReason.OFF_ROUTE)

        assertEquals(listOf(ordinary, cng.location), repository.lastIntermediateStops)
        assertEquals(1, recalculated.intermediateStops.single().sequence)
        assertEquals(2, recalculated.fuelStops.single().sequence)
        assertEquals(1_200, recalculated.fuelStops.single().dwellTimeSeconds)
    }

    @Test
    fun rerouteKeepsTheFuelOfEveryStopIncludingTwoAtOneStation() = runTest {
        val repository = RecordingRepository()
        val origin = Coordinate(45.0, 9.0)
        val station = Coordinate(44.5, 10.0)
        val cng = SelectedCngStop("1001", "Doppio", null, null, station, fuelType = FuelType.CNG)
        val gasoline = cng.copy(fuelType = FuelType.GASOLINE)
        val original = repository.routeWithIntermediateStops(origin, listOf(station, station),
            Coordinate(44.0, 11.0)).toNavigationRoute(listOf(
            NavigationOrderedStop("Doppio", cng), NavigationOrderedStop("Doppio", gasoline),
        ))
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING, route = original, navigationPosition = position(origin),
            nextFuelStop = NavigationFuelStopProgress(original.fuelStops.first(), 1_000.0),
        )
        val recalculator = CompassNavigationRouteRecalculator(repository)

        val both = recalculator.recalculate(state, RouteUpdateReason.MANUAL_DEBUG)
        assertEquals(listOf(FuelType.CNG, FuelType.GASOLINE), both.fuelStops.map(both::fuelOf))

        // Only the gasoline stop is left: it must not be sent as a stop for the primary fuel.
        repository.lastIntermediateStops = null
        val left = recalculator.recalculate(
            state.copy(nextFuelStop = NavigationFuelStopProgress(original.fuelStops.last(), 1_000.0)),
            RouteUpdateReason.MANUAL_DEBUG,
        )
        assertEquals(listOf(station), repository.lastIntermediateStops)
        assertEquals(listOf(FuelType.GASOLINE), left.fuelStops.map(left::fuelOf))
        assertEquals(FuelType.CNG, left.fuelType)
    }

    @Test
    fun removingNextOrdinaryStopPreservesTheFollowingCngStop() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val ordinary = Coordinate(44.8, 9.5)
        val cng = SelectedCngStop(
            mimitStationId = "1001",
            name = "Metano test",
            municipality = null,
            province = null,
            location = Coordinate(44.5, 10.0),
        )
        val destination = Coordinate(44.0, 11.0)
        val original = repository.routeWithIntermediateStops(
            origin = origin,
            intermediateStops = listOf(ordinary, cng.location),
            destination = destination,
        ).toNavigationRoute(
            listOf(
                NavigationOrderedStop(label = "Tappa ordinaria"),
                NavigationOrderedStop(label = "Metano test", cngStop = cng),
            ),
        )
        val ordinaryStop = original.intermediateStops.single()
        val fuelStop = original.fuelStops.single()
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = original,
            navigationPosition = position(origin),
            nextIntermediateStop = NavigationIntermediateStopProgress(ordinaryStop, 1_000.0),
            intermediateStopProgress = listOf(
                NavigationIntermediateStopProgress(ordinaryStop, 1_000.0),
            ),
            nextFuelStop = NavigationFuelStopProgress(fuelStop, 2_000.0),
            fuelStopProgress = listOf(NavigationFuelStopProgress(fuelStop, 2_000.0)),
        )

        val recalculated = recalculator.removeNextStop(state)

        assertTrue(recalculated.intermediateStops.isEmpty())
        assertEquals(listOf("1001"), recalculated.fuelStops.map { it.mimitStationId })
    }

    @Test
    fun removingNextCngStopPreservesTheFollowingOrdinaryStop() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val cng = SelectedCngStop(
            mimitStationId = "1001",
            name = "Metano test",
            municipality = null,
            province = null,
            location = Coordinate(44.8, 9.5),
        )
        val ordinary = Coordinate(44.5, 10.0)
        val destination = Coordinate(44.0, 11.0)
        val original = repository.routeWithIntermediateStops(
            origin = origin,
            intermediateStops = listOf(cng.location, ordinary),
            destination = destination,
        ).toNavigationRoute(
            listOf(
                NavigationOrderedStop(label = "Metano test", cngStop = cng),
                NavigationOrderedStop(label = "Tappa ordinaria"),
            ),
        )
        val fuelStop = original.fuelStops.single()
        val ordinaryStop = original.intermediateStops.single()
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = original,
            navigationPosition = position(origin),
            nextFuelStop = NavigationFuelStopProgress(fuelStop, 1_000.0),
            fuelStopProgress = listOf(NavigationFuelStopProgress(fuelStop, 1_000.0)),
            nextIntermediateStop = NavigationIntermediateStopProgress(ordinaryStop, 2_000.0),
            intermediateStopProgress = listOf(
                NavigationIntermediateStopProgress(ordinaryStop, 2_000.0),
            ),
        )

        val recalculated = recalculator.removeNextStop(state)

        assertEquals(listOf(ordinary), repository.lastIntermediateStops)
        assertTrue(recalculated.fuelStops.isEmpty())
        assertEquals(listOf(ordinary), recalculated.intermediateStops.map { it.location })
    }

    @Test
    fun multiStopReroutePreservesRemainingStationsAndCurrentFuelEstimate() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val first = Coordinate(44.8, 9.5)
        val second = Coordinate(44.4, 10.2)
        val destination = Coordinate(44.0, 11.0)
        val stops = listOf(
            fuelStop(1, "first", first).copy(phone = "+39 02 123456"),
            fuelStop(2, "second", second),
        )
        val route = NavigationRoute(
            routeId = "multi",
            origin = origin,
            destination = destination,
            totalDistanceMeters = 30_000.0,
            drivingDurationSeconds = 1_800.0,
            totalTripDurationSeconds = 4_200.0,
            geometry = listOf(origin, first, second, destination),
            legs = listOf(
                navigationLeg(1, origin, first, 10_000.0, 65.0),
                navigationLeg(2, first, second, 10_000.0, 100.0),
                navigationLeg(3, second, destination, 10_000.0, 100.0),
            ),
            maneuvers = emptyList(),
            fuelStops = stops,
            fuelPlan = NavigationFuelPlan(100.0, 65.0, 30.0),
            timing = timing("multi", 1_800.0, 2),
            provider = "valhalla",
        )
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = route,
            navigationPosition = position(origin),
            routeProgressFraction = 0.1,
            nextFuelStop = NavigationFuelStopProgress(stops.first(), 7_000.0),
        )

        val recalculated = recalculator.recalculate(state, RouteUpdateReason.CONNECTIVITY_RECOVERY)

        assertEquals(listOf("first", "second"), repository.lastItineraryIds)
        assertEquals(100.0, requireNotNull(repository.lastEffectiveRangeKm), 0.0)
        assertEquals(62.0, requireNotNull(repository.lastRemainingRangeKm), 0.0)
        assertEquals(30.0, requireNotNull(repository.lastReserveRangeKm), 0.0)
        assertEquals("+39 02 123456", recalculated.fuelStops.first().phone)
    }

    @Test
    fun unavailableFuelStopIsExcludedBeforeAReachableDirectRouteReplacesIt() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val stopLocation = Coordinate(44.5, 10.0)
        val destination = Coordinate(44.0, 11.0)
        val stop = fuelStop(1, "1001", stopLocation)
        val route = NavigationRoute(
            routeId = "fuel-route",
            origin = origin,
            destination = destination,
            totalDistanceMeters = 10_000.0,
            drivingDurationSeconds = 600.0,
            totalTripDurationSeconds = 1_800.0,
            geometry = listOf(origin, stopLocation, destination),
            legs = listOf(navigationLeg(1, origin, stopLocation, 10_000.0, 65.0)),
            maneuvers = emptyList(),
            fuelStops = listOf(stop),
            fuelPlan = NavigationFuelPlan(
                effectiveCngRangeKm = 100.0,
                initialRemainingCngRangeKm = 65.0,
                reserveCngRangeKm = 30.0,
                maximumDetourMinutes = 12.0,
                excludedMimitStationIds = setOf("999"),
            ),
            timing = timing("fuel-route", 600.0, 1),
            provider = "valhalla",
        )
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = route,
            navigationPosition = position(origin),
            routeProgressFraction = 0.1,
            nextFuelStop = NavigationFuelStopProgress(stop, 9_000.0),
        )

        val result = recalculator.replaceUnavailableFuelStop(state)

        assertTrue(result is FuelStopReplacementResult.Replaced)
        result as FuelStopReplacementResult.Replaced
        assertEquals(emptyList<NavigationFuelStop>(), result.route.fuelStops)
        assertEquals(setOf("999", "1001"), repository.lastExcludedIds)
        assertEquals(64.0, requireNotNull(repository.lastRemainingRangeKm), 0.0)
        assertEquals(12.0, requireNotNull(repository.lastMaximumDetourMinutes), 0.0)
    }

    @Test
    fun unavailableFuelStopWithoutPredictiveRangePlanKeepsDownloadedRoute() = runTest {
        val repository = RecordingRepository()
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val route = repository.route(Coordinate(45.0, 9.0), Coordinate(44.0, 11.0))
            .toNavigationRoute()

        val result = recalculator.replaceUnavailableFuelStop(
            NavigationState(phase = NavigationPhase.NAVIGATING, route = route),
        )

        assertEquals(FuelStopReplacementResult.RangePlanRequired, result)
    }

    @Test
    fun rerouteReplansAutomaticallyWhenPreservedFuelStopBecomesInvalid() = runTest {
        val repository = RecordingRepository().apply { failNextItinerary = true }
        val recalculator = CompassNavigationRouteRecalculator(repository)
        val origin = Coordinate(45.0, 9.0)
        val destination = Coordinate(44.0, 11.0)
        val stop = fuelStop(1, "1001", Coordinate(44.5, 10.0))
        val route = NavigationRoute(
            routeId = "invalid-stop",
            origin = origin,
            destination = destination,
            totalDistanceMeters = 10_000.0,
            drivingDurationSeconds = 600.0,
            totalTripDurationSeconds = 1_800.0,
            geometry = listOf(origin, stop.location, destination),
            legs = listOf(navigationLeg(1, origin, stop.location, 10_000.0, 65.0)),
            maneuvers = emptyList(),
            fuelStops = listOf(stop),
            fuelPlan = NavigationFuelPlan(100.0, 65.0, 30.0, 12.0),
            timing = timing("invalid-stop", 600.0, 1),
            provider = "valhalla",
        )
        val state = NavigationState(
            phase = NavigationPhase.NAVIGATING,
            route = route,
            rawLocation = NavigationLocation(origin, 5.0, 12.0, 135.0, 1_000),
            navigationPosition = position(origin),
            nextFuelStop = NavigationFuelStopProgress(stop, 9_000.0),
        )

        val replacement = recalculator.recalculate(state, RouteUpdateReason.OFF_ROUTE)

        assertTrue(replacement.fuelStops.isEmpty())
        assertEquals(setOf("1001"), repository.lastExcludedIds)
        assertEquals(12.0, repository.lastMaximumDetourMinutes)
        assertEquals(RouteOriginDirection(135.0, 45), repository.lastOriginDirection)
    }

    private fun fuelStop(sequence: Int, id: String, location: Coordinate) = NavigationFuelStop(
        sequence = sequence,
        mimitStationId = id,
        name = id,
        municipality = null,
        province = null,
        location = location,
        expectedArrivalAt = null,
        dwellTimeSeconds = 1_200,
    )

    private fun position(coordinate: Coordinate) = NavigationPosition(
        coordinate = coordinate,
        routeSegmentIndex = 0,
        speedMetersPerSecond = 10.0,
        bearingDegrees = 90.0,
        horizontalAccuracyMeters = 5.0,
        timestampEpochMillis = 1_000,
    )

    private fun navigationLeg(
        sequence: Int,
        origin: Coordinate,
        destination: Coordinate,
        distanceMeters: Double,
        availableRangeKm: Double,
    ) = NavigationLeg(
        sequence = sequence,
        origin = origin,
        destination = destination,
        distanceMeters = distanceMeters,
        durationSeconds = 600.0,
        geometry = listOf(origin, destination),
        maneuvers = emptyList(),
        shapeIndexOffset = sequence - 1,
        availableRangeAtDepartureKm = availableRangeKm,
        estimatedRemainingRangeAtArrivalKm = availableRangeKm - 10.0,
        reserveMarginAtArrivalKm = availableRangeKm - 40.0,
    )

    private fun timing(routeId: String, durationSeconds: Double, stopCount: Int) = NavigationTiming(
        routeId = routeId,
        drivingDurationSeconds = durationSeconds,
        remainingDrivingDurationSeconds = durationSeconds,
        refuelingStopCount = stopCount,
        dwellSecondsPerRefuelingStop = 1_200,
        totalRefuelingDwellSeconds = stopCount * 1_200.0,
        totalTripDurationSeconds = durationSeconds + stopCount * 1_200.0,
        departureAt = null,
        drivingArrivalAt = null,
        tripArrivalAt = null,
    )

    private class RecordingRepository : RoutingRepository {
        var lastOrigin: Coordinate? = null
        var lastDestination: Coordinate? = null
        var lastItineraryIds: List<String>? = null
        var lastEffectiveRangeKm: Double? = null
        var lastRemainingRangeKm: Double? = null
        var lastReserveRangeKm: Double? = null
        var lastMaximumDetourMinutes: Double? = null
        var lastExcludedIds: Set<String>? = null
        var lastIntermediateStop: Coordinate? = null
        var lastIntermediateStops: List<Coordinate>? = null
        var lastOriginDirection: RouteOriginDirection? = null
        var lastAllowHighways: Boolean? = null
        var lastTravelMode: RouteTravelMode? = null
        var failNextItinerary: Boolean = false

        override suspend fun previewRoute(
            origin: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
            allowHighways: Boolean,
            travelMode: RouteTravelMode,
        ): RoutePreview {
            lastTravelMode = travelMode
            return previewRoute(origin, destination, originDirection, allowHighways)
                .copy(travelMode = travelMode)
        }

        override suspend fun previewRoute(
            origin: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
        ): RoutePreview {
            lastOrigin = origin
            lastDestination = destination
            lastOriginDirection = originDirection
            return route(origin, destination)
        }

        override suspend fun previewRoute(
            origin: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
            allowHighways: Boolean,
        ): RoutePreview {
            lastAllowHighways = allowHighways
            return previewRoute(origin, destination, originDirection).copy(
                allowsHighways = allowHighways,
                objective = routingObjective(),
            )
        }

        fun route(origin: Coordinate, destination: Coordinate): RoutePreview = RoutePreview(
            origin = origin,
            destination = destination,
            distanceMeters = 1_000.0,
            durationSeconds = 100.0,
            geometry = listOf(origin, destination),
            maneuvers = emptyList(),
            provider = "valhalla",
        )

        override suspend fun routeWithIntermediateStop(
            origin: Coordinate,
            intermediateStop: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
        ): RouteWithIntermediateStop {
            lastOrigin = origin
            lastIntermediateStop = intermediateStop
            lastDestination = destination
            lastOriginDirection = originDirection
            val legs = listOf(
                route(origin, intermediateStop),
                route(intermediateStop, destination),
            )
            return RouteWithIntermediateStop(
                stop = intermediateStop,
                distanceMeters = legs.sumOf(RoutePreview::distanceMeters),
                durationSeconds = legs.sumOf(RoutePreview::durationSeconds),
                legs = legs,
                provider = "valhalla",
                navigation = NavigationTiming(
                    routeId = "intermediate",
                    drivingDurationSeconds = 200.0,
                    remainingDrivingDurationSeconds = 200.0,
                    refuelingStopCount = 0,
                    dwellSecondsPerRefuelingStop = 1_200,
                    totalRefuelingDwellSeconds = 0.0,
                    totalTripDurationSeconds = 200.0,
                    departureAt = null,
                    drivingArrivalAt = null,
                    tripArrivalAt = null,
                ),
            )
        }

        override suspend fun routeWithIntermediateStops(
            origin: Coordinate,
            intermediateStops: List<Coordinate>,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
        ): RouteWithIntermediateStops {
            lastOrigin = origin
            lastIntermediateStops = intermediateStops
            lastDestination = destination
            lastOriginDirection = originDirection
            val points = listOf(origin) + intermediateStops + destination
            val legs = points.zipWithNext().map { (legOrigin, legDestination) ->
                route(legOrigin, legDestination)
            }
            return RouteWithIntermediateStops(
                stops = intermediateStops,
                distanceMeters = legs.sumOf(RoutePreview::distanceMeters),
                durationSeconds = legs.sumOf(RoutePreview::durationSeconds),
                legs = legs,
                provider = "valhalla",
                navigation = NavigationTiming(
                    routeId = "intermediate-stops",
                    drivingDurationSeconds = legs.sumOf(RoutePreview::durationSeconds),
                    remainingDrivingDurationSeconds = legs.sumOf(RoutePreview::durationSeconds),
                    refuelingStopCount = 0,
                    dwellSecondsPerRefuelingStop = 1_200,
                    totalRefuelingDwellSeconds = 0.0,
                    totalTripDurationSeconds = legs.sumOf(RoutePreview::durationSeconds),
                    departureAt = null,
                    drivingArrivalAt = null,
                    tripArrivalAt = null,
                ),
            )
        }

        override suspend fun rankedCngStations(
            origin: Coordinate,
            destination: Coordinate,
            effectiveCngRangeKm: Double,
            maximumDetourMinutes: Double,
            departureAt: OffsetDateTime,
        ): RankedCngStations = error("not expected")

        override suspend fun routeWithCngStop(
            origin: Coordinate,
            destination: Coordinate,
            mimitStationId: String,
            originDirection: RouteOriginDirection?,
        ): RouteWithCngStop {
            lastOriginDirection = originDirection
            val stop = SelectedCngStop(
                mimitStationId = mimitStationId,
                name = null,
                municipality = null,
                province = null,
                location = Coordinate(
                    (origin.latitude + destination.latitude) / 2,
                    (origin.longitude + destination.longitude) / 2,
                ),
            )
            val legs = listOf(
                CngRouteLeg(CngRouteLegKind.ORIGIN_TO_CNG_STATION, route(origin, stop.location)),
                CngRouteLeg(CngRouteLegKind.CNG_STATION_TO_DESTINATION, route(stop.location, destination)),
            )
            return RouteWithCngStop(
                selectedStop = stop,
                distanceMeters = 2_000.0,
                durationSeconds = 200.0,
                legs = legs,
                provider = "valhalla",
            )
        }

        override suspend fun predictiveCngStations(
            origin: Coordinate,
            destination: Coordinate,
            effectiveCngRangeKm: Double,
            estimatedRemainingCngRangeKm: Double,
            reserveCngRangeKm: Double,
            maximumDetourMinutes: Double,
            departureAt: OffsetDateTime,
            excludedMimitStationIds: Set<String>,
            estimatedRemainingGasolineRangeKm: Double?,
            reserveGasolineRangeKm: Double?,
            originDirection: RouteOriginDirection?,
        ): PredictiveCngSuggestion {
            lastOrigin = origin
            lastDestination = destination
            lastEffectiveRangeKm = effectiveCngRangeKm
            lastRemainingRangeKm = estimatedRemainingCngRangeKm
            lastReserveRangeKm = reserveCngRangeKm
            lastMaximumDetourMinutes = maximumDetourMinutes
            lastExcludedIds = excludedMimitStationIds
            lastOriginDirection = originDirection
            return PredictiveCngSuggestion(
                state = PredictiveSuggestionState.NOT_NEEDED,
                departureAt = departureAt,
                maximumDetourMinutes = maximumDetourMinutes,
                baseRoute = route(origin, destination),
                rangeBasis = PredictiveRangeBasis(
                    effectiveCngRangeKm = effectiveCngRangeKm,
                    estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
                    reserveCngRangeKm = reserveCngRangeKm,
                    usableRangeBeforeReserveKm =
                        estimatedRemainingCngRangeKm - reserveCngRangeKm,
                    remainingRouteDistanceKm = 1.0,
                    rangeShortfallToDestinationKm = 0.0,
                    destinationReachableWithReserve = true,
                    consumptionModel = "caller_estimated_remaining_range",
                ),
                candidates = emptyList(),
                itinerary = null,
            )
        }

        override suspend fun routeWithCngItinerary(
            origin: Coordinate,
            destination: Coordinate,
            mimitStationIds: List<String>,
            effectiveCngRangeKm: Double,
            estimatedRemainingCngRangeKm: Double,
            reserveCngRangeKm: Double,
            originDirection: RouteOriginDirection?,
        ): RouteWithCngItinerary {
            lastOriginDirection = originDirection
            if (failNextItinerary) {
                failNextItinerary = false
                throw RoutePreviewException(RoutePreviewFailure.STATION_UNAVAILABLE)
            }
            lastItineraryIds = mimitStationIds
            lastEffectiveRangeKm = effectiveCngRangeKm
            lastRemainingRangeKm = estimatedRemainingCngRangeKm
            lastReserveRangeKm = reserveCngRangeKm
            val stops = mimitStationIds.mapIndexed { index, id ->
                SelectedCngStop(
                    mimitStationId = id,
                    name = id,
                    municipality = null,
                    province = null,
                    location = Coordinate(
                        origin.latitude + (destination.latitude - origin.latitude) * (index + 1) /
                            (mimitStationIds.size + 1),
                        origin.longitude + (destination.longitude - origin.longitude) * (index + 1) /
                            (mimitStationIds.size + 1),
                    ),
                )
            }
            val waypoints = listOf(origin) + stops.map(SelectedCngStop::location) + destination
            val legs = waypoints.zipWithNext().mapIndexed { index, (legOrigin, legDestination) ->
                CngItineraryRouteLeg(
                    sequence = index + 1,
                    kind = when (index) {
                        0 -> CngRouteLegKind.ORIGIN_TO_CNG_STATION
                        waypoints.size - 2 -> CngRouteLegKind.CNG_STATION_TO_DESTINATION
                        else -> CngRouteLegKind.CNG_STATION_TO_CNG_STATION
                    },
                    route = route(legOrigin, legDestination),
                    availableRangeAtDepartureKm = if (index == 0) {
                        estimatedRemainingCngRangeKm
                    } else {
                        effectiveCngRangeKm
                    },
                    estimatedRemainingRangeAtArrivalKm = reserveCngRangeKm + 1.0,
                    reserveMarginAtArrivalKm = 1.0,
                )
            }
            return RouteWithCngItinerary(
                selectedStops = stops,
                distanceMeters = legs.size * 1_000.0,
                durationSeconds = legs.size * 100.0,
                legs = legs,
                provider = "valhalla",
                rangeValidation = "all_legs_preserve_reserve",
            )
        }
    }
}

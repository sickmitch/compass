package org.compass.cng.ui.route

import org.compass.cng.domain.favorite.ProviderLocation
import org.compass.cng.domain.model.Coordinate

/**
 * Remembers which coordinates of this session came from Google, wherever the planner copies them, so a
 * favorite saved from one of them gets its expiry. Coordinates are compared as the planner writes them.
 */
internal class ProviderLocationRegistry(restored: List<Coordinate>) {
    private val locations = mutableMapOf<String, ProviderLocation>()
    private val restoredKeys = restored.map(::key).toSet()

    fun remember(coordinate: Coordinate, location: ProviderLocation) {
        locations[key(coordinate)] = location
    }

    fun find(coordinate: Coordinate): ProviderLocation? = locations[key(coordinate)]

    /** Points of a route restored after a restart no longer say where they came from. */
    fun isOriginUnknown(coordinate: Coordinate): Boolean =
        key(coordinate).let { it in restoredKeys && it !in locations }

    private fun key(coordinate: Coordinate) =
        coordinate.latitude.toCoordinateInput() + "," + coordinate.longitude.toCoordinateInput()
}

internal const val FAVORITE_WITHOUT_LOCATION =
    "La posizione di questo luogo non è più disponibile. Cercalo di nuovo come destinazione, poi apri i " +
        "preferiti e tocca Modifica per aggiornarlo."

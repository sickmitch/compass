package org.compass.cng.domain.favorite

import org.compass.cng.domain.model.Coordinate

/**
 * Google origin of a coordinate. The place ID may be kept; the coordinate must be deleted within 30 days
 * (Google Maps Platform EEA terms, section 15.4) and read again from the place ID.
 */
data class ProviderLocation(val placeId: String, val fetchedAtEpochMillis: Long) {
    init {
        require(placeId.isNotBlank()) { "provider place id must not be blank" }
    }

    fun isExpired(nowEpochMillis: Long): Boolean =
        nowEpochMillis - fetchedAtEpochMillis >= MAX_PROVIDER_COORDINATE_AGE_MILLIS
}

data class FavoritePlace(
    val id: String,
    val name: String,
    /** Null after a Google coordinate has expired, until it is read again. */
    val location: Coordinate?,
    val providerLocation: ProviderLocation? = null,
    /** Saved before the origin was recorded: the user has to say whether it came from a search. */
    val originUnverified: Boolean = false,
) {
    val isParking: Boolean get() = id == PARKING_PLACE_ID

    init {
        require(id.isNotBlank()) { "favorite place id must not be blank" }
        require(name.isNotBlank() && name.length <= MAX_FAVORITE_PLACE_NAME_LENGTH) {
            "favorite place name must contain 1 to $MAX_FAVORITE_PLACE_NAME_LENGTH characters"
        }
    }

    fun withoutExpiredLocation(nowEpochMillis: Long): FavoritePlace =
        if (location != null && providerLocation?.isExpired(nowEpochMillis) == true) copy(location = null)
        else this
}

interface FavoritePlaceRepository {
    fun load(): List<FavoritePlace>

    fun save(place: FavoritePlace): List<FavoritePlace>

    fun delete(placeId: String): List<FavoritePlace>
}

class InMemoryFavoritePlaceRepository(
    initial: List<FavoritePlace> = emptyList(),
) : FavoritePlaceRepository {
    private var value = validateAndSort(initial)

    override fun load(): List<FavoritePlace> = value

    override fun save(place: FavoritePlace): List<FavoritePlace> {
        val updated = value.filterNot { it.id == place.id } + place
        value = validateAndSort(updated)
        return value
    }

    override fun delete(placeId: String): List<FavoritePlace> {
        value = value.filterNot { it.id == placeId }
        return value
    }
}

internal fun validateAndSort(places: List<FavoritePlace>): List<FavoritePlace> {
    require(places.count { !it.isParking } <= MAX_FAVORITE_PLACES) {
        "at most $MAX_FAVORITE_PLACES favorite places may be stored"
    }
    require(places.map(FavoritePlace::id).distinct().size == places.size) {
        "favorite place ids must be unique"
    }
    require(places.filterNot { it.isParking }.map { it.name.trim().lowercase() }.distinct().size ==
        places.count { !it.isParking }) {
        "favorite place names must be unique"
    }
    return places.sortedBy { it.name.lowercase() }
}

/** One day less than the 30 that Google allows, so a daily cleanup is always in time. */
const val MAX_PROVIDER_COORDINATE_AGE_MILLIS = 29L * 24 * 60 * 60 * 1000

const val MAX_FAVORITE_PLACES = 50
const val MAX_FAVORITE_PLACE_NAME_LENGTH = 60

const val PARKING_PLACE_ID = "compass:saved-parking"

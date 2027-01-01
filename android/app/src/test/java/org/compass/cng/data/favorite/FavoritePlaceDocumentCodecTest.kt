package org.compass.cng.data.favorite

import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.favorite.MAX_PROVIDER_COORDINATE_AGE_MILLIS
import org.compass.cng.domain.favorite.ProviderLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoritePlaceDocumentCodecTest {
    private val codec = FavoritePlaceDocumentCodec()

    @Test
    fun documentRoundTripPreservesOnlyPrivateNameAndCoordinate() {
        val places = listOf(
            FavoritePlace("work", "Ufficio", Coordinate(45.4384, 10.9916)),
            FavoritePlace("home", "Casa", Coordinate(45.4521, 10.9843)),
        )

        val encoded = codec.encode(places)
        val decoded = codec.decode(encoded)

        assertEquals(listOf("Casa", "Ufficio"), decoded.map { it.name })
        assertEquals(Coordinate(45.4384, 10.9916), decoded.last().location)
        assertTrue("Google" !in encoded)
        assertTrue("address" !in encoded)
    }

    @Test
    fun parkingRoundTripRetainsItsIdentityAlongsideOrdinaryFavorites() {
        val places = listOf(
            FavoritePlace("home", "Parcheggio", Coordinate(45.0, 10.0)),
            FavoritePlace(org.compass.cng.domain.favorite.PARKING_PLACE_ID,
                "Parcheggio", Coordinate(46.0, 11.0)),
        )
        val restored = codec.decode(codec.encode(places))
        assertEquals(2, restored.size)
        assertEquals(Coordinate(46.0, 11.0), restored.single { it.isParking }.location)
    }

    @Test
    fun providerOriginAndMissingCoordinateSurviveTheRoundTrip() {
        val place = FavoritePlace("bar", "Bar", Coordinate(45.0, 10.0), ProviderLocation("place-a", 1_000L))

        assertEquals(listOf(place), codec.decode(codec.encode(listOf(place))))
        val expired = place.withoutExpiredLocation(1_000L + MAX_PROVIDER_COORDINATE_AGE_MILLIS)
        assertNull(expired.location)
        assertEquals(listOf(expired), codec.decode(codec.encode(listOf(expired))))
        assertEquals(place, place.withoutExpiredLocation(MAX_PROVIDER_COORDINATE_AGE_MILLIS))
    }

    @Test
    fun placesSavedByOlderVersionsAskForTheirOriginExceptParking() {
        val parking = org.compass.cng.domain.favorite.PARKING_PLACE_ID
        val restored = codec.decode(
            """{"schemaVersion":1,"places":[
                {"id":"home","name":"Casa","latitude":45.0,"longitude":10.0},
                {"id":"$parking","name":"Parcheggio","latitude":46.0,"longitude":11.0}]}""",
        )

        assertEquals(Coordinate(45.0, 10.0), restored.single { it.id == "home" }.location)
        assertTrue(restored.single { it.id == "home" }.originUnverified)
        assertFalse(restored.single { it.isParking }.originUnverified)
    }

    @Test
    fun corruptOrUnsupportedDocumentsAreIgnoredSafely() {
        assertTrue(codec.decode("not-json").isEmpty())
        assertTrue(codec.decode("""{"schemaVersion":3,"places":[]}""").isEmpty())
    }
}

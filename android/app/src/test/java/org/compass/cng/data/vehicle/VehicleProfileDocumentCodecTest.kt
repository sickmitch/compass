package org.compass.cng.data.vehicle

import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.domain.vehicle.VehicleProfiles
import org.junit.Assert.assertEquals
import org.junit.Test

class VehicleProfileDocumentCodecTest {
    private val codec = VehicleProfileDocumentCodec()

    @Test
    fun roundTripsProfilesAndSelectedVehicle() {
        val profiles = VehicleProfiles(
            profiles = listOf(
                VehicleProfile("panda", "Panda", 240.0, 25.0, 520.0, 50.0),
                VehicleProfile("doblo", "Doblò", 320.0, 35.0, 600.0, 60.0),
            ),
            selectedProfileId = "doblo",
        )

        assertEquals(profiles, codec.decode(codec.encode(profiles)))
    }

    @Test
    fun reserveFuelIsStoredAndOlderProfilesDefaultToGasoline() {
        val diesel = VehicleProfiles(listOf(VehicleProfile("van", "Van", 300.0, 30.0, 700.0, 70.0,
            FuelType.LPG, FuelType.DIESEL)), "van")
        assertEquals(diesel, codec.decode(codec.encode(diesel)))
        val older = """{"profiles":[{"id":"panda","name":"Panda","effectiveCngRangeKm":240.0,
            "cngReserveKm":25.0,"effectiveGasolineRangeKm":520.0,"gasolineReserveKm":50.0}],
            "selectedProfileId":"panda"}"""
        assertEquals(FuelType.GASOLINE, codec.decode(older).selectedProfile?.reserveFuelType)
    }

    @Test
    fun rejectsCorruptOrUnsupportedDocumentsWithoutInventingProfiles() {
        assertEquals(VehicleProfiles(), codec.decode("not-json"))
        assertEquals(
            VehicleProfiles(),
            codec.decode("""{"schemaVersion":2,"profiles":[],"selectedProfileId":null}"""),
        )
    }
}

package org.compass.cng.offline

import java.time.OffsetDateTime
import kotlinx.serialization.Serializable
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.PriceFreshness

@Serializable
data class OfflineFuelInventoryEntry(val bytes: Long, val sha256: String) {
    fun validate() {
        require(bytes in 1..8L * 1024 * 1024 && sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

@Serializable
internal data class OfflineFuelInventory(
    val schemaVersion: Int,
    val generatedAt: String,
    val fuels: Set<FuelType>,
    val stations: List<OfflineFuelStation>,
) {
    fun validate(manifest: OfflineManifest): OfflineFuelInventory {
        require(schemaVersion == 1 && fuels.isNotEmpty())
        OffsetDateTime.parse(generatedAt)
        require(stations.size <= 20_000 && stations.map { it.id }.distinct().size == stations.size)
        for (station in stations) {
            require(station.id.matches(STATION_ID) && station.fuels.isNotEmpty())
            require(fuels.containsAll(station.fuels) && manifest.contains(station.coordinate))
            for (price in station.prices) {
                require(price.fuel in station.fuels && price.amount.isFinite() && price.amount > 0)
                require(price.serviceMode == "self" || price.serviceMode == "served")
                OffsetDateTime.parse(price.observedAt)
                price.ingestedAt?.let(OffsetDateTime::parse)
            }
        }
        return this
    }
}

@Serializable
internal data class OfflineFuelStation(
    val id: String,
    val name: String?,
    val municipality: String?,
    val latitude: Double,
    val longitude: Double,
    val fuels: Set<FuelType>,
    val prices: List<OfflineFuelPrice>,
    val openingHours: String?,
    val phone: String? = null,
    val brand: String? = null,
    val operator: String? = null,
) {
    val coordinate get() = Coordinate(latitude, longitude)

    fun price(fuel: FuelType, generatedAt: OffsetDateTime): CngPrice? =
        prices.filter { it.fuel == fuel }.minByOrNull { it.amount }?.let {
            CngPrice(it.amount, "EUR", fuel.priceUnit, it.serviceMode, OffsetDateTime.parse(it.observedAt),
                it.ingestedAt?.let(OffsetDateTime::parse) ?: generatedAt, "mimit", null, PriceFreshness.STALE)
        }
}

@Serializable
internal data class OfflineFuelPrice(
    val fuel: FuelType,
    val amount: Double,
    val observedAt: String,
    val serviceMode: String,
    val ingestedAt: String? = null,
)

private val STATION_ID = Regex("[0-9]{1,32}")

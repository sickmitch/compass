package org.compass.cng.domain.fuel

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class FuelType(val apiValue: String, val abbreviation: String, val priceUnit: String) {
    @SerialName("cng")
    CNG("cng", "CNG", "kg"),

    @SerialName("lpg")
    LPG("lpg", "GPL", "l"),

    @SerialName("gasoline")
    GASOLINE("gasoline", "benzina", "l"),

    @SerialName("diesel")
    DIESEL("diesel", "gasolio", "l");

    val isGas: Boolean get() = this == CNG || this == LPG

    /** Fuels that can be added as a manual stop when this is the vehicle's primary fuel. */
    val stopFuels: List<FuelType> get() = if (isGas) listOf(this, GASOLINE, DIESEL) else listOf(this)

    companion object {
        fun fromApiValue(value: String?): FuelType? = entries.firstOrNull { it.apiValue == value }
    }
}

/** Holds the fuel snapshot for the lifetime of a planning or navigation request. */
class RoutingFuel(val type: FuelType) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RoutingFuel>
}

suspend fun routingFuel(): FuelType = currentCoroutineContext()[RoutingFuel]?.type ?: FuelType.CNG

package org.compass.cng.domain.fuel

/** Fuels of one vehicle: gasoline or diesel and, when it also has a gas tank, CNG or LPG. */
data class FuelPair(val liquid: FuelType, val gas: FuelType? = null) {
    init {
        require(!liquid.isGas) { "the liquid fuel must be gasoline or diesel" }
        require(gas == null || gas.isGas) { "the gas must be CNG or LPG" }
    }

    /** Fuel that plans and searches use first. */
    val primary: FuelType get() = gas ?: liquid

    /** Fuel used after the gas, or null for a vehicle with one tank. */
    val reserve: FuelType? get() = liquid.takeIf { gas != null }

    /** Fuels that can be added as a manual stop. */
    val stopFuels: List<FuelType> get() = listOfNotNull(gas, liquid)

    companion object {
        /** [reserve] is ignored when [primary] is itself a liquid fuel. */
        fun of(primary: FuelType, reserve: FuelType): FuelPair =
            if (primary.isGas) FuelPair(reserve, primary) else FuelPair(primary)
    }
}

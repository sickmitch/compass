package org.compass.cng.navigation

import java.util.Locale
import kotlin.math.roundToInt
import org.compass.cng.domain.model.RouteTravelMode

enum class AnnouncementStage {
    INITIAL,
    PREPARE,
    NOW,
}

enum class AnnouncementKind {
    MANEUVER,
    FUEL_STOP,
    ARRIVAL,
    ENFORCEMENT,
}

data class VoiceAnnouncement(
    val id: String,
    val text: String,
    val stage: AnnouncementStage,
    val kind: AnnouncementKind,
)

/**
 * Maneuver announcements are triggered by the estimated time to the maneuver at the current
 * speed, but always speak the remaining distance. The early stage is used only above
 * [highSpeedMetersPerSecond].
 */
data class ManeuverAnnouncementPolicy(
    val earlySeconds: Double = 30.0,
    val prepareSeconds: Double = 15.0,
    val finalSeconds: Double = 5.0,
    val highSpeedMetersPerSecond: Double = 80.0 / 3.6,
    val prepareMinimumMeters: Double = 50.0,
    val finalMinimumMeters: Double = 15.0,
)

/**
 * Two time-based stages (15 s and 5 s), plus a 30 s stage at high speed; skipped stages are
 * never replayed after GPS/speed changes.
 */
class ManeuverController(
    private val policy: ManeuverAnnouncementPolicy = ManeuverAnnouncementPolicy(),
) {
    private val spoken = mutableSetOf<String>()
    private val maneuverStages = mutableMapOf<String, Int>()
    private var activeRouteId: String? = null

    fun nextAnnouncement(state: NavigationState): VoiceAnnouncement? {
        val route = state.route ?: return null
        if (route.routeId != activeRouteId) {
            activeRouteId = route.routeId
            spoken.clear()
            maneuverStages.clear()
        }
        if (state.phase == NavigationPhase.ARRIVED) {
            return emitOnce(
                VoiceAnnouncement(
                    id = "${route.routeId}:arrival",
                    text = "Sei arrivato a destinazione.",
                    stage = AnnouncementStage.NOW,
                    kind = AnnouncementKind.ARRIVAL,
                ),
            )
        }
        state.lastCompletedFuelStop?.let { stop ->
            emitOnce(
                VoiceAnnouncement(
                    id = "${route.routeId}:fuel:${stop.sequence}:completed",
                    text = "Rifornimento completato. Riprendi il percorso.",
                    stage = AnnouncementStage.NOW,
                    kind = AnnouncementKind.FUEL_STOP,
                ),
            )?.let { return it }
        }
        state.lastCompletedIntermediateStop?.let { stop ->
            emitOnce(
                VoiceAnnouncement(
                    id = "${route.routeId}:intermediate:${stop.sequence}:completed",
                    text = "Tappa terminata. Riprendi il percorso.",
                    stage = AnnouncementStage.NOW,
                    kind = AnnouncementKind.ARRIVAL,
                ),
            )?.let { return it }
        }
        state.activeIntermediateStopVisit?.let { visit ->
            return emitOnce(
                VoiceAnnouncement(
                    id = "${route.routeId}:intermediate:${visit.stop.sequence}:arrived",
                    text = "Tappa intermedia raggiunta.",
                    stage = AnnouncementStage.NOW,
                    kind = AnnouncementKind.ARRIVAL,
                ),
            )
        }
        state.nextFuelStop?.let { fuel ->
            if (state.phase == NavigationPhase.AT_FUEL_STOP) {
                emitOnce(
                    VoiceAnnouncement(
                        id = "${route.routeId}:fuel:${fuel.stop.sequence}:${fuel.stop.mimitStationId}:arrived",
                        text = "Sei arrivato al rifornimento ${fuel.stop.displayName()}.",
                        stage = AnnouncementStage.NOW,
                        kind = AnnouncementKind.FUEL_STOP,
                    ),
                )?.let { return it }
            }
            if (state.phase == NavigationPhase.APPROACHING_FUEL_STOP) {
                emitOnce(
                    VoiceAnnouncement(
                        id = "${route.routeId}:fuel:${fuel.stop.sequence}:${fuel.stop.mimitStationId}:approach",
                        text = "Tra ${spokenDistance(fuel.distanceRemainingMeters)}, " +
                            "raggiungerai il rifornimento ${fuel.stop.displayName()}.",
                        stage = AnnouncementStage.PREPARE,
                        kind = AnnouncementKind.FUEL_STOP,
                    ),
                )?.let { return it }
            }
        }
        val maneuver = state.currentManeuver ?: return null
        val maneuverIndex = route.maneuvers.indexOfFirst {
            it.type == maneuver.type &&
                it.beginShapeIndex == maneuver.beginShapeIndex &&
                it.endShapeIndex == maneuver.endShapeIndex
        }.takeIf { it >= 0 } ?: return null
        val distance = state.distanceToNextManeuverMeters ?: return null
        val maneuverId = "${route.routeId}:maneuver:$maneuverIndex"
        if (!distance.isFinite() || distance < 0.0) return null
        val threshold = maneuverThresholds(route.travelMode, state.currentSpeedMetersPerSecond)
            .lastOrNull { distance <= it.distanceMeters } ?: return null
        val stageIndex = threshold.stage.ordinal
        if (stageIndex <= (maneuverStages[maneuverId] ?: -1)) return null
        val text = maneuverAnnouncementText(distance, maneuver.instruction)
        if (text.isBlank()) return null
        maneuverStages[maneuverId] = stageIndex
        return emitOnce(
            VoiceAnnouncement(
                id = "$maneuverId:${threshold.stage.name}",
                text = text,
                stage = threshold.stage,
                kind = AnnouncementKind.MANEUVER,
            ),
        )
    }

    fun reset() {
        activeRouteId = null
        maneuverStages.clear()
        spoken.clear()
    }

    private fun maneuverThresholds(
        travelMode: RouteTravelMode,
        speedMetersPerSecond: Double,
    ): List<ManeuverThreshold> {
        val speed = speedMetersPerSecond.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val maximumAdvance = when (travelMode) {
            RouteTravelMode.DRIVING -> 1_200.0
            RouteTravelMode.CYCLING -> 300.0
            RouteTravelMode.WALKING -> 100.0
        }
        fun distanceFor(seconds: Double, minimumMeters: Double) =
            (speed * seconds).coerceIn(minimumMeters, maximumAdvance)
        return buildList {
            if (speed > policy.highSpeedMetersPerSecond) {
                add(ManeuverThreshold(
                    distanceFor(policy.earlySeconds, policy.prepareMinimumMeters),
                    AnnouncementStage.INITIAL,
                ))
            }
            add(ManeuverThreshold(
                distanceFor(policy.prepareSeconds, policy.prepareMinimumMeters),
                AnnouncementStage.PREPARE,
            ))
            add(ManeuverThreshold(
                distanceFor(policy.finalSeconds, policy.finalMinimumMeters),
                AnnouncementStage.NOW,
            ))
        }
    }

    private fun emitOnce(announcement: VoiceAnnouncement): VoiceAnnouncement? =
        announcement.takeIf { spoken.add(it.id) }
}

private data class ManeuverThreshold(
    val distanceMeters: Double,
    val stage: AnnouncementStage,
)

private fun NavigationFuelStop.displayName(): String = name ?: "MIMIT $mimitStationId"

private fun maneuverAnnouncementText(
    distanceMeters: Double,
    instruction: String,
): String {
    val normalizedInstruction = instruction.trim()
    if (normalizedInstruction.isEmpty()) return ""
    // Close to the maneuver a rounded distance adds nothing: speak only the instruction.
    if (distanceMeters <= 50.0) return normalizedInstruction.replaceFirstChar { it.uppercaseChar() }
    return "Tra ${spokenDistance(distanceMeters)}, ${normalizedInstruction.lowercaseFirst()}"
}

private fun spokenDistance(distanceMeters: Double): String = if (distanceMeters >= 1_000) {
    String.format(Locale.ITALIAN, "%.1f chilometri", distanceMeters / 1_000)
} else {
    val stepMeters = if (distanceMeters > 50.0) 50 else 10
    "${(distanceMeters / stepMeters).roundToInt() * stepMeters} metri"
}

private fun String.lowercaseFirst(): String = replaceFirstChar {
    if (it.isUpperCase()) it.lowercaseChar() else it
}

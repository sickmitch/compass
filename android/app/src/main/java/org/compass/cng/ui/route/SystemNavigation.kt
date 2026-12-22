package org.compass.cng.ui.route

import org.compass.cng.navigation.NavigationPhase

internal fun shouldStopNavigationOnBack(
    stage: PlannerStage,
    phase: NavigationPhase,
): Boolean = stage == PlannerStage.NAVIGATION_PREVIEW &&
    phase != NavigationPhase.ROUTE_PREVIEW && phase != NavigationPhase.IDLE

package com.dromav.app.ui.route

import com.dromav.app.navigation.NavigationPhase

internal fun shouldStopNavigationOnBack(
    stage: PlannerStage,
    phase: NavigationPhase,
): Boolean = stage == PlannerStage.NAVIGATION_PREVIEW &&
    phase != NavigationPhase.ROUTE_PREVIEW && phase != NavigationPhase.IDLE

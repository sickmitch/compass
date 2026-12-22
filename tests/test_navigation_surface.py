from pathlib import Path

DRIVING_UI = Path("android/app/src/main/java/org/compass/cng/ui/route/ActiveNavigationScreen.kt")


def test_driving_surface_contains_accessible_recalculation_indicator() -> None:
    content = DRIVING_UI.read_text()

    assert "navigation_route_recalculation_indicator" in content
    assert 'contentDescription = "Ricalcolo rotta in corso"' in content
    assert "CircularProgressIndicator" in content
    assert 'text = "Ricalcolo rotta"' in content


NAVIGATION_MODELS = Path("android/app/src/main/java/org/compass/cng/navigation/NavigationModels.kt")


def test_driving_surface_has_first_class_cng_card() -> None:
    content = DRIVING_UI.read_text()

    assert 'testTag("navigation_next_cng_stop")' in content
    assert "Aperto all'arrivo" not in content  # Derived by the UI model, not Compose.
    assert 'Text("Salta o sostituisci la prossima sosta carburante")' in content
    assert "stop.reason" in content
    assert "stop.dwellDuration" in content
    driving_overlay = content.index("ManeuverOverlay(")
    cng_card = content.index("ui.nextCngStop?.let", driving_overlay)
    recalculation = content.index(
        "visible = ui.isRouteRecalculationInProgress",
        cng_card,
    )
    assert cng_card < recalculation


def test_lifecycle_is_owned_by_navigation_state() -> None:
    content = NAVIGATION_MODELS.read_text()

    lifecycle_states = (
        "PLANNED",
        "APPROACHING",
        "ARRIVED",
        "REFUELING",
        "COMPLETED",
        "SKIPPED",
        "REPLACED",
    )
    for state in lifecycle_states:
        assert state in content
    assert "fuelStopProgress" in content


ENGINE = Path("android/app/src/main/java/org/compass/cng/navigation/NavigationEngine.kt")


SERVICE = Path(
    "android/app/src/main/java/org/compass/cng/navigation/NavigationForegroundService.kt"
)


CANDIDATE_UI = Path("android/app/src/main/java/org/compass/cng/ui/route/PlannerCngContent.kt")


CANDIDATE_PRESENTATION = Path(
    "android/app/src/main/java/org/compass/cng/ui/route/CngCandidatePresentation.kt"
)


def test_visit_is_engine_owned_and_keeps_manual_completion() -> None:
    engine = ENGINE.read_text()
    service = SERVICE.read_text()

    assert "activeFuelStopVisit" in engine
    assert "remainingFuelDwellSeconds" in engine
    assert "fun completeFuelStop" in engine
    assert "ACTION_COMPLETE_FUEL_STOP" in service
    assert "demo replay paused for CNG refuelling" in service


def test_driving_surface_exposes_refuelling_feedback_and_action() -> None:
    content = DRIVING_UI.read_text()

    assert 'testTag("navigation_complete_refueling")' in content
    assert 'Text("Completato")' in content
    assert "refuelingRemainingDuration" in content
    assert 'testTag("navigation_details_complete_refueling")' in content


def test_candidate_order_and_pastel_price_tiers_are_explicit() -> None:
    presentation = CANDIDATE_PRESENTATION.read_text()
    ui = CANDIDATE_UI.read_text()

    assert "orderCngCandidatesForSelection" in presentation
    assert "it.detourMinutes" in presentation
    assert presentation.index("it.detourMinutes") < presentation.index("it.ranking.rank")
    assert "CHEAPEST" in presentation
    assert "SECOND_CHEAPEST" in presentation
    assert "orderedCandidates" in ui
    assert "semanticColors.successContainer" in ui
    assert "semanticColors.warningContainer" in ui
    # Prices outside the two cheapest tiers stay neutral.
    assert "CandidatePriceTier.OTHER ->" in ui
    assert "MaterialTheme.colorScheme.surfaceContainerHighest" in ui

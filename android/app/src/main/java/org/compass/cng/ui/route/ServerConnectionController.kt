package org.compass.cng.ui.route

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.compass.cng.BuildConfig
import org.compass.cng.domain.server.ServerConnection
import org.compass.cng.domain.server.ServerConnectionRepository
import org.compass.cng.domain.system.BackendSystemInfoRepository

/**
 * Server connection settings and backend version information for the route planner.
 *
 * It writes to the planner's single [RoutePlannerUiState] so navigation, stage
 * transitions and messages stay in one authoritative state.
 */
internal class ServerConnectionController(
    private val state: MutableStateFlow<RoutePlannerUiState>,
    private val repository: ServerConnectionRepository,
    private val backendSystemInfoRepository: BackendSystemInfoRepository,
    private val scope: CoroutineScope,
) {
    private var systemInfoJob: Job? = null

    /** The stage restored after leaving the server connection screen. */
    var returnStage: PlannerStage = PlannerStage.FOLLOW
        private set

    fun withSavedConnection(current: RoutePlannerUiState): RoutePlannerUiState =
        current.withServerConnection(repository.load())

    fun open() {
        if (state.value.stage != PlannerStage.SERVER_CONNECTION) {
            returnStage = state.value.stage
        }
        state.value = withSavedConnection(state.value).copy(
            stage = PlannerStage.SERVER_CONNECTION,
            operation = null,
            message = null,
            serverConnectionMessage = null,
        )
    }

    fun openForFailure(message: String, returnStage: PlannerStage) {
        this.returnStage = returnStage
        state.value = withSavedConnection(state.value).copy(
            stage = PlannerStage.SERVER_CONNECTION,
            operation = null,
            message = message,
            serverConnectionMessage = null,
        )
    }

    fun updateBaseUrl(value: String) {
        if (value.length <= 500) {
            state.value = state.value.copy(
                serverBaseUrlInput = value,
                serverAllowInsecureHttp = if (value == state.value.serverBaseUrlInput) {
                    state.value.serverAllowInsecureHttp
                } else {
                    false
                },
            ).withServerFeedback(null)
        }
    }

    fun updateUsername(value: String) {
        if (value.length <= 200 && '\n' !in value && '\r' !in value) {
            state.value = state.value.copy(serverUsernameInput = value).withServerFeedback(null)
        }
    }

    fun updatePassword(value: String) {
        if (value.length <= 500 && '\n' !in value && '\r' !in value) {
            state.value = state.value.copy(serverPasswordInput = value).withServerFeedback(null)
        }
    }

    fun updateAllowInsecureHttp(value: Boolean) {
        state.value = state.value.copy(serverAllowInsecureHttp = value).withServerFeedback(null)
    }

    fun save() {
        val current = state.value
        try {
            val connection = ServerConnection.create(
                baseUrl = current.serverBaseUrlInput,
                username = current.serverUsernameInput,
                password = current.serverPasswordInput,
                allowInsecureHttp = current.serverAllowInsecureHttp,
                requireCredentials = !BuildConfig.COMPASS_OIDC_ENABLED,
            )
            val saved = repository.save(connection)
            state.value = current.withServerConnection(saved).copy(
                stage = if (current.stage == PlannerStage.OPTIONS) current.stage else returnStage,
                message = null,
                serverConnectionMessage = null,
                // Another server may run another version.
                backendSystemInfo = null,
            )
            refreshBackendSystemInfo()
        } catch (error: IllegalArgumentException) {
            state.value = current.withServerFeedback(error.message ?: INVALID_SERVER_CONFIGURATION)
        } catch (_: Exception) {
            state.value = current.withServerFeedback(SERVER_CONFIGURATION_NOT_SAVED)
        }
    }

    fun refreshBackendSystemInfo() {
        systemInfoJob?.cancel()
        systemInfoJob = scope.launch {
            state.value = state.value.copy(
                backendSystemInfoLoading = true,
                backendSystemInfoError = null,
            )
            runCatching { backendSystemInfoRepository.load() }
                .onSuccess { info ->
                    state.value = state.value.copy(
                        backendSystemInfo = info,
                        backendSystemInfoLoading = false,
                        backendSystemInfoError = null,
                    )
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    state.value = state.value.copy(
                        backendSystemInfoLoading = false,
                        backendSystemInfoError = BACKEND_INFO_UNAVAILABLE,
                    )
                }
        }
    }

    private fun RoutePlannerUiState.withServerFeedback(feedback: String?): RoutePlannerUiState =
        if (stage == PlannerStage.OPTIONS) copy(serverConnectionMessage = feedback)
        else copy(message = feedback, serverConnectionMessage = null)

    private companion object {
        const val INVALID_SERVER_CONFIGURATION = "Configurazione server non valida."
        const val SERVER_CONFIGURATION_NOT_SAVED = "Impossibile salvare la configurazione server."
        const val BACKEND_INFO_UNAVAILABLE = "Informazioni backend non disponibili."
    }
}

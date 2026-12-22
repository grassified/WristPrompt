package io.github.grassified.wristprompt.openai

import io.github.grassified.wristprompt.bridge.WatchAuthState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class FailureEvent(val label: String) {
    CONNECTION("Phone connection failed"),
    AUTH("Authentication failed"),
    CATALOG("Model loading failed"),
    CATALOG_NETWORK("Model loading · network error"),
    INFERENCE("Inference failed"),
    INFERENCE_NETWORK("Inference · network error"),
}

internal class LocalDiagnostics {
    private val history = MutableStateFlow(emptyList<FailureEvent>())
    val events = history.asStateFlow()
    private var lastBridge = WatchAuthState.IDLE
    private var authFailed = false
    private var expired = false
    private var needsAuthorization = false

    private fun record(event: FailureEvent) {
        history.update { listOf(event) + it.take(15) }
    }

    fun observeConnection(
        bridge: WatchAuthState, failed: Boolean, expired: Boolean = false,
        reauthorizationRequired: Boolean = false, signedOut: Boolean = false,
    ) {
        if (bridge != lastBridge) {
            when (bridge) {
                WatchAuthState.ERROR, WatchAuthState.MULTIPLE_PHONES,
                WatchAuthState.COMPANION_UNAVAILABLE -> record(FailureEvent.CONNECTION)
                else -> Unit
            }
            lastBridge = bridge
        }
        if ((failed && !authFailed) || (expired && !this.expired) ||
            (reauthorizationRequired && !needsAuthorization && !signedOut)
        ) record(FailureEvent.AUTH)
        this.expired = expired
        needsAuthorization = reauthorizationRequired
        authFailed = failed
    }

    fun catalogFailure(network: Boolean) {
        record(if (network) FailureEvent.CATALOG_NETWORK else FailureEvent.CATALOG)
    }

    fun failure(problem: ApiProblem, catalog: Boolean = false) {
        record(when (problem) {
            ApiProblem.INVALID_API_KEY, ApiProblem.REAUTHORIZE, ApiProblem.API_KEY_MISSING -> FailureEvent.AUTH
            ApiProblem.NETWORK -> if (catalog) FailureEvent.CATALOG_NETWORK else FailureEvent.INFERENCE_NETWORK
            else -> if (catalog) FailureEvent.CATALOG else FailureEvent.INFERENCE
        })
    }

    fun clear() { history.value = emptyList() }
}

internal fun List<FailureEvent>.redactedReport() = joinToString("\n") { it.label }

internal fun ProofState.operationDescription() = when {
    stage == ProofStage.LOADING && attemptId == null -> "Loading models"
    else -> "Response in progress"
}

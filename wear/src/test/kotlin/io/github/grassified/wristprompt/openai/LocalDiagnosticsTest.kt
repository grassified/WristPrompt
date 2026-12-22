package io.github.grassified.wristprompt.openai

import io.github.grassified.wristprompt.bridge.WatchAuthState
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalDiagnosticsTest {
    @Test fun onlyStaticCategoriesReachClipboard() {
        val log = LocalDiagnostics()
        val failure = ApiFailure(ApiProblem.NETWORK, code = "secret", requestId = "https://private")
        log.failure(failure.problem, catalog = true)
        log.observeConnection(WatchAuthState.COMPANION_UNAVAILABLE, true)
        log.failure(ApiProblem.PROTOCOL)
        assertEquals("Inference failed\nAuthentication failed\nPhone connection failed\nModel loading · network error",
            log.events.value.redactedReport())
    }

    @Test fun evictsOldestAndClearSurvivesRepeatedObservation() {
        val log = LocalDiagnostics()
        log.failure(ApiProblem.NETWORK)
        repeat(20) { log.failure(ApiProblem.NO_MODELS, catalog = true) }
        log.observeConnection(WatchAuthState.ERROR, false)
        assertEquals(listOf(FailureEvent.CONNECTION) + List(15) { FailureEvent.CATALOG }, log.events.value)
        log.clear()
        log.observeConnection(WatchAuthState.ERROR, false)
        assertEquals("", log.events.value.redactedReport())
    }

    @Test fun signOutIsQuietAndIndependentFailuresStillCount() {
        val log = LocalDiagnostics()
        val idle = WatchAuthState.IDLE
        log.observeConnection(idle, false, reauthorizationRequired = true, signedOut = true)
        assertEquals(emptyList<FailureEvent>(), log.events.value)
        log.observeConnection(idle, false)
        log.observeConnection(idle, false, reauthorizationRequired = true)
        repeat(2) { log.observeConnection(idle, true, reauthorizationRequired = true) }
        log.observeConnection(idle, true, expired = true, reauthorizationRequired = true)
        assertEquals(List(3) { FailureEvent.AUTH }, log.events.value)
    }

    @Test fun stopDescribesCatalogProofAndChat() {
        val loading = ProofState(stage = ProofStage.LOADING)
        assertEquals("Loading models", loading.operationDescription())
        assertEquals("Response in progress", loading.copy(attemptId = 1L).operationDescription())
        assertEquals("Response in progress", ProofState().operationDescription())
    }
}

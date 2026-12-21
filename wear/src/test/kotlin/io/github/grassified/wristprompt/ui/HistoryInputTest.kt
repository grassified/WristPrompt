package io.github.grassified.wristprompt.ui

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.openai.HistorySession
import io.github.grassified.wristprompt.storage.HistoryScope
import org.junit.Assert.*
import org.junit.Test

class HistoryInputTest {
    private val scope = HistoryScope("owner", InferenceRoute.CHATGPT_PLAN)
    private val session = HistorySession(scope)
    private val navigation = ShellNavigationViewModel(Surface.HISTORY)

    @Test fun recreatedScreenRebindsSearchAndRenameWithoutRelaunch() {
        for (target in listOf(null, "chat-id")) {
            navigation.beginHistoryInput(session, target)
            val original = checkNotNull(navigation.historyInput)
            assertTrue(original.claimLaunch())
            // A new composition reads the retained navigation ViewModel again.
            val rebound = checkNotNull(navigation.historyInput)
            assertEquals(original.registryKey, rebound.registryKey)
            assertEquals(target, rebound.renameId)
            assertFalse(rebound.claimLaunch())
            assertTrue(navigation.consumeHistoryInput(rebound, session))
            assertFalse(navigation.consumeHistoryInput(original, session))
        }
    }

    @Test fun replacedSessionCannotReceiveResultsEvenWithIdenticalScope() {
        for (current in listOf(null, HistorySession(scope.copy(owner = "other")),
            HistorySession(scope.copy(route = InferenceRoute.OPENAI_API_KEY)), HistorySession(scope))) {
            navigation.beginHistoryInput(session, "chat-id")
            assertFalse(navigation.consumeHistoryInput(checkNotNull(navigation.historyInput), current))
            assertNull(navigation.historyInput)
        }
    }

    @Test fun lateCallbackCannotConsumeReplacementOrChangeOperation() {
        navigation.beginHistoryInput(session, null)
        val old = checkNotNull(navigation.historyInput)
        navigation.beginHistoryInput(session, "ignored")
        assertSame(old, navigation.historyInput)
        val replacement = HistorySession(scope)
        navigation.beginHistoryInput(replacement, "chat-id")
        val next = checkNotNull(navigation.historyInput)
        assertNotEquals(old.registryKey, next.registryKey)
        assertFalse(navigation.consumeHistoryInput(old, replacement))
        assertSame(next, navigation.historyInput)
        assertTrue(navigation.consumeHistoryInput(next, replacement))
    }

    @Test fun freshProcessDoesNotRestoreOrReusePendingRename() {
        navigation.beginHistoryInput(session, "chat-id")
        val old = checkNotNull(navigation.historyInput)
        val fresh = ShellNavigationViewModel(Surface.HISTORY)
        assertNull(fresh.historyInput)
        val current = HistorySession(scope)
        fresh.beginHistoryInput(current, null)
        val search = checkNotNull(fresh.historyInput)
        assertNotEquals(old.registryKey, search.registryKey)
        assertFalse(fresh.consumeHistoryInput(old, current))
        assertTrue(fresh.consumeHistoryInput(search, current))
    }
}

package io.github.grassified.wristprompt.openai

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.storage.ConversationKey
import io.github.grassified.wristprompt.storage.ConversationSummary
import io.github.grassified.wristprompt.storage.HistoryScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistorySearchTest {
    private val scope = HistoryScope("owner", InferenceRoute.CHATGPT_PLAN)
    private val session = HistorySession(scope)
    private val key = ConversationKey("1", scope.owner, scope.route.name, "model", "openai", "v1")
    private val first = ConversationSummary(key, "École Αθήνα", 3, 1)
    private val second = ConversationSummary(key.copy(id = "2"), "Ecole notes", 2, 1)
    private val entries = listOf(first, second)

    @Test fun blankResetsAndSubstringPreservesOrder() {
        assertEquals(entries, session.results(entries, "  "))
        assertEquals(entries, session.results(entries, "CoL"))
        assertEquals(emptyList<ConversationSummary>(), session.results(entries, "model"))
    }

    @Test fun canonicalAndCaseInsensitiveUnicode() {
        assertEquals(listOf(first), session.results(entries, "e\u0301COLE"))
        assertEquals(listOf(first), session.results(entries, "ΑΘΉΝΑ"))
    }

    @Test fun rejectsForeignOwnersAndRoutesEvenForLegacyDisplayRows() {
        val mixed = listOf(first, first.copy(key = key.copy(owner = "other")),
            first.copy(key = key.copy(route = "OPENAI_API_KEY")), first.copy(key = key.copy(route = "future")))
        assertEquals(listOf(first), session.results(mixed, "cole"))
    }

    @Test fun inputIsBoundedAndCannotCrossSessionsEvenAfterSwitchingBack() {
        assertNull(session.searchInput(null, "notes"))
        assertNull(session.searchInput(HistorySession(scope.copy(owner = "other")), "notes"))
        assertNull(session.searchInput(HistorySession(scope.copy(route = InferenceRoute.OPENAI_API_KEY)), "notes"))
        assertNull(session.searchInput(HistorySession(scope), "notes"))
        assertNull(session.searchInput(session, "a".repeat(121)))
        assertEquals(120, session.searchInput(session, "a".repeat(120))?.length)
        assertEquals("", session.searchInput(session, "   "))
    }

    @Test fun updatedSummariesReplaceMatchesAfterRenameAndDelete() {
        assertEquals(listOf(second), session.results(entries, "notes"))
        val renamed = first.copy(title = "Notes")
        assertEquals(listOf(renamed), session.results(listOf(renamed, second.copy(title = "Other")), "notes"))
        assertEquals(emptyList<ConversationSummary>(), session.results(emptyList(), "notes"))
    }
}

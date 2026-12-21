package io.github.grassified.wristprompt.openai

import io.github.grassified.wristprompt.bridge.SafeDiagnostics
import io.github.grassified.wristprompt.storage.ConversationSummary
import io.github.grassified.wristprompt.storage.HistoryScope
import java.text.Normalizer

// Identity changes on re-verification, even when the same account returns.
class HistorySession internal constructor(internal val scope: HistoryScope) {
    internal fun searchInput(current: HistorySession?, text: CharSequence): String? =
        if (this === current && text.length <= MAX_HISTORY_QUERY) text.toString().trim() else null

    internal fun results(entries: List<ConversationSummary>, query: String): List<ConversationSummary> {
        val needle = Normalizer.normalize(query.trim(), Normalizer.Form.NFC)
        return entries.filter {
            scope.canView(it.key) && (needle.isEmpty() || (it.route == scope.route.name &&
                Normalizer.normalize(it.title, Normalizer.Form.NFC).contains(needle, ignoreCase = true)))
        }
    }
}

internal const val MAX_HISTORY_QUERY = 120

data class ConversationHistory(
    val entries: List<ConversationSummary> = emptyList(), val loading: Boolean = false, val error: String? = null,
    val session: HistorySession? = null,
) { override fun toString() = SafeDiagnostics.REDACTED }

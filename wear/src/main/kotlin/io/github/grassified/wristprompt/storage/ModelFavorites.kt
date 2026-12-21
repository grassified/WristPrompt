package io.github.grassified.wristprompt.storage

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.grassified.wristprompt.auth.InferenceRoute
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The owner is the existing opaque, local conversation owner; route identifies the provider. */
internal class ModelFavorites(private val store: DataStore<Preferences>) {
    private fun key(scope: HistoryScope) = stringSetPreferencesKey(
        "${if (scope.route == InferenceRoute.OPENROUTER_API_KEY) "openrouter" else "openai"}:${scope.route.name}:${scope.owner}"
    )

    fun models(scope: HistoryScope): Flow<Set<String>> = store.data.map { it[key(scope)].orEmpty() }

    suspend fun set(scope: HistoryScope, id: String, favorite: Boolean) {
        store.edit { preferences ->
            val key = key(scope)
            val previous = preferences[key].orEmpty()
            val next = if (favorite) previous + id else previous - id
            if (next.isEmpty()) preferences.remove(key) else preferences[key] = next
        }
    }
}

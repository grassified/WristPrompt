package io.github.grassified.wristprompt.ui

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.storage.ModelFavorites
import kotlinx.coroutines.flow.catch
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.flow.map

internal fun <T> favoritesFirst(models: List<T>, favorites: Set<String>, id: (T) -> String): List<T> {
    val (saved, remaining) = models.partition { id(it) in favorites }
    return saved + remaining
}

internal class FavoritePicker(
    val ids: Set<String>?,
    val managing: Boolean,
    val changeMode: () -> Unit,
    val set: (String, Boolean) -> Unit,
)

@Composable
internal fun rememberFavoritePicker(proof: InferenceViewModel, store: ModelFavorites?): FavoritePicker {
    val observed by proof.favoriteScope.collectAsStateWithLifecycle()
    val scope = observed?.takeIf { proof.currentFavoriteScope() == it }
    return key(scope, store) {
        var managing by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        val models = remember(scope, store) {
            if (scope == null || store == null) null else store.models(scope)
                .map<Set<String>, Set<String>?> { it }
                .catch { emit(null) }
        }
        val ids = models?.collectAsStateWithLifecycle(initialValue = null)?.value
        FavoritePicker(ids.takeUnless { failed }, managing && ids != null && !failed, { managing = !managing }) { id, favorite ->
            if (scope != null && store != null && proof.currentFavoriteScope() == scope && ids != null && !failed) {
                proof.setFavorite(store, scope, id, favorite) { failed = true }
            }
        }
    }
}

internal fun ShellListScope.favoriteMode(picker: FavoritePicker) {
    if (picker.ids != null) action(if (picker.managing) "Done" else "Manage favorites", onClick = picker.changeMode)
}

internal fun ShellListScope.favoriteActions(picker: FavoritePicker, models: List<Pair<String, String>>) {
    items(count = models.size, key = { "favorite:${models[it].first}" }, contentType = { "favorite" }) { index ->
        val (id, name) = models[index]
        val saved = id in picker.ids.orEmpty()
        Button(onClick = { picker.set(id, !saved) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                toggleableState = ToggleableState(saved)
                stateDescription = if (saved) "Favorite" else "Not a favorite"
            },
            label = { Text(if (saved) "★ $name" else "☆ $name", maxLines = 3) })
    }
}

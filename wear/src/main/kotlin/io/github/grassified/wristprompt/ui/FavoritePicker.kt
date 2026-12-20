package io.github.grassified.wristprompt.ui

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.storage.ModelFavorites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
        val coroutine = rememberCoroutineScope()
        FavoritePicker(ids.takeUnless { failed }, managing && ids != null && !failed, { managing = !managing }) { id, favorite ->
            if (scope != null && store != null && proof.currentFavoriteScope() == scope && ids != null && !failed) {
                coroutine.launch {
                    if (proof.currentFavoriteScope() != scope) return@launch
                    try { store.set(scope, id, favorite) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                }
            }
        }
    }
}

internal fun ShellListScope.favoriteMode(picker: FavoritePicker) {
    if (picker.ids != null) action(if (picker.managing) "Done editing favorites" else "Manage favorites", onClick = picker.changeMode)
}

internal fun ShellListScope.favoriteActions(picker: FavoritePicker, models: List<Pair<String, String>>) {
    items(count = models.size, key = { "favorite:${models[it].first}" }, contentType = { "favorite" }) { index ->
        val (id, name) = models[index]
        val saved = id in picker.ids.orEmpty()
        Button(onClick = { picker.set(id, !saved) }, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (saved) "Remove favorite · $name" else "Add favorite · $name") })
    }
}

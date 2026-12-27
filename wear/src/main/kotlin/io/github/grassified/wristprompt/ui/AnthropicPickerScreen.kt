package io.github.grassified.wristprompt.ui

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Text
import io.github.grassified.wristprompt.anthropic.AnthropicPicker
import io.github.grassified.wristprompt.anthropic.NativeModel

@Composable
internal fun AnthropicPickerScreen(model: AnthropicPicker, back: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    DisposableEffect(model) { onDispose { model.leave() } }
    var pending by remember { mutableStateOf<((CharSequence) -> Unit)?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    val input = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val accept = pending
        pending = null
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(CHAT_INPUT_KEY)?.let { accept?.invoke(it) }
        }
    }
    fun prompt(label: String, accept: (CharSequence) -> Unit) {
        pending = accept
        unavailable = false
        try {
            input.launch(chatInputIntent(label))
        } catch (_: ActivityNotFoundException) {
            pending = null
            unavailable = true
        }
    }

    val snapshot = state
    var managing by remember(snapshot.rows) { mutableStateOf(false) }
    val prefs = snapshot.preferences
    val matches = remember(snapshot.rows, snapshot.query, prefs.favorites) {
        favoritesFirst(snapshot.rows.orEmpty().filter { it.name.contains(snapshot.query, ignoreCase = true) },
            prefs.favorites, NativeModel::id)
    }
    val scroll = remember(snapshot.workspace, snapshot.query, managing) { TransformingLazyColumnState() }
    ShellList(Modifier.fillMaxSize(), scroll) {
        action("Back", onClick = back)
        item { ShellText("Anthropic models", heading = true) }
        paragraphs(if (model.forInference) "Direct API billing · Tap a model to use it for one-turn text."
            else "Direct API billing · Send unavailable")
        if (!model.enabled) {
            paragraphs("Discovery disabled.")
            return@ShellList
        }
        snapshot.error?.let { paragraphs(it) }
        if (unavailable) paragraphs("Watch keyboard unavailable.")
        snapshot.workspace?.let { paragraphs(it) }
        action(if (snapshot.workspace == null) "Enter workspace ID" else "Change workspace", pending == null) {
            prompt("Claude workspace ID") { model.workspace(snapshot, it.toString()) }
        }
        if (snapshot.loading) {
            action("Stop") { model.stop(snapshot) }
        } else if (snapshot.workspace != null) {
            action("Refresh models", !snapshot.saving) { model.refresh(snapshot) }
        }
        val rows = snapshot.rows ?: return@ShellList
        if (rows.isEmpty()) {
            paragraphs("No models returned for this workspace.")
            return@ShellList
        }
        action("Search models", pending == null && !snapshot.saving) {
            prompt("Model name") { model.search(snapshot, it) }
        }
        if (snapshot.query.isNotEmpty()) {
            paragraphs(snapshot.query)
            action("Clear search") { model.search(snapshot, "") }
        }
        val picker = FavoritePicker(prefs.favorites, managing, { managing = !managing }) { id, add ->
            model.favorite(snapshot, id, add)
        }
        favoriteMode(picker)
        if (matches.isEmpty()) paragraphs("No matching models.")
        if (managing) favoriteActions(picker, matches.map { it.id to it.name })
        else for (row in matches) item(key = row.id) {
            val chosen = row.id == prefs.selected
            Button(onClick = { model.select(snapshot, row.id) }, enabled = !snapshot.saving,
                modifier = Modifier.fillMaxWidth().semantics { selected = chosen },
                label = { Text(row.name) },
                secondaryLabel = if (chosen) { { Text("Selected") } } else null)
        }
    }
}

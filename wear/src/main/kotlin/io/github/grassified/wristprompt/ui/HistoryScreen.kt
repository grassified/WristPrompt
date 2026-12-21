package io.github.grassified.wristprompt.ui

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.openai.MAX_HISTORY_QUERY
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun HistoryScreen(proof: InferenceViewModel, navigation: ShellNavigationViewModel) {
    val history by proof.history.collectAsStateWithLifecycle()
    val chatBusy by remember(proof) { proof.chat.map { it.busy }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = false)
    val inference by proof.state.collectAsStateWithLifecycle()
    val busy = chatBusy || inference.busy || history.loading
    val switching by proof.routeSwitching.collectAsStateWithLifecycle()
    val session = history.session?.takeIf { !switching && it === proof.currentHistorySession() }
    var query by remember(session) { mutableStateOf("") }
    var selectedId by remember(session) { mutableStateOf<String?>(null) }
    var deleteConfirmation by remember(session) { mutableStateOf(false) }
    var inputError by remember(session) { mutableStateOf<String?>(null) }
    val entries = remember(session, history.entries, query) {
        session?.results(history.entries, query).orEmpty()
    }
    val selected = entries.firstOrNull { it.id == selectedId }
    var pending by remember(session) { mutableStateOf(false) }
    var renameId by remember(session) { mutableStateOf<String?>(null) }
    val input = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = renameId
        val current = proof.currentHistorySession()
        val valid = pending && session != null && session === current
        pending = false
        renameId = null
        if (valid && result.resultCode == Activity.RESULT_OK) {
            val text = result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(CHAT_INPUT_KEY)
            if (text != null) {
                if (id != null) proof.renameChat(id, text.toString())
                else {
                    val value = session?.searchInput(current, text)
                    if (value == null) inputError = "Search with up to $MAX_HISTORY_QUERY characters."
                    else query = value
                }
            }
        }
    }
    fun launchInput(id: String? = null) {
        if (pending || session == null || session !== proof.currentHistorySession()) return
        pending = true
        renameId = id
        inputError = null
        try { input.launch(chatInputIntent(if (id == null) "Search chat titles" else "Chat name")) }
        catch (_: ActivityNotFoundException) {
            pending = false
            renameId = null
            inputError = "Text input is unavailable. Try again later."
        }
    }
    val scroll = rememberShellScroll(navigation, Surface.HISTORY)
    var initial by remember { mutableStateOf(true) }
    LaunchedEffect(query, selected?.id) {
        if (!initial) scroll.scrollToItem(0)
        initial = false
    }
    BackHandler(enabled = selected != null) { selectedId = null; deleteConfirmation = false }
    ShellList(Modifier.fillMaxSize(), scroll) {
        item { ShellText("Chats", heading = true) }
        action("New Chat") { proof.newChat(); navigation.chatPosition = null; navigation.open(Surface.CHAT) }
        if (history.loading) item { ShellText("Loading chats…") }
        history.error?.let { error -> item { ShellText(error) } }
        inputError?.let { error -> item { ShellText(error) } }
        if (selected == null) {
            action("Search chat titles", session != null && !history.loading && !pending) { launchInput() }
            if (query.isNotEmpty()) {
                item { ShellText("Search: $query") }
                action("Clear search") { query = ""; inputError = null }
            }
            if (entries.isEmpty() && !history.loading && history.error == null) {
                item { ShellText(if (query.isEmpty()) "No saved chats for this account." else "No matching chats.") }
            }
            entries.forEach { entry ->
                action(entry.title) { selectedId = entry.id; deleteConfirmation = false }
            }
            action("Refresh", !history.loading) { proof.refreshHistory() }
            action("Back") { navigation.back() }
        } else {
            item { ShellText(selected.title, heading = true) }
            item { ShellText("Model: ${selected.model}", compact = true) }
            if (deleteConfirmation) {
                item { ShellText("Delete this chat from this watch? Its messages cannot be recovered here.") }
                action("Delete chat") { proof.deleteChat(selected.id); selectedId = null; deleteConfirmation = false }
                action("Cancel") { deleteConfirmation = false }
            } else {
                action("Open chat", !busy) { proof.openChat(selected.id) {
                    if (navigation.surface.value == Surface.HISTORY) { navigation.chatPosition = null; navigation.open(Surface.CHAT) }
                } }
                action("Rename", !busy && !pending) { launchInput(selected.id) }
                action("Delete", !busy) { deleteConfirmation = true }
                action("Back to chats") { selectedId = null }
            }
        }
    }
}

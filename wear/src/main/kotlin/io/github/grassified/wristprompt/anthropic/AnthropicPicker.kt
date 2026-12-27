package io.github.grassified.wristprompt.anthropic

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.auth.ActiveRouteRepository
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.RouteSelection
import io.github.grassified.wristprompt.auth.AnthropicKeyLease
import io.github.grassified.wristprompt.auth.AnthropicKeyRepository
import io.github.grassified.wristprompt.bridge.SafeDiagnostics
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.security.MessageDigest

internal data class NativePreferences(val selected: String? = null, val favorites: Set<String> = emptySet()) {
    override fun toString() = SafeDiagnostics.REDACTED
}

private class ModelScope(val lease: AnthropicKeyLease, workspace: String) {
    private val digest = MessageDigest.getInstance("SHA-256").digest(workspace.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
    private val prefix = "${lease.billing}:${lease.owner}:${lease.generation}:$digest"
    private val selected = stringPreferencesKey("$prefix:selected")
    private val favorites = stringSetPreferencesKey("$prefix:favorites")

    fun read(data: Preferences, rows: List<NativeModel>): NativePreferences {
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        return NativePreferences(data[selected]?.takeIf(ids::contains), data[favorites].orEmpty().intersect(ids))
    }

    // The visible projection can omit dormant IDs. Edit only the requested field.
    fun select(data: MutablePreferences, id: String) {
        data[selected] = id
    }

    fun favorite(data: MutablePreferences, id: String, add: Boolean) {
        val stored = data[favorites].orEmpty()
        data[favorites] = if (add) stored + id else stored - id
    }
}

internal data class PickerState(
    val workspace: String? = null,
    val loading: Boolean = false,
    val rows: List<NativeModel>? = null,
    val preferences: NativePreferences = NativePreferences(),
    val error: String? = null,
    val query: String = "",
    val saving: Boolean = false,
    private val revision: Any = Any(),
) {
    override fun toString() = SafeDiagnostics.REDACTED
}

internal class AnthropicPicker(
    private val keys: AnthropicKeyRepository,
    private val store: DataStore<Preferences>,
    private val catalog: AnthropicCatalog?,
    private val routes: ActiveRouteRepository? = null,
) : ViewModel() {
    private val native = routes?.anthropic
    private var discoveryRoute: RouteSelection? = null
    val forInference get() = native != null
    val enabled get() = catalog != null
    private val mutable = MutableStateFlow(PickerState())
    val state = mutable.asStateFlow()
    private var epoch = keys.leaseEpoch.value
    private var scope: ModelScope? = null
    private var operation: Job? = null

    init {
        viewModelScope.launch {
            keys.leaseEpoch.collect { synchronize() }
        }
        if (native != null && routes != null) viewModelScope.launch {
            routes.state.collect {
                if (discoveryRoute != null && discoveryRoute != routes.state.value.availableSelection) leave()
            }
        }
    }

    private fun synchronize() {
        if (epoch !== keys.leaseEpoch.value) reset()
    }

    fun reset() {
        native?.invalidate()
        leave()
    }

    // Discard picker state and the secret lease. Only a committed, key-free target survives navigation.
    fun leave() {
        discoveryRoute = null
        operation?.cancel()
        scope = null
        epoch = keys.leaseEpoch.value
        mutable.value = PickerState()
    }

    private fun accepts(snapshot: PickerState): Boolean {
        synchronize()
        return enabled && state.value === snapshot &&
            (discoveryRoute == null || discoveryRoute == routes?.state?.value?.availableSelection)
    }

    fun stop(snapshot: PickerState) {
        if (snapshot.loading && accepts(snapshot)) reset()
    }

    fun workspace(snapshot: PickerState, id: String) {
        if (!accepts(snapshot)) return
        reset()
        mutable.value = if (validWorkspace(id)) PickerState(workspace = id)
            else PickerState(error = ACCESS)
    }

    fun refresh(snapshot: PickerState) {
        val source = catalog ?: return
        val workspace = snapshot.workspace ?: return
        if (!accepts(snapshot)) return
        reset()
        if (native != null) {
            discoveryRoute = routes?.state?.value?.availableSelection?.takeIf {
                it.route == InferenceRoute.ANTHROPIC_API_KEY
            } ?: return
        }
        val pending = PickerState(workspace, loading = true)
        mutable.value = pending
        operation = viewModelScope.launch {
            try {
                val lease = keys.credential()
                if (lease == null) {
                    if (accepts(pending)) mutable.value = PickerState(error = KEY)
                    return@launch
                }
                if (!accepts(pending) || lease.epoch !== epoch) return@launch
                val rows = source.load(lease, workspace)
                val owner = ModelScope(lease, workspace)
                val prefs = owner.read(store.data.first(), rows)
                if (keys.current(lease) && isActive && accepts(pending)) {
                    scope = owner
                    mutable.value = PickerState(workspace, rows = rows, preferences = prefs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && accepts(pending)) mutable.value = PickerState(workspace, error = message(e))
            }
        }
    }

    fun search(snapshot: PickerState, query: CharSequence) {
        if (accepts(snapshot) && snapshot.rows != null && !snapshot.saving) {
            mutable.value = snapshot.copy(query = query.take(80).toString().filterNot(Char::isISOControl).trim())
        }
    }

    fun select(snapshot: PickerState, id: String) =
        save(snapshot, id, selecting = true) { select(it, id) }

    fun favorite(snapshot: PickerState, id: String, add: Boolean) =
        save(snapshot, id) { favorite(it, id, add) }

    private fun save(snapshot: PickerState, id: String, selecting: Boolean = false, edit: ModelScope.(MutablePreferences) -> Unit) {
        val owner = scope ?: return
        if (!accepts(snapshot) || snapshot.saving || snapshot.rows?.any { it.id == id } != true) return
        if (selecting) native?.invalidate()
        val pending = snapshot.copy(saving = true, error = null)
        mutable.value = pending
        operation = viewModelScope.launch {
            try {
                val saved = keys.withCurrent(owner.lease) {
                    store.edit { owner.edit(it) }
                }
                if (saved != null && isActive && accepts(pending)) {
                    val preferences = owner.read(saved, snapshot.rows)
                    if (selecting && preferences.selected == id) discoveryRoute?.let { selection ->
                        native?.select(selection, checkNotNull(snapshot.workspace), snapshot.rows.single { it.id == id }, owner.lease)
                    }
                    mutable.value = snapshot.copy(preferences = preferences, error = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isActive && accepts(pending)) mutable.value = snapshot.copy(error = STORAGE)
            }
        }
    }

    private fun message(e: Exception) = when ((e as? CatalogFailure)?.problem) {
        AnthropicProblem.CHECK_KEY -> KEY
        AnthropicProblem.CHECK_ACCESS, AnthropicProblem.CHECK_REQUEST -> ACCESS
        AnthropicProblem.CHECK_BILLING -> "Check payment details in Claude Console."
        AnthropicProblem.CHECK_LIMITS_OR_WAIT -> "Check workspace limits. Wait before refreshing."
        AnthropicProblem.CHECK_CONNECTION -> "Check your watch connection, then refresh."
        AnthropicProblem.SERVICE_BUSY -> "Anthropic unavailable. Refresh later."
        null -> STORAGE
        else -> "Cannot verify the model list. Refresh later."
    }

    private companion object {
        const val KEY = "Check or replace your Anthropic key."
        const val ACCESS = "Check the workspace ID and key permissions in Claude Console."
        const val STORAGE = "Check watch storage and reload."
    }
}

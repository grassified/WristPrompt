package io.github.grassified.wristprompt.openrouter

import io.github.grassified.wristprompt.openai.LocalDiagnostics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.OpenRouterKeyState
import io.github.grassified.wristprompt.auth.RouteSelectionState
import io.github.grassified.wristprompt.storage.SecureStorageException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.Normalizer

internal data class OpenRouterCatalogState(
    val onOpenRouter: Boolean = false,
    val loading: Boolean = false,
    val result: PublicCatalogResult? = null,
    val query: String = "",
    val selectedId: String? = null,
    val details: PublicModelCandidate? = null,
    val endpoints: EndpointDetails? = null,
    val providerPicker: Boolean = false,
    val providers: OpenRouterProviders? = null,
    val providerMetadataTime: Long? = null,
)

private data class CatalogScope(val routeRevision: Long, val keyGeneration: Long?, val keyStorageError: Boolean)

internal class OpenRouterCatalogViewModel(
    private val route: StateFlow<RouteSelectionState>,
    private val key: StateFlow<OpenRouterKeyState>,
    private val catalog: PublicModelCatalog,
    private val endpointSource: PublicEndpointSource? = null,
    private val textRoute: OpenRouterTextRoute? = null,
    private val diagnostics: LocalDiagnostics = LocalDiagnostics(),
    private val providerDiscovery: OpenRouterProviderDiscovery? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(OpenRouterCatalogState())
    val state = mutableState.asStateFlow()
    val textSelection = textRoute?.target
    val integratesProviders get() = providerDiscovery != null
    private var scope: CatalogScope? = null
    private var visible = false
    private var load: Job? = null
    private var operation = 0L
    private var endpointLoad: Job? = null
    private var endpointOperation = 0L

    init {
        viewModelScope.launch {
            combine(route, key) { _, _ -> Unit }.collect { synchronizeScope() }
        }
    }

    fun enter() {
        visible = true
        refresh()
    }

    fun leave() {
        visible = false
        cancelLoad()
        cancelEndpointLoad()
        mutableState.value = mutableState.value.copy(loading = false, result = null, query = "", details = null, endpoints = null, providerPicker = false, providers = null, providerMetadataTime = null)
    }

    fun refresh() {
        synchronizeScope()
        val expectedScope = scope ?: return
        if (!visible) return
        cancelLoad()
        cancelEndpointLoad()
        val request = operation
        mutableState.value = mutableState.value.copy(loading = true, result = null, details = null, endpoints = null, providerPicker = false, providers = null, providerMetadataTime = null)
        load = viewModelScope.launch {
            if (expectedScope != currentScope()) return@launch
            val result = catalog.load()
            if (isActive && visible && request == operation && expectedScope == currentScope()) {
                if (result is PublicCatalogResult.Failed) reportFailure(result.problem)
                mutableState.value = mutableState.value.copy(loading = false, result = result)
                val selected = textRoute?.availableTarget()
                if (selected != null && (result !is PublicCatalogResult.Loaded ||
                    result.candidates.none { it == selected.model })
                ) textRoute.invalidateSelection()
            }
        }
    }

    fun search(text: CharSequence, token: Long) {
        if (!canInteract() || token != operation) return
        mutableState.value = mutableState.value.copy(query = boundedCatalogQuery(text))
    }

    fun searchToken(): Long = operation

    fun isDiscovered(id: String): Boolean = canInteract() &&
        (state.value.result as? PublicCatalogResult.Loaded)?.candidates?.any { it.id == id } == true

    fun chooseModel(id: String) {
        showModel(id)
        if (integratesProviders) selectCandidate(id)
    }

    fun showModel(id: String) {
        if (!canInteract()) return
        val result = state.value.result as? PublicCatalogResult.Loaded ?: return
        val model = result.candidates.firstOrNull { it.id == id } ?: return
        cancelEndpointLoad()
        mutableState.value = state.value.copy(details = model, endpoints = null)
    }

    fun closeDetails() {
        cancelEndpointLoad()
        mutableState.value = state.value.copy(details = null, endpoints = null, providerPicker = false, providers = null, providerMetadataTime = null)
    }

    fun selectCandidate(id: String) {
        if (!canInteract() || state.value.details?.id != id) return
        if (state.value.selectedId != id) textRoute?.invalidateSelection()
        mutableState.value = state.value.copy(selectedId = id)
        if (providerDiscovery != null) openProviders()
    }

    fun openProviders() {
        val source = providerDiscovery ?: return
        val route = textRoute ?: return
        val expectedScope = scope ?: return
        if (!canInteract()) return
        val candidate = state.value.details?.takeIf { state.value.selectedId == it.id } ?: return
        cancelEndpointLoad()
        val request = endpointOperation
        mutableState.value = state.value.copy(providerPicker = true, providers = null, providerMetadataTime = null)
        endpointLoad = viewModelScope.launch {
            val result = try {
                val lease = route.discoveryLease()
                if (lease == null) OpenRouterProviders.Failed(CatalogProblem.ACCESS_DENIED)
                else source.load(candidate, lease)
            } catch (_: SecureStorageException) {
                OpenRouterProviders.Failed(CatalogProblem.ACCESS_DENIED)
            }
            if (isActive && canInteract() && scope == expectedScope && request == endpointOperation &&
                state.value.details == candidate && state.value.providerPicker
            ) {
                val selected = route.availableTarget()
                if (selected?.model?.id == candidate.id &&
                    (result !is OpenRouterProviders.Loaded || selected.candidate !in result.providers)
                ) route.invalidateSelection()
                if (result is OpenRouterProviders.Failed) reportFailure(result.problem)
                mutableState.value = state.value.copy(providers = result, providerMetadataTime = System.currentTimeMillis())
            }
        }
    }

    fun selectProvider(slug: String): Boolean {
        val route = textRoute ?: return false
        if (!canInteract()) return false
        val current = state.value
        val model = current.details?.takeIf { current.selectedId == it.id } ?: return false
        val loadedAt = current.providerMetadataTime?.takeIf(route::metadataIsFresh) ?: run {
            openProviders()
            return false
        }
        val result = current.providers as? OpenRouterProviders.Loaded ?: return false
        val selected = result.providers.singleOrNull { it.provider.slug == slug } ?: return false
        route.select(model, selected, loadedAt)
        return route.availableTarget()?.let { it.model == model && it.candidate == selected } == true
    }

    fun inspectProviderEndpoints() {
        val loaded = state.value.providers as? OpenRouterProviders.Loaded ?: return
        if (canInteract()) mutableState.value = state.value.copy(endpoints = EndpointDetails.Loaded(loaded.endpoints))
    }

    fun closeProviders() {
        cancelEndpointLoad()
        mutableState.value = state.value.copy(providerPicker = false, providers = null, providerMetadataTime = null)
    }

    fun openEndpoints() {
        if (!canInteract()) return
        val current = state.value
        val candidate = current.details ?: return
        if (current.selectedId != candidate.id) return
        cancelEndpointLoad()
        val keyStatus = key.value
        val available = endpointSource != null && keyStatus.generation != null && !keyStatus.storageError
        mutableState.value = current.copy(endpoints = if (available) EndpointDetails.Idle else EndpointDetails.Unavailable)
    }

    fun closeEndpoints() {
        cancelEndpointLoad()
        mutableState.value = state.value.copy(endpoints = null)
    }

    fun loadEndpoints() {
        val source = endpointSource ?: return
        if (!canInteract()) return
        val expectedScope = scope ?: return
        val current = state.value
        val candidate = current.details ?: return
        if (current.endpoints == null || current.endpoints == EndpointDetails.Unavailable) return
        cancelEndpointLoad()
        val request = endpointOperation
        mutableState.value = current.copy(endpoints = EndpointDetails.Loading)
        endpointLoad = viewModelScope.launch {
            if (expectedScope != currentScope()) return@launch
            val result = source.load(candidate)
            if (isActive && visible && endpointOperation == request && expectedScope == currentScope() &&
                state.value.details?.id == candidate.id
            ) {
                if (result is EndpointDetails.Failed) reportFailure(result.problem)
                mutableState.value = state.value.copy(endpoints = result)
            }
        }
    }

    private fun reportFailure(problem: CatalogProblem) {
        diagnostics.catalogFailure(network = problem == CatalogProblem.NETWORK || problem == CatalogProblem.TIMEOUT)
    }

    private fun cancelEndpointLoad() {
        endpointOperation++
        endpointLoad?.cancel()
        endpointLoad = null
    }

    private fun canInteract(): Boolean = visible && scope != null && scope == currentScope()

    private fun currentScope(): CatalogScope? {
        val selection = route.value.availableSelection?.takeIf { it.route == InferenceRoute.OPENROUTER_API_KEY }
            ?: return null
        val status = key.value
        return CatalogScope(selection.revision, status.generation, status.storageError)
    }

    private fun synchronizeScope() {
        val current = currentScope()
        if (scope == current) return
        scope = current
        textRoute?.invalidateSelection()
        cancelLoad()
        cancelEndpointLoad()
        mutableState.value = OpenRouterCatalogState(onOpenRouter = current != null)
    }

    private fun cancelLoad() {
        operation++
        load?.cancel()
        load = null
    }
}

internal fun boundedCatalogQuery(text: CharSequence): String {
    val limit = 80
    val end = minOf(text.length, limit).let { count ->
        if (count > 0 && text[count - 1].isHighSurrogate()) count - 1 else count
    }
    return text.subSequence(0, end).filterNot(Char::isISOControl).toString().trim()
}

internal const val VISIBLE_MODEL_LIMIT = 40

internal fun matchingCandidates(candidates: List<PublicModelCandidate>, query: String): List<PublicModelCandidate> {
    val needle = Normalizer.normalize(query, Normalizer.Form.NFC)
    if (needle.isEmpty()) return candidates
    return candidates.filter {
        it.id.contains(needle, ignoreCase = true) ||
            it.canonicalSlug.contains(needle, ignoreCase = true) ||
            Normalizer.normalize(it.name, Normalizer.Form.NFC).contains(needle, ignoreCase = true)
    }
}

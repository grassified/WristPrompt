package io.github.grassified.wristprompt.openai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.anthropic.*
import io.github.grassified.wristprompt.images.ImageFileStore
import io.github.grassified.wristprompt.images.LibraryImage
import io.github.grassified.wristprompt.auth.ActiveRouteRepository
import io.github.grassified.wristprompt.auth.CredentialMode
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.RouteSelection
import io.github.grassified.wristprompt.storage.SecureStorageException
import io.github.grassified.wristprompt.openrouter.OpenRouterTarget
import io.github.grassified.wristprompt.openrouter.PreparedOpenRouterText
import io.github.grassified.wristprompt.openrouter.prepareOpenRouterImages
import io.github.grassified.wristprompt.openrouter.OpenRouterTextRoute
import io.github.grassified.wristprompt.openrouter.prepareOpenRouterText
import io.github.grassified.wristprompt.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class RouteSwitchRequest { STARTED, BUSY, CONFIRM_DISCARD, UNAVAILABLE, ALREADY_SELECTED }

enum class ProofStage { IDLE, LOADING, READY, STREAMING, SUCCEEDED, OUTPUT_MISMATCH, FAILED, CANCELLED }
data class ProofState(
    val stage: ProofStage = ProofStage.IDLE, val models: List<AiModel> = emptyList(),
    val selectedSlug: String? = null, val output: String = "", val completedObserved: Boolean = false,
    val problem: ApiProblem? = null, val usageHint: Boolean = false,
    val protocolDetail: ProtocolDetail? = null, val httpStatus: Int? = null,
    val errorCode: String? = null, val requestId: String? = null, val errorShape: ErrorShape? = null,
    val mode: CredentialMode = CredentialMode.CHATGPT_PLAN,
    val attemptId: Long? = null,
    val configuration: InferenceConfiguration = InferenceConfiguration(),
    val thinkingNotice: String? = null,
    val thinkingSaving: Boolean = false,
    val modeRevision: Long = 0,
) {
    val busy: Boolean get() = stage == ProofStage.LOADING || stage == ProofStage.STREAMING
    override fun toString() = io.github.grassified.wristprompt.bridge.SafeDiagnostics.REDACTED
}

class InferenceViewModel internal constructor(
    private val accounts: StateFlow<InferenceAccessState>,
    private val session: InferenceSession,
    private val selectedModel: suspend (CredentialLease) -> String? = { null },
    private val saveModel: suspend (CredentialLease, String) -> Unit = { _, _ -> },
    private val conversationStore: ConversationStore? = null,
    private val conversationIdentity: suspend (CredentialLease) -> String = { throw SecureStorageException() },
    private val localConversationIdentity: (suspend (InferenceAccessState) -> String)? = null,
    private val conversationImages: ConversationImages? = null,
    private val generatedImages: GeneratedImages? = null,
    private val routes: ActiveRouteRepository? = null,
    internal val openRouterTextRoute: OpenRouterTextRoute? = null,
) : ViewModel() {
    internal val diagnostics = LocalDiagnostics()
    val routeSelection = routes?.state
    private val mutableRouteSwitching = MutableStateFlow(false)
    val routeSwitching = mutableRouteSwitching.asStateFlow()
    private val mutableSwitchBusy = MutableStateFlow(false)
    val switchBusy = mutableSwitchBusy.asStateFlow()
    private val mutableState = MutableStateFlow(ProofState())
    val state = mutableState.asStateFlow()
    private val conversation = ChatConversation()
    val imageSelection = io.github.grassified.wristprompt.images.ImageSelection()
    private var inputRevision = 0L
    private var deferredPlatformInput: Pair<String, Long>? = null
    private var observedAccess = accounts.value
    private var contextModel: String? = null
    private val mutableChat = MutableStateFlow(conversation.state)
    val chat = mutableChat.asStateFlow()
    private val mutableSentImageScope = MutableStateFlow(0L)
    val sentImageScope = mutableSentImageScope.asStateFlow()
    private var prepared: PreparedCatalog? = null
    private var operation: Job? = null
    @Volatile private var epoch = 0L
    // Main-confined ownership: Stop may cancel preparation/streaming, never an owned commit.
    private var completionOwner: Long? = null
    private var cleared = false
    private var historyScope: HistoryScope? = null
    private var catalogScope: HistoryScope? = null
    private val mutableFavoriteScope = MutableStateFlow<HistoryScope?>(null)
    internal val favoriteScope = mutableFavoriteScope.asStateFlow()

    internal fun currentFavoriteScope(): HistoryScope? {
        if (routeSwitching.value || accounts.value != observedAccess || !routeMatches(accounts.value)) return null
        val scope = favoriteScope.value ?: return null
        return if (scope.route == InferenceRoute.OPENROUTER_API_KEY) {
            scope.takeIf { historyOwnerCurrent(it) && accounts.value.route == it.route }
        } else scope.takeIf { catalogScope == it && prepared?.let(::compatible) == true }
    }
    internal fun setFavorite(store: ModelFavorites, scope: HistoryScope, id: String, favorite: Boolean,
        onFailure: () -> Unit = {}): Job? {
        if (currentFavoriteScope() != scope) return null
        return viewModelScope.launch {
            try { store.set(scope, id, favorite) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { onFailure() }
        }
    }

    private var writer: ConversationWriter? = null
    private val mutableHistory = MutableStateFlow(ConversationHistory())
    val history = mutableHistory.asStateFlow()
    private var restoreOnStartup = true
    private var openRouterHistoryGeneration: Long? = null
    private var inFlightOpenRouter: Pair<Long, OpenRouterTarget>? = null
    internal val anthropicRoute = routes?.anthropic
    private val nativeAccess = anthropicRoute?.let { route ->
        combine(route.target, route.keys.leaseEpoch, checkNotNull(routes).state) { target, _, state ->
            target?.takeIf { route.current(it, state.availableSelection) }
        }
    } ?: flowOf(null)
    private val mutableNative = MutableStateFlow<AnthropicTarget?>(null)
    internal val nativeTarget = mutableNative.asStateFlow()
    private val consent = MutableStateFlow<AnthropicTarget?>(null)
    internal val nativeConsent = consent.asStateFlow()
    private val mutablePhotos = MutableStateFlow<NativePhotos?>(null)
    internal val nativePhotos = mutablePhotos.asStateFlow()
    private val reviewedPhotos = MutableStateFlow<NativePhotos?>(null)
    internal val approvedPhotos = reviewedPhotos.asStateFlow()
    private var nativeDispatch: NativeDispatch? = null
    private var nativeReplay: AnthropicTurn.Replay? = null
    internal val nativeResult get() = nativeReplay?.result
    internal val operationEpoch get() = epoch

    private val openRouterAccess = openRouterTextRoute?.keyState?.map { key ->
        key.generation.takeIf { key.configured && !key.storageError }
    } ?: flowOf(null)
    init {
        routes?.let { viewModelScope.launch { it.load() } }
        viewModelScope.launch {
            combine(accounts, openRouterAccess, nativeAccess) { account, keyGeneration, native ->
                Triple(account, keyGeneration.takeIf { account.route == InferenceRoute.OPENROUTER_API_KEY },
                    native?.takeIf { account.route == it.route.route && account.modeRevision == it.route.revision })
            }.distinctUntilChanged().collectLatest { (account, keyGeneration, native) ->
                consent.value = null
                mutableNative.value = native
                val retainDraft = sameContextWithRouteStorageError(account)
                observedAccess = account
                cancelOperation()
                prepared = null
                historyScope = null
                openRouterHistoryGeneration = null
                catalogScope = null
                mutableFavoriteScope.value = null
                mutableHistory.value = ConversationHistory()
                if (!retainDraft) clearChat()
                mutableState.value = ProofState(problem = account.problem, mode = account.mode, modeRevision = account.modeRevision)
                if (account.usable && account.route?.openAiMode != null) loadModels()
                else if (keyGeneration != null && routeMatches(account)) loadOpenRouterHistory(account, keyGeneration)
            }
        }
        openRouterTextRoute?.let { route ->
            viewModelScope.launch {
                route.target.collect { selected ->
                    if (accounts.value.route != InferenceRoute.OPENROUTER_API_KEY) return@collect
                    val running = inFlightOpenRouter
                    if (running?.first == epoch && running.second !== selected && completionOwner == null) stop()
                    val entry = writer?.entry ?: return@collect
                    if (entry.route == OpenRouterReplayCodec.route && !conversation.state.busy &&
                        !canContinueOpenRouter(entry, route.availableTarget())
                    ) {
                        conversation.readOnly(readOnlyReason(entry, false))
                        publishChat()
                    }
                }
            }
        }
    }

    private suspend fun loadOpenRouterHistory(access: InferenceAccessState, generation: Long) {
        val route = openRouterTextRoute ?: return
        val store = conversationStore ?: return
        val run = epoch
        try {
            val identity = route.ownerIdentity() ?: return
            val owner = store.owner(identity)
            if (run != epoch || accounts.value != access || !routeMatches(access) ||
                route.keyState.value.generation != generation
            ) return
            openRouterHistoryGeneration = generation
            val scope = HistoryScope(owner, InferenceRoute.OPENROUTER_API_KEY)
            if (!historyOwnerCurrent(scope)) return
            mutableFavoriteScope.value = scope
            resolveHistory(scope, run)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (run == epoch) mutableHistory.value = ConversationHistory(error = "Saved OpenRouter chats could not be loaded.")
        }
    }
    internal fun switchRoute(
        route: InferenceRoute,
        inputPending: Boolean,
        discardConfirmed: Boolean = false,
        onCommitted: () -> Unit = {},
    ): RouteSwitchRequest {
        val repository = routes ?: return RouteSwitchRequest.UNAVAILABLE
        if (route == InferenceRoute.ANTHROPIC_API_KEY && anthropicRoute == null) return RouteSwitchRequest.UNAVAILABLE
        if (routeSwitching.value || operation?.isActive == true || completionOwner != null ||
            state.value.busy || chat.value.busy
        ) return RouteSwitchRequest.BUSY
        val previous = repository.state.value.availableSelection ?: return RouteSwitchRequest.UNAVAILABLE
        if (route == previous.route) return RouteSwitchRequest.ALREADY_SELECTED
        if (!discardConfirmed && (chat.value.draft.isNotEmpty() || imageSelection.selected.value.isNotEmpty() || inputPending)) {
            return RouteSwitchRequest.CONFIRM_DISCARD
        }
        mutableRouteSwitching.value = true
        mutableSwitchBusy.value = false
        viewModelScope.launch {
            try {
                val changed = session.changeRouteWhenIdle {
                    writer?.awaitIdle()
                    if (!repository.select(route, previous)) {
                        mutableSwitchBusy.value = true
                        return@changeRouteWhenIdle
                    }
                    restoreOnStartup = false
                    clearChat()
                    deferredPlatformInput = null
                    if (!cleared) onCommitted()
                }
                if (!changed) mutableSwitchBusy.value = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecureStorageException) {
                // Repository state blocks credential acquisition and exposes the storage failure.
            } finally {
                mutableRouteSwitching.value = false
            }
            val input = deferredPlatformInput
            deferredPlatformInput = null
            input?.let { (text, token) -> inputResult(text, token) }
            if (repository.state.value.availableSelection?.route == route && observedAccess == accounts.value &&
                observedAccess.route == route && observedAccess.usable && prepared == null
            ) loadModels()
        }
        return RouteSwitchRequest.STARTED
    }

    fun select(slug: String) {
        if (routeSwitching.value || operation?.isActive == true || state.value.busy || state.value.models.none { it.slug == slug }) return
        val catalog = prepared?.takeIf(::compatible) ?: return
        val run = epoch
        launchOperation {
            try {
                saveModel(catalog.credential, slug)
                if (run == epoch) {
                    val previous = conversation.configuration.controls.singleOrNull()
                    val changed = state.value.selectedSlug != slug
                    if (changed) {
                        // Explicit model changes start fresh replay, but keep the unsent review.
                        val draft = conversation.state.draft
                        val images = imageSelection.selected.value.toList()
                        clearChat()
                        if (draft.isNotEmpty()) conversation.draft(draft)
                        imageSelection.replace(emptyList(), images, images.toSet())
                        publishChat()
                    }
                    val capability = catalog.models.first { it.slug == slug }.thinking
                    val retained = previous?.let { old -> capability?.takeIf {
                        old.key == it.key && old.provider == it.provider && old.route == it.route && old.value in it.values
                    }?.selection(old.value) }
                    if (changed) conversation.configure(InferenceConfiguration(controls = listOfNotNull(retained)))
                    mutableState.value = state.value.copy(selectedSlug = slug, output = "", completedObserved = false, attemptId = null,
                        stage = if (state.value.stage == ProofStage.FAILED) ProofStage.FAILED else ProofStage.READY,
                        configuration = conversation.configuration,
                        thinkingNotice = if (changed && previous != null && retained == null) "Thinking level reset to Default for this model."
                            else thinkingValidationNotice(catalog, slug))
                    if (changed && previous != null) saveConfigurationCheckpoint(catalog, slug)
                }
            } catch (cancelled: CancellationException) { cancelled(run); throw cancelled
            } catch (failure: Exception) { failed(run, failure, catalog = true) }
        }
    }
    /** Only an explicit Send calls session.chat; control changes are atomic local checkpoints. */
    fun selectThinking(value: String?) {
        if (routeSwitching.value) return
        if (cleared || operation?.isActive == true || state.value.busy || chat.value.busy || chat.value.readOnlyReason != null) return
        val catalog = prepared?.takeIf(::compatible) ?: return
        val selected = state.value.selectedSlug ?: return
        val model = catalog.models.firstOrNull { it.slug == selected } ?: return
        val next = InferenceConfiguration(controls = if (value == null) emptyList()
            else listOfNotNull(model.thinking?.selection(value)))
        if (value != null && (next.controls.isEmpty() || model.thinking?.values?.contains(value) != true)) {
            mutableState.value = state.value.copy(thinkingNotice = "Thinking level is unsupported. Choose Default or a supported value.")
            return
        }
        val run = epoch
        mutableState.value = state.value.copy(thinkingSaving = true)
        launchOperation {
            try {
                saveConfigurationCheckpoint(catalog, selected, next)
                if (run == epoch && compatible(catalog)) {
                    conversation.configure(next)
                    mutableState.value = state.value.copy(configuration = next, thinkingNotice = null, thinkingSaving = false)
                    publishChat()
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) {
                if (run == epoch) mutableState.value = state.value.copy(thinkingSaving = false,
                    thinkingNotice = "Thinking level could not be saved. Previous selection retained.")
            }
        }
    }
    private suspend fun saveConfigurationCheckpoint(catalog: PreparedCatalog, selected: String,
        configuration: InferenceConfiguration = conversation.configuration) {
        val store = conversationStore ?: return
        val scope = catalogScope ?: throw ConversationStorageException()
        val activeWriter = writer ?: ConversationWriter(store, ConversationEntry(owner = scope.owner,
            route = catalog.credential.mode.name, model = selected, title = "Chat", updated = System.currentTimeMillis(),
            snapshot = conversation.snapshot())).also { writer = it }
        if (!canContinue(activeWriter.entry, catalog, selected)) throw ConversationStorageException()
        activeWriter.write(conversation.snapshot().copy(configuration = configuration))
    }
    private fun thinkingValidationNotice(catalog: PreparedCatalog, selected: String): String? = try {
        val model = catalog.models.firstOrNull { it.slug == selected } ?: throw ApiFailure(ApiProblem.THINKING_UNSUPPORTED)
        OpenAiRequestAdapter(model, catalog.credential.mode).validateConfiguration(conversation.configuration)
        null
    } catch (_: ApiFailure) { "Saved thinking level is unsupported. Choose Default or a supported value before Send." }
    fun loadModels() {
        if (routeSwitching.value || operation?.isActive == true || !accounts.value.usable || accounts.value.route?.openAiMode == null || !routeMatches(accounts.value)) return
        val priorModel = contextModel ?: state.value.selectedSlug
        val priorConfiguration = conversation.configuration
        val run = ++epoch
        prepared = null
        catalogScope = null
        mutableFavoriteScope.value = null
        writer?.entry?.let { conversation.readOnly(readOnlyReason(it, false)); publishChat() }
        mutableState.value = ProofState(stage = ProofStage.LOADING, mode = state.value.mode, configuration = conversation.configuration, modeRevision = state.value.modeRevision)
        launchOperation {
            try {
                if (conversationStore != null && localConversationIdentity != null) {
                    val access = accounts.value
                    val localOwner = conversationStore.owner(localConversationIdentity.invoke(access))
                    if (run != epoch || accounts.value != access) return@launchOperation
                    resolveHistory(HistoryScope(localOwner, access.mode), run)
                }
                val catalog = session.catalog()
                if (run != epoch) return@launchOperation
                val saved = selectedModel(catalog.credential)
                if (run != epoch) return@launchOperation
                session.validate(catalog)
                if (run != epoch || !compatible(catalog)) return@launchOperation
                prepared = catalog
                val restored = catalog.models.firstOrNull { it.slug == saved }?.slug ?: catalog.models.first().slug
                val owner = conversationStore?.owner(conversationIdentity(catalog.credential))
                if (run != epoch || !compatible(catalog)) return@launchOperation
                val verifiedScope = owner?.let { HistoryScope(it, catalog.credential.mode) }
                if (historyScope != null && historyScope != verifiedScope) {
                    clearChat()
                    mutableHistory.value = ConversationHistory()
                }
                catalogScope = verifiedScope
                if (verifiedScope != null) resolveHistory(verifiedScope, run)
                if (run != epoch || !compatible(catalog)) return@launchOperation
                if (writer == null && priorModel != null && priorModel != restored) clearChat()
                writer?.entry?.let {
                    conversation.readOnly(readOnlyReason(it, canContinue(it, catalog, restored)))
                    publishChat()
                }
                mutableFavoriteScope.value = verifiedScope
                mutableState.value = ProofState(ProofStage.READY, catalog.models,
                    restored, mode = catalog.credential.mode, modeRevision = catalog.credential.modeRevision, configuration = conversation.configuration,
                    thinkingNotice = if (priorModel != null && priorModel != restored && priorConfiguration.controls.isNotEmpty())
                        "Thinking level reset to Default for this model." else thinkingValidationNotice(catalog, restored))
            } catch (cancelled: CancellationException) { cancelled(run); throw cancelled
            } catch (failure: Exception) { failed(run, failure, catalog = true) }
        }
    }
    fun test() {
        if (routeSwitching.value || operation?.isActive == true) return
        val catalog = prepared?.takeIf(::compatible) ?: return
        val selected = state.value.selectedSlug?.takeIf { slug -> catalog.models.any { it.slug == slug } } ?: return
        val run = ++epoch
        mutableState.value = state.value.copy(stage = ProofStage.LOADING, output = "", completedObserved = false, attemptId = run, problem = null, protocolDetail = null, httpStatus = null, errorCode = null, requestId = null, errorShape = null)
        launchOperation {
            try {
                val result = session.test(catalog, selected, onCatalog = { fresh ->
                    if (run == epoch) {
                        prepared = fresh
                        mutableState.value = state.value.copy(models = fresh.models)
                    }
                }, onProgress = { result ->
                    if (run == epoch) mutableState.update { it.copy(stage = ProofStage.STREAMING,
                        output = result.output, completedObserved = result.completed) }
                })
                if (run == epoch) mutableState.update { it.copy(
                    stage = if (result.proofPassed) ProofStage.SUCCEEDED else ProofStage.OUTPUT_MISMATCH,
                    output = result.output, completedObserved = result.completed,
                ) }
            } catch (cancelled: CancellationException) { cancelled(run); throw cancelled
            } catch (failure: Exception) { failed(run, failure) }
        }
    }
    internal fun stop(expectedEpoch: Long) {
        if (expectedEpoch == epoch) stop()
    }

    fun stop() {
        if (completionOwner == epoch) return
        nativeDispatch?.takeIf { chat.value.busy }?.let {
            it.stop()
            if (it.handedOff && !conversation.state.busy) conversation.beginNative()
        }
        val wasChatBusy = conversation.state.busy
        val wasPreparing = !wasChatBusy && chat.value.busy
        if (!wasChatBusy && !wasPreparing && !state.value.busy) return
        cancelOperation()
        if (wasChatBusy && observedAccess.route == InferenceRoute.ANTHROPIC_API_KEY) {
            val target = nativeTarget.value
            if (target != null && nativeCurrent(target)) {
                releaseNativePhotos()
                conversation.incompleteNative(AnthropicProblem.CANCELLED.guidance(), cancelled = true)
                publishChat()
            } else clearChat()
            return
        }
        if (wasChatBusy) { conversation.fail(null, cancelled = true); publishChat() }
        if (wasChatBusy && accounts.value.route != InferenceRoute.OPENROUTER_API_KEY) persistTerminal()
        if (wasPreparing) {
            reviewedPhotos.value = null
            mutableChat.value = conversation.state.copy(stage = ChatStage.CANCELLED, openRouter = chat.value.openRouter)
        }
        if (state.value.busy) mutableState.value = state.value.copy(stage = ProofStage.CANCELLED)
    }
    // Input results are accepted only for the context that launched the platform composer.
    fun inputToken(): Long? = inputRevision.takeIf { !cleared && !routeSwitching.value &&
        routeMatches(accounts.value) &&
        (accounts.value.route != InferenceRoute.ANTHROPIC_API_KEY || nativeTarget.value?.let(::nativeCurrent) == true) &&
        (accounts.value.route != InferenceRoute.OPENROUTER_API_KEY || openRouterTextRoute?.inferenceAccepted == true) &&
        accounts.value == observedAccess && !state.value.busy && !chat.value.busy && chat.value.readOnlyReason == null }
    fun draft(text: String, token: Long = inputRevision) {
        if (inputToken() != token) return
        if (contextModel == null) contextModel = state.value.selectedSlug
        if (text != conversation.state.draft) reviewedPhotos.value = null
        conversation.draft(text); publishChat()
    }
    // Presets only change ordinary draft text. They never dispatch or alter replay/model/route.
    fun applyPreset(text: String, replace: Boolean, expectedDraft: String, token: Long): Boolean {
        if (inputToken() != token || chat.value.draft != expectedDraft) return false
        val result = if (replace || expectedDraft.isEmpty()) text else expectedDraft + "\n\n" + text
        if (result.length > ChatConversation.MAX_PROMPT_CHARS) return false
        draft(result, token)
        inputRevision++ // Invalidate a late platform result which could overwrite this insertion.
        return true
    }
    fun inputResult(text: String, token: Long) {
        val access = accounts.value
        val retainDraft = sameContextWithRouteStorageError(access)
        if (cleared || token != inputRevision || (access != observedAccess && !retainDraft)) return
        if (routeSwitching.value) {
            if (deferredPlatformInput == null) deferredPlatformInput = text to token
            return
        }
        if (retainDraft) {
            // A previously launched keyboard may still deliver text while dispatch is blocked.
            conversation.draft(text)
            publishChat()
        } else {
            draft(text, token)
        }
        inputRevision++ // Consume once even if an external result is delivered again.
    }

    private fun sameContextWithRouteStorageError(access: InferenceAccessState): Boolean {
        val route = routes?.state?.value ?: return false
        return route.storageError && route.selection == RouteSelection(observedAccess.route ?: return false, observedAccess.modeRevision) &&
            access.copy(usable = observedAccess.usable, problem = observedAccess.problem) == observedAccess
    }
    internal fun canPickPhotos() = accounts.value.route != InferenceRoute.ANTHROPIC_API_KEY ||
        nativeTarget.value?.let { nativeCurrent(it) && it.model.supportsImages } == true

    internal fun applyPhotos(store: ImageFileStore, original: List<String>, records: List<LibraryImage>): Boolean {
        if (!canPickPhotos() || inputToken() == null || !store.images.value.containsAll(records)) return false
        val ids = records.map { it.id }
        if (!imageSelection.replace(original, ids, store.images.value.map { it.id }.toSet())) return false
        if (accounts.value.route == InferenceRoute.ANTHROPIC_API_KEY) {
            setNativePhotos(store, records)
            inputRevision++
        }
        return true
    }

    private fun setNativePhotos(store: ImageFileStore, records: List<LibraryImage>) {
        reviewedPhotos.value = null
        mutablePhotos.value = if (records.isEmpty()) null else NativePhotos(store, records)
        publishChat()
    }

    private fun releaseNativePhotos() {
        reviewedPhotos.value = null
        mutablePhotos.value = null
        imageSelection.clear()
    }

    /** Review actions never touch files, completed chat, model, billing or inference. */
    fun removeDraftImage(id: String) = removeDraftImage(id, nativePhotos.value)

    internal fun removeDraftImage(id: String, rendered: NativePhotos?) {
        if (rendered !== nativePhotos.value) return
        if (inputToken() == null) return
        val previous = imageSelection.selected.value
        if (id !in previous) return
        if (imageSelection.replace(previous, previous - id, previous.toSet())) {
            inputRevision++
            nativePhotos.value?.let { setNativePhotos(it.store, it.records.filterNot { record -> record.id == id }) }
        }
    }
    fun discardDraft() {
        if (inputToken() == null) return
        conversation.draft("")
        releaseNativePhotos()
        inputRevision++
        publishChat()
    }
    fun newChat() {
        if (routeSwitching.value) return
        restoreOnStartup = false
        mutableHistory.value = history.value.copy(loading = false, error = null)
        cancelOperation()
        clearChat()
        if (state.value.busy) mutableState.value = state.value.copy(stage = ProofStage.CANCELLED)
    }
    private fun canContinue(entry: ConversationEntry, catalog: PreparedCatalog?, model: String?) =
        catalog != null && compatible(catalog) && model != null && catalog.models.any { it.slug == model } &&
            entry.replayAvailable && catalogScope?.canContinue(entry.key, model) == true

    private fun canContinueOpenRouter(entry: ConversationEntry, target: OpenRouterTarget?): Boolean =
        target != null && openRouterTextRoute?.inferenceAccepted == true &&
            historyScope?.canContinue(entry.key, target.model.id) == true && entry.replayAvailable &&
            entry.openRouterBinding == OpenRouterReplayBinding(target.candidate.provider.slug)

    private fun readOnlyReason(entry: ConversationEntry, canContinue: Boolean): String? = when {
        canContinue -> null
        !entry.replayAvailable || !entry.key.supportsReplay -> "Read-only chat. Its saved replay is unavailable."
        entry.route == OpenRouterReplayCodec.route ->
            "Read-only chat. Select its original model and provider, then reopen it to continue."
        else -> "Read-only chat. Select its original model and reopen it to continue."
    }

    private fun restoreEntry(entry: ConversationEntry, catalog: PreparedCatalog?, model: String?) {
        val mayContinue = if (entry.route == OpenRouterReplayCodec.route)
            canContinueOpenRouter(entry, openRouterTextRoute?.availableTarget())
        else canContinue(entry, catalog, model)
        conversation.restore(entry.snapshot, readOnlyReason(entry, mayContinue), entry.replayAvailable)
        publishChat()
    }

    private suspend fun resolveHistory(scope: HistoryScope, run: Long) {
        val store = conversationStore ?: return
        writer?.awaitIdle()
        val entries = store.list(scope).filter { scope.canView(it.key) }
        if (run != epoch || accounts.value != observedAccess || !routeMatches(accounts.value) ||
            !historyOwnerCurrent(scope)
        ) return
        historyScope = scope
        val session = history.value.session?.takeIf { it.scope == scope } ?: HistorySession(scope)
        mutableHistory.value = ConversationHistory(entries, session = session)
        if (restoreOnStartup) {
            restoreOnStartup = false
            val latest = try { entries.firstOrNull()?.let { store.load(it.key) } }
            catch (failure: ConversationStorageException) {
                if (run == epoch) mutableHistory.value = history.value.copy(error = "Saved chat could not be opened.")
                null
            }
            if (run != epoch || historyScope != scope || accounts.value != observedAccess ||
                !routeMatches(accounts.value) || !historyOwnerCurrent(scope)
            ) return
            if (latest != null) {
                mutableSentImageScope.value++
                writer = ConversationWriter(store, latest)
                restoreEntry(latest, null, null)
                mutableState.value = state.value.copy(configuration = conversation.configuration)
            }
        }
    }
    internal fun currentHistorySession(): HistorySession? {
        val access = accounts.value
        if (cleared || routeSwitching.value || access != observedAccess || !routeMatches(access)) return null
        return history.value.session?.takeIf {
            it.scope == historyScope && it.scope.route == access.route && historyOwnerCurrent(it.scope)
        }
    }

    fun refreshHistory() {
        if (!routeMatches(accounts.value) || accounts.value != observedAccess) return
        if (routeSwitching.value || chat.value.busy || operation?.isActive == true) {
            mutableHistory.value = history.value.copy(error = "Finish or stop the current operation first."); return
        }
        val scope = historyScope?.takeIf(::historyOwnerCurrent)
        if (scope == null) {
            if (conversationStore == null) return
            val access = accounts.value.takeIf { it.route == InferenceRoute.OPENROUTER_API_KEY } ?: return
            val key = openRouterTextRoute?.keyState?.value ?: return
            val generation = key.generation?.takeIf { key.configured && !key.storageError } ?: return
            mutableHistory.value = ConversationHistory(loading = true)
            launchOperation { loadOpenRouterHistory(access, generation) }
            return
        }
        val run = epoch
        mutableHistory.value = history.value.copy(loading = true, error = null)
        launchOperation {
            try { resolveHistory(scope, run) }
            catch (_: Exception) { if (run == epoch) mutableHistory.value = history.value.copy(loading = false, error = "Chats could not be loaded. Saved data has not been reset.") }
        }
    }
    private fun historyOwnerCurrent(scope: HistoryScope): Boolean =
        scope.route != InferenceRoute.OPENROUTER_API_KEY || openRouterTextRoute?.keyState?.value?.let {
            it.configured && !it.storageError && it.generation == openRouterHistoryGeneration
        } == true

    private fun visibleKey(id: String, scope: HistoryScope): ConversationKey? =
        (writer?.entry?.key?.takeIf { it.id == id }
            ?: history.value.entries.firstOrNull { it.id == id }?.key)?.takeIf(scope::canView)

    fun openChat(id: String, onOpened: () -> Unit = {}) {
        if (!routeMatches(accounts.value) || accounts.value != observedAccess) return
        if (routeSwitching.value || chat.value.busy || operation?.isActive == true || cleared) return
        val store = conversationStore ?: return
        val scope = historyScope?.takeIf(::historyOwnerCurrent) ?: return
        val key = visibleKey(id, scope) ?: return
        val run = ++epoch
        inputRevision++; restoreOnStartup = false
        mutableHistory.value = history.value.copy(loading = true, error = null)
        launchOperation {
            try {
                writer?.awaitIdle()
                val entry = store.load(key) ?: throw ConversationStorageException()
                if (run != epoch || historyScope != scope || accounts.value != observedAccess ||
                    !routeMatches(accounts.value) || !historyOwnerCurrent(scope)
                ) return@launchOperation
                imageSelection.clear()
                mutableSentImageScope.value++
                val current = prepared?.takeIf(::compatible)
                writer = ConversationWriter(store, entry); contextModel = entry.model
                restoreEntry(entry, current, state.value.selectedSlug)
                mutableState.value = state.value.copy(configuration = conversation.configuration,
                    thinkingNotice = current?.let { thinkingValidationNotice(it, entry.model) })
                mutableHistory.value = history.value.copy(loading = false, error = null)
                onOpened()
            } catch (_: Exception) { if (run == epoch) mutableHistory.value = history.value.copy(loading = false, error = "Chat could not be opened. Saved data has not been reset.") }
        }
    }
    fun renameChat(id: String, title: String) = editHistory(id, title)
    fun deleteChat(id: String) = editHistory(id, null)
    private fun editHistory(id: String, title: String?) {
        if (!routeMatches(accounts.value) || accounts.value != observedAccess) return
        if (routeSwitching.value || chat.value.busy || operation?.isActive == true || cleared) return
        val store = conversationStore ?: return
        val scope = historyScope?.takeIf(::historyOwnerCurrent) ?: return
        val key = visibleKey(id, scope) ?: return
        val run = ++epoch
        mutableHistory.value = history.value.copy(loading = true, error = null)
        launchOperation {
            try {
                writer?.awaitIdle()
                val entry = store.load(key) ?: throw ConversationStorageException()
                if (run != epoch || historyScope != scope || accounts.value != observedAccess ||
                    !routeMatches(accounts.value) || !historyOwnerCurrent(scope)
                ) return@launchOperation
                if (title == null) {
                    store.delete(key, entry.revision)
                    if (run == epoch && writer?.entry?.key == key) { clearChat(); restoreOnStartup = false }
                    conversationImages?.delete(store, key)
                    if (scope.route.openAiMode != null) generatedImages?.delete(store, key)
                } else {
                    require(title.isNotBlank() && title.length <= 120)
                    store.rename(key, entry.revision, title)
                    if (run == epoch && writer?.entry?.key == key) writer = ConversationWriter(store, checkNotNull(store.load(key)))
                }
                if (run == epoch) resolveHistory(scope, run)
            } catch (_: Exception) { if (run == epoch) mutableHistory.value = history.value.copy(loading = false,
                error = if (title == null) "Chat could not be deleted. Saved data has not been reset."
                    else "Name could not be saved. Use a non-empty name up to 120 characters, or try again.") }
        }
    }
    fun send(onStarted: () -> Unit = {}) {
        when (accounts.value.route) {
            InferenceRoute.ANTHROPIC_API_KEY -> nativeTarget.value?.let { sendNative(it, chat.value, approvedPhotos.value, onStarted) }
            InferenceRoute.OPENROUTER_API_KEY -> sendOpenRouter(onStarted)
            else -> send(false, onStarted)
        }
    }

    private fun nativeCurrent(target: AnthropicTarget): Boolean {
        val access = accounts.value
        return nativeTarget.value === target && access.route == InferenceRoute.ANTHROPIC_API_KEY &&
            access.modeRevision == target.route.revision && access.problem == null &&
            anthropicRoute?.current(target, routes?.state?.value?.availableSelection) == true
    }

    internal fun acceptNativeBilling(target: AnthropicTarget, policy: Int,
        reviewed: ChatState = chat.value, photos: NativePhotos? = null): Boolean {
        if (cleared || routeSwitching.value || !nativeCurrent(target)) return false
        if (policy != ANTHROPIC_BILLING_POLICY) {
            consent.value = null
            reviewedPhotos.value = null
            if (chat.value.busy) stop()
            return false
        }
        if (reviewed !== chat.value || reviewed.busy || photos !== nativePhotos.value ||
            photos?.ids.orEmpty() != imageSelection.selected.value ||
            photos != null && (!target.model.supportsImages || !photos.available() || !reviewed.canSend)) return false
        reviewedPhotos.value = photos
        consent.value = target
        return true
    }

    internal fun sendNative(target: AnthropicTarget, reviewed: ChatState,
        photos: NativePhotos? = null, onStarted: () -> Unit) {
        val repository = routes ?: return
        if (cleared || routeSwitching.value || operation?.isActive == true || state.value.busy ||
            !nativeCurrent(target) || consent.value !== target || accounts.value != observedAccess ||
            reviewed !== chat.value || !reviewed.canSend || reviewed.messages.isNotEmpty() ||
            writer != null || historyScope != null || prepared != null || conversation.configuration != InferenceConfiguration()
        ) return
        val ids = imageSelection.selected.value
        if (photos !== approvedPhotos.value) return
        if (photos !== nativePhotos.value || photos?.ids.orEmpty() != ids ||
            photos != null && (!target.model.supportsImages || !photos.available())) {
            mutableChat.value = reviewed.copy(nativeNotice = "Review the current photos again. Remove photos to send text only.")
            return
        }
        val run = ++epoch
        fun current() = epoch == run && consent.value === target && nativeCurrent(target) &&
            photos === approvedPhotos.value && ids === imageSelection.selected.value &&
            ids == photos?.ids.orEmpty() && (photos == null || target.model.supportsImages)
        inputRevision++
        val dispatch = NativeDispatch()
        nativeDispatch = dispatch
        fun beginIfSent(): Boolean {
            if (!dispatch.handedOff) return false
            if (!conversation.state.busy) conversation.beginNative()
            return true
        }
        mutableChat.value = reviewed.copy(stage = ChatStage.STARTING, nativeNotice = null)
        launchOperation {
            try {
                session.anthropicTurn(repository, target, reviewed.draft, photos, dispatch, ::current,
                    prepared = onStarted, preview = { delta ->
                    check(beginIfSent())
                    conversation.progress(conversation.state.partial + delta)
                    publishChat()
                }) { result, replay ->
                    nativeDispatch = null
                    if (!beginIfSent()) {
                        reviewedPhotos.value = null
                        val problem = (result as AnthropicResult.Incomplete).problem
                        val hint = if (problem == AnthropicProblem.CHECK_REQUEST) "Review the draft and photos again."
                            else problem.guidance()
                        mutableChat.value = conversation.state.copy(nativeNotice = "Not sent. $hint")
                        return@anthropicTurn
                    }
                    releaseNativePhotos()
                    when (result) {
                        is AnthropicResult.Completed -> {
                            conversation.finishNative(result, replay != null)
                            nativeReplay = replay
                        }
                        is AnthropicResult.Incomplete -> {
                            val notice = when (result.problem) {
                                AnthropicProblem.CHECK_CONNECTION, AnthropicProblem.INTERRUPTED ->
                                    "Reply interrupted. Charges may still apply. Check the watch connection."
                                else -> result.problem.guidance()
                            }
                            conversation.incompleteNative(notice, result.partialText, result.problem == AnthropicProblem.CANCELLED)
                        }
                    }
                    publishChat()
                }
            } catch (failure: Exception) {
                if (run == epoch && chat.value.busy) {
                    if (!nativeCurrent(target)) clearChat()
                    else if (!beginIfSent()) {
                        reviewedPhotos.value = null
                        mutableChat.value = conversation.state.copy(nativeNotice = when {
                            failure is SecureStorageException -> AnthropicProblem.CHECK_STORAGE.guidance()
                            failure is CancellationException -> "Preparation stopped. Review before sending."
                            else -> "Not sent. Check the draft and photos. The full request must fit 4 MiB."
                        })
                    } else {
                        releaseNativePhotos()
                        val problem = when (failure) {
                            is CancellationException -> AnthropicProblem.CANCELLED
                            is SecureStorageException -> AnthropicProblem.CHECK_STORAGE
                            is IllegalArgumentException -> AnthropicProblem.CHECK_REQUEST
                            else -> AnthropicProblem.PROVIDER_ERROR
                        }
                        conversation.incompleteNative(problem.guidance(), cancelled = failure is CancellationException)
                        publishChat()
                    }
                }
                if (failure is CancellationException) throw failure
            } finally {
                if (nativeDispatch === dispatch) nativeDispatch = null
            }
        }
    }

    private fun sendOpenRouter(onStarted: () -> Unit) {
        val route = openRouterTextRoute ?: return
        val target = route.availableTarget() ?: run {
            mutableChat.value = conversation.state.copy(problem = ApiProblem.NO_MODELS, openRouter = true)
            return
        }
        val access = accounts.value
        if (!route.canDispatch(target) || routeSwitching.value ||
            operation?.isActive == true || !routeMatches(access) || access != observedAccess ||
            target.keyGeneration != openRouterHistoryGeneration
        ) return
        val selectedImages = imageSelection.selected.value.toList()
        val draft = conversation.state.draft
        if (selectedImages.isNotEmpty() && draft.isBlank()) {
            mutableChat.value = conversation.state.copy(problem = ApiProblem.IMAGE_TEXT_REQUIRED, openRouter = true)
            return
        }
        if (!conversation.state.canSend) return
        val store = conversationStore ?: return
        val scope = historyScope?.takeIf { it.route == InferenceRoute.OPENROUTER_API_KEY } ?: return
        val binding = OpenRouterReplayBinding(target.candidate.provider.slug)
        val current = writer
        if (current != null && !canContinueOpenRouter(current.entry, target)) {
            conversation.readOnly(readOnlyReason(current.entry, false))
            publishChat()
            return
        }
        if (conversation.configuration.controls.isNotEmpty()) {
            mutableChat.value = conversation.state.copy(problem = ApiProblem.THINKING_UNSUPPORTED, openRouter = true)
            return
        }
        val canonical = conversation.preview(selectedImages)
        val hasImages = ImageInput.hasImages(canonical)
        val textRequest = try {
            if (hasImages) null else prepareOpenRouterText(target, canonical)
        } catch (failure: ApiFailure) {
            mutableChat.value = conversation.state.copy(problem = failure.problem, openRouter = true)
            return
        }
        val activeWriter = current ?: ConversationWriter(store, ConversationEntry(
            owner = scope.owner, route = scope.route.name, model = target.model.id,
            title = draft.take(120).ifBlank { "Chat" }, updated = System.currentTimeMillis(),
            snapshot = conversation.snapshot(), provider = OpenRouterReplayCodec.PROVIDER,
            replayFormat = OpenRouterReplayCodec.FORMAT, openRouterBinding = binding,
        ))
        val token = inputRevision
        val run = ++epoch
        var began = false
        fun beginValidated(): Boolean {
            if (conversation.begin(selectedImages) == null) { publishChat(); return false }
            began = true
            contextModel = target.model.id
            imageSelection.clear()
            inputRevision++
            publishChat()
            onStarted()
            return true
        }
        inFlightOpenRouter = run to target
        mutableChat.value = conversation.state.copy(stage = ChatStage.STARTING, problem = null, openRouter = true)

        launchOperation {
            try {
                if (run != epoch) return@launchOperation
                val lease = route.lease(target)
                suspend fun transmit(request: PreparedOpenRouterText, archiveToken: String? = null) {
                    if (run != epoch) return
                    val result = session.openRouterText(route, request, lease, onDispatch = {
                        withContext(Dispatchers.Main.immediate) {
                            if (run != epoch) throw CancellationException()
                            if (!route.canDispatch(target) || !historyOwnerCurrent(scope))
                                throw ApiFailure(ApiProblem.STALE_ACCOUNT, requestNotSent = true)
                            if (inputRevision != token || conversation.state.draft != draft ||
                                imageSelection.selected.value != selectedImages || !beginValidated()) {
                                throw CancellationException()
                            }
                        }
                    }) { text ->
                        withContext(Dispatchers.Main.immediate) {
                            if (run == epoch && route.isCurrent(target)) {
                                conversation.progress(text)
                                publishChat()
                            }
                        }
                    }
                    route.requireCurrent(target, lease)
                    currentCoroutineContext().ensureActive()
                    if (run != epoch) return
                    if (!route.isCurrent(target)) throw ApiFailure(ApiProblem.STALE_ACCOUNT)
                    commitCompleted(run, result, activeWriter, completedOnly = true, sentArchiveToken = archiveToken)
                    if (run == epoch) {
                        writer = activeWriter
                        val entry = activeWriter.entry.summary()
                        mutableHistory.value = history.value.copy(loading = false, error = null,
                            entries = listOf(entry) + history.value.entries.filter { it.id != entry.id },
                        )
                    }
                }
                if (textRequest != null) {
                    transmit(textRequest)
                } else {
                    val images = conversationImages ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE, requestNotSent = true)
                    suspend fun prepareAndTransmit(archiveToken: String?) {
                        val request = prepareOpenRouterImages(route, target, lease, store, activeWriter.entry, images,
                            selectedImages, draft, archiveToken)
                        transmit(request, archiveToken)
                    }
                    if (current == null) images.firstSend(store, activeWriter.entry.id, ::prepareAndTransmit)
                    else prepareAndTransmit(null)
                }
            } catch (cancelled: CancellationException) {
                if (run == epoch) {
                    if (began) { conversation.fail(null, cancelled = true); publishChat() }
                    else mutableChat.value = conversation.state.copy(stage = ChatStage.CANCELLED, openRouter = true)
                }
                throw cancelled
            } catch (failure: Exception) {
                if (run == epoch) {
                    val problem = when (failure) {
                        is ApiFailure -> failure.problem
                        is SecureStorageException -> ApiProblem.STORAGE
                        is ConversationStorageException -> ApiProblem.CHAT_STORAGE
                        else -> ApiProblem.PROTOCOL
                    }
                    diagnostics.failure(problem)
                    if (began) { conversation.fail(problem); publishChat() }
                    else mutableChat.value = conversation.state.copy(problem = problem, openRouter = true)
                }
            } finally {
                if (inFlightOpenRouter?.first == run) inFlightOpenRouter = null
            }
        }
    }
    fun generateImage(onStarted: () -> Unit = {}) = send(true, onStarted)
    private fun ownsAttachment(key: ConversationKey, scope: Long) =
        !cleared && !routeSwitching.value && routeMatches(accounts.value) && scope == sentImageScope.value && accounts.value == observedAccess &&
            writer?.entry?.key == key && historyScope?.let { it.canView(key) && historyOwnerCurrent(it) } == true && key.supportsReplay

    suspend fun generatedContent(reference: GeneratedAttachment): io.github.grassified.wristprompt.images.ImageContent {
        val (key, scope) = withContext(Dispatchers.Main.immediate) {
            val key = writer?.entry?.key ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
            val scope = sentImageScope.value
            if (!ownsAttachment(key, scope) || conversation.state.messages.none { it.generated == reference })
                throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
            key to scope
        }
        val store = conversationStore ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
        val content = (generatedImages ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)).content(store, key, reference)
        withContext(Dispatchers.Main.immediate) {
            if (!ownsAttachment(key, scope)) throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
        }
        return content
    }

    suspend fun sentThumbnail(message: ChatMessage, id: String, scope: Long = sentImageScope.value): ByteArray =
        readSent(message, id, scope) { it.thumbnail }

    internal suspend fun <T> viewSentImage(message: ChatMessage, id: String, scope: Long, decode: (ByteArray) -> T): T =
        readSent(message, id, scope) { decode(it.image) }

    /** Validate the canonical row before archive access and again after decoding. */
    private suspend fun <T> readSent(message: ChatMessage, id: String, scope: Long,
        read: (io.github.grassified.wristprompt.images.ImageContent) -> T): T {
        fun currentKey(): ConversationKey {
            val key = writer?.entry?.key ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
            if (!ownsAttachment(key, scope) || message.role != ChatRole.USER || message.status != ChatMessageStatus.COMPLETED ||
                id !in message.attachments || message !in conversation.state.messages)
                throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
            return key
        }
        val key = withContext(Dispatchers.Main.immediate) { currentKey() }
        val store = conversationStore ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
        val archive = conversationImages ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
        val result = withContext(Dispatchers.Default) { read(archive.sentContent(store, key, message.id, id)) }
        withContext(Dispatchers.Main.immediate) {
            if (currentKey() != key) throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE)
        }
        return result
    }

    private fun send(imageGeneration: Boolean, onStarted: () -> Unit) {
        if (routeSwitching.value || operation?.isActive == true || state.value.busy) return
        val catalog = prepared?.takeIf(::compatible) ?: return
        val selected = state.value.selectedSlug ?: return
        val model = catalog.models.firstOrNull { it.slug == selected } ?: return
        writer?.entry?.let {
            if (!canContinue(it, catalog, selected)) {
                conversation.readOnly(readOnlyReason(it, false)); publishChat()
                return
            }
        }
        contextModel = selected
        val selectedImages = imageSelection.selected.value.toList()
        if (selectedImages.isNotEmpty() && conversation.state.draft.isBlank()) {
            mutableChat.value = conversation.state.copy(problem = ApiProblem.IMAGE_TEXT_REQUIRED); return
        }
        if (!conversation.state.canSend) return
        val configuration = conversation.configuration
        val requests = OpenAiRequestAdapter(model, catalog.credential.mode)
        val generationInput = if (imageGeneration) {
            try {
                val input = conversation.preview(selectedImages)
                requests.encodeImageGeneration(input)
                if (conversationStore == null || generatedImages == null) throw ApiFailure(ApiProblem.CHAT_STORAGE, requestNotSent = true)
                input
            } catch (failure: ApiFailure) { mutableChat.value = conversation.state.copy(problem = failure.problem); return }
        } else null
        try { if (!imageGeneration) requests.validateConfiguration(configuration) }
        catch (_: ApiFailure) {
            mutableState.value = state.value.copy(thinkingNotice = "Thinking level is unsupported. Choose Default or a supported value.")
            mutableChat.value = chat.value.copy(problem = ApiProblem.THINKING_UNSUPPORTED)
            return
        }
        val title = conversation.state.draft.take(120).ifBlank { "Chat" }
        if (conversationStore != null && writer == null) {
            val owner = catalogScope?.owner ?: return
            writer = ConversationWriter(conversationStore, ConversationEntry(owner = owner, route = catalog.credential.mode.name,
                model = selected, title = title, updated = System.currentTimeMillis(), snapshot = conversation.snapshot()))
        }
        val draft = conversation.state.draft
        val token = inputRevision
        val canonical = generationInput ?: conversation.preview(selectedImages)
        val needsImageMaterialization = try {
            !imageGeneration && requests.preflightChat(canonical, configuration)
        } catch (failure: ApiFailure) {
            mutableChat.value = conversation.state.copy(problem = failure.problem); return
        }
        val plainInput = canonical.takeUnless { needsImageMaterialization }
        val run = ++epoch
        val activeWriter = writer
        var began = false
        fun beginValidated(): ConversationSnapshot? {
            if (conversation.begin(selectedImages) == null) { publishChat(); return null }
            began = true
            imageSelection.clear()
            publishChat()
            onStarted()
            inputRevision++
            return conversation.snapshot()
        }
        // Preserve synchronous text-only start/Stop ownership. Images require off-Main preflight.
        val started = if (plainInput != null) beginValidated() ?: return else null
        if (needsImageMaterialization) mutableChat.value = conversation.state.copy(stage = ChatStage.STARTING, problem = null)
        launchOperation {
            try {
                val input = plainInput ?: run {
                    val images = conversationImages ?: throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE, requestNotSent = true)
                    val entry = activeWriter?.entry ?: throw ApiFailure(ApiProblem.CHAT_STORAGE, requestNotSent = true)
                    images.prepare(checkNotNull(conversationStore), entry, selectedImages, canonical)
                }
                val checkpoint = started ?: run {
                    // Bound the full encoded request before consuming the draft or dispatching HTTP.
                    requests.encodeChat(input, configuration)
                    currentCoroutineContext().ensureActive()
                    if (run != epoch || !compatible(catalog) || inputRevision != token || conversation.state.draft != draft ||
                        imageSelection.selected.value != selectedImages) { publishChat(); return@launchOperation }
                    beginValidated() ?: return@launchOperation
                }
                activeWriter?.write(checkpoint)
                currentCoroutineContext().ensureActive()
                if (run != epoch || !compatible(catalog)) return@launchOperation
                val progress: suspend (StreamResult) -> Unit = { progress ->
                    withContext(Dispatchers.Main.immediate) {
                        if (run == epoch) { conversation.progress(progress.output); publishChat() }
                    }
                }
                val result = if (imageGeneration) session.image(catalog, selected, input, progress)
                    else session.chat(catalog, selected, input, configuration, progress)
                val generated = if (imageGeneration) checkNotNull(generatedImages).prepare(checkNotNull(result.generated)) else null
                // Native normalization suspends after the session's terminal lease check.
                // Revalidate that lease before acquiring canonical completion ownership.
                if (generated != null) session.validate(catalog)
                currentCoroutineContext().ensureActive()
                if (!compatible(catalog)) throw ApiFailure(ApiProblem.STALE_ACCOUNT)
                if (run == epoch) commitCompleted(run, result, activeWriter, generated)
            } catch (cancelled: CancellationException) {
                if (run == epoch && began) { conversation.fail(null, cancelled = true); publishChat(); persistTerminal() }
                throw cancelled
            } catch (failure: Exception) {
                if (run == epoch) {
                    val problem = when (failure) {
                        is ApiFailure -> failure.problem
                        is SecureStorageException -> ApiProblem.STORAGE
                        is ConversationStorageException -> ApiProblem.CHAT_STORAGE
                        else -> ApiProblem.PROTOCOL
                    }
                    diagnostics.failure(problem)
                    invalidateModel(problem)
                    if (began) {
                        conversation.fail(problem)
                        publishChat()
                        if (problem != ApiProblem.CHAT_STORAGE) persistTerminal()
                    } else mutableChat.value = conversation.state.copy(problem = problem)
                }
            }
        }
    }
    private suspend fun commitCompleted(
        run: Long, result: StreamResult, activeWriter: ConversationWriter?,
        generated: PreparedGeneratedImage? = null, completedOnly: Boolean = false, sentArchiveToken: String? = null,
    ) {
        // Keep streaming text for in-memory rollback. OpenRouter saves completed display and replay only.
        val beforeCompletion = conversation.snapshot().copy(partial = conversation.state.partial)
        conversation.complete(result, generated?.reference)
        completionOwner = run
        try {
            val completed = conversation.snapshot().let { snapshot ->
                if (completedOnly) snapshot.copy(messages = snapshot.messages.filter { it.status == "COMPLETED" })
                else snapshot
            }
            if (generated == null) activeWriter?.write(completed, sentArchiveToken)
            else withContext(NonCancellable) {
                checkNotNull(generatedImages).commit(checkNotNull(conversationStore), checkNotNull(activeWriter).entry, generated) {
                    activeWriter.write(completed)
                }
            }
        } catch (failure: Exception) {
            if (run == epoch) {
                conversation.restore(beforeCompletion)
                conversation.fail(ApiProblem.CHAT_STORAGE)
                publishChat()
            }
            throw failure
        } finally {
            if (completionOwner == run) completionOwner = null
        }
        if (run == epoch) publishChat()
    }

    // The StateFlow may change before its collector runs. Never dispatch against that old snapshot.
    private fun compatible(catalog: PreparedCatalog): Boolean = accounts.value.let { access ->
        access.usable && (routes == null || access.route == InferenceRoute.openAi(access.mode)) &&
            routeMatches(access) && access.client == catalog.credential.clientId &&
            access.generation == catalog.credential.generation && access.mode == catalog.credential.mode &&
            access.modeRevision == catalog.credential.modeRevision
    }
    private fun routeMatches(access: InferenceAccessState): Boolean =
        routes == null || access.route?.let { routes.state.value.availableSelection == RouteSelection(it, access.modeRevision) } == true

    private fun cancelled(run: Long) {
        if (run == epoch && state.value.busy) mutableState.value = state.value.copy(stage = ProofStage.CANCELLED)
    }
    private fun invalidateModel(problem: ApiProblem) {
        if (problem in setOf(ApiProblem.NO_MODELS, ApiProblem.STALE_ACCOUNT, ApiProblem.REAUTHORIZE,
                ApiProblem.REAUTHORIZING, ApiProblem.API_KEY_MISSING, ApiProblem.STORAGE)) {
            if (problem != ApiProblem.NO_MODELS) clearChat()
            else writer?.entry?.let { conversation.readOnly(readOnlyReason(it, false)); publishChat() }
            prepared = null
            catalogScope = null
            mutableFavoriteScope.value = null
            mutableState.value = ProofState(stage = ProofStage.FAILED, problem = problem, mode = state.value.mode, modeRevision = state.value.modeRevision)
        }
    }
    private fun publishChat() {
        mutableChat.value = conversation.state.copy(openRouter = observedAccess.route == InferenceRoute.OPENROUTER_API_KEY)
    }
    private fun clearChat() {
        nativeReplay = null
        mutableSentImageScope.value++
        releaseNativePhotos()
        inputRevision++; contextModel = null; writer = null; conversation.reset()
        mutableState.value = state.value.copy(configuration = conversation.configuration, thinkingNotice = null, thinkingSaving = false)
        publishChat()
    }
    private fun persistTerminal() {
        val activeWriter = writer ?: return
        val snapshot = conversation.snapshot()
        val run = epoch
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { activeWriter.write(snapshot) }
            catch (_: Exception) { if (run == epoch) mutableChat.value = mutableChat.value.copy(problem = ApiProblem.CHAT_STORAGE) }
        }
    }
    override fun onCleared() {
        // Final owner destruction is distinct from stopping UI observation or recreation.
        // Invalidate callbacks synchronously, before cancelled IO children finish unwinding.
        cleared = true
        consent.value = null
        mutableNative.value = null
        cancelOperation()
        if (observedAccess.route == InferenceRoute.ANTHROPIC_API_KEY) {
            clearChat()
            return
        }
        inputRevision++
        if (conversation.state.busy) {
            conversation.fail(null, cancelled = true)
            publishChat()
            if (accounts.value.route != InferenceRoute.OPENROUTER_API_KEY) persistTerminal()
        }
        else if (chat.value.busy) mutableChat.value = conversation.state.copy(stage = ChatStage.CANCELLED)
        if (state.value.busy) mutableState.value = state.value.copy(stage = ProofStage.CANCELLED)
    }
    // Future phone-browser hook; never substitute an API-key billing path.
    fun manageUsage() { mutableState.update { it.copy(usageHint = true) } }
    // Publish ownership before executing a Main.immediate coroutine that may finish/re-enter synchronously.
    private fun launchOperation(block: suspend () -> Unit) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { block() }
        operation = job
        job.start()
    }
    private fun cancelOperation() {
        nativeDispatch?.stop()
        nativeDispatch = null
        epoch++
        inFlightOpenRouter = null
        operation?.cancel()
        operation = null
    }
    private fun failed(run: Long, failure: Exception, catalog: Boolean = false) {
        if (run != epoch) return
        val problem = when (failure) {
            is ApiFailure -> failure.problem
            is SecureStorageException -> ApiProblem.STORAGE
            is ConversationStorageException -> ApiProblem.CHAT_STORAGE
            else -> ApiProblem.PROTOCOL
        }
        invalidateModel(problem)
        diagnostics.failure(problem, catalog)
        mutableState.update { it.copy(stage = ProofStage.FAILED, problem = problem,
            protocolDetail = (failure as? ApiFailure)?.protocolDetail
                ?: ProtocolDetail.CLIENT_RESPONSE.takeIf { problem == ApiProblem.PROTOCOL },
            httpStatus = (failure as? ApiFailure)?.status?.takeIf { status -> status in 100..599 },
            errorCode = (failure as? ApiFailure)?.code, requestId = (failure as? ApiFailure)?.requestId,
            errorShape = (failure as? ApiFailure)?.shape) }
    }
}

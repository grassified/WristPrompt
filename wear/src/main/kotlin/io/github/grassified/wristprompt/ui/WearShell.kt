package io.github.grassified.wristprompt.ui

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.wear.compose.material3.*
import io.github.grassified.wristprompt.R
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.WatchAuthViewModel
import io.github.grassified.wristprompt.bridge.WatchAuthState
import io.github.grassified.wristprompt.openai.*
import io.github.grassified.wristprompt.openrouter.OPENROUTER_ACTIVATION_POLICY_VERSION
import io.github.grassified.wristprompt.anthropic.AnthropicPicker
import io.github.grassified.wristprompt.anthropic.AnthropicTarget
import io.github.grassified.wristprompt.anthropic.supportsImages
import io.github.grassified.wristprompt.anthropic.ANTHROPIC_BILLING_POLICY
import io.github.grassified.wristprompt.anthropicModels
import io.github.grassified.wristprompt.openrouter.OpenRouterCatalogViewModel
import io.github.grassified.wristprompt.openrouter.OpenRouterPublicCatalog
import io.github.grassified.wristprompt.openrouter.OpenRouterMetadata
import io.github.grassified.wristprompt.openrouter.OpenRouterTarget

@Composable
internal fun WearShell(auth: WatchAuthViewModel, settings: ApiKeySettingsViewModel, proof: InferenceViewModel) {
    val accounts by auth.accounts.collectAsStateWithLifecycle()
    val bridge by auth.state.collectAsStateWithLifecycle()
    val key by settings.state.collectAsStateWithLifecycle()
    val setup by settings.setup.collectAsStateWithLifecycle()
    val changing by settings.busy.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val presets: io.github.grassified.wristprompt.presets.WatchPresetsViewModel = viewModel(factory = viewModelFactory {
        initializer {
            val app = context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication
            io.github.grassified.wristprompt.presets.WatchPresetsViewModel(app.presets, app.presetSync::refresh)
        }
    })
    val photos: io.github.grassified.wristprompt.images.WatchImagesViewModel = viewModel(factory = viewModelFactory {
        initializer {
            val app = context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication
            io.github.grassified.wristprompt.images.WatchImagesViewModel(app.images, app.imageSync::refresh)
        }
    })
    val openRouter: OpenRouterKeySettingsViewModel = viewModel(factory = viewModelFactory {
        initializer {
            val app = context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication
            OpenRouterKeySettingsViewModel(app.openRouterKeys, app.openRouterSetup)
        }
    })
    val anthropic: AnthropicKeySettingsViewModel = viewModel(factory = viewModelFactory {
        initializer {
            val app = context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication
            AnthropicKeySettingsViewModel(app.anthropicKeys, app.anthropicSetup)
        }
    })
    val nativePicker: AnthropicPicker = viewModel(factory = viewModelFactory {
        initializer {
            val app = context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication
            AnthropicPicker(app.anthropicKeys, app.anthropicModels,
                app.routes.anthropic?.catalog, app.routes)
        }
    })
    val catalog: OpenRouterCatalogViewModel = viewModel(factory = viewModelFactory {
        initializer {
            val app = context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication
            OpenRouterCatalogViewModel(app.routes.state, app.openRouterKeys.state, OpenRouterPublicCatalog(),
                textRoute = app.openRouterText, providerDiscovery = OpenRouterMetadata(),
                diagnostics = proof.diagnostics)
        }
    })
    WearShellContent(accounts, bridge, key, setup, changing, proof,
        ConnectionActions(auth::start, auth::select, auth::signOut, auth::confirmPlanNotice,
            settings::request, settings::remove), presets = presets, photos = photos, openRouter = openRouter,
        nativePicker = nativePicker, anthropic = anthropic, openRouterCatalog = catalog, modelFavorites = (context.applicationContext as io.github.grassified.wristprompt.WristPromptApplication).modelFavorites)
}

internal data class ConnectionActions(
    val start: () -> Unit, val select: (String?) -> Unit, val signOut: () -> Unit,
    val confirm: () -> Unit,
    val request: () -> Unit, val remove: () -> Unit,
)

@Composable
internal fun WearShellContent(
    accounts: WatchAccountState, bridge: WatchAuthState, key: ApiKeyState,
    setup: KeySetupStatus, changing: Boolean, proof: InferenceViewModel,
    actions: ConnectionActions, initialSurface: Surface = Surface.CHAT,
    supplementalGuidance: String? = null, presentationMetrics: PresentationMetrics? = null,
    presets: io.github.grassified.wristprompt.presets.WatchPresetsViewModel? = null,
    photos: io.github.grassified.wristprompt.images.WatchImagesViewModel? = null,
    openRouter: OpenRouterKeySettingsViewModel? = null,
    openRouterCatalog: OpenRouterCatalogViewModel? = null,
    anthropic: AnthropicKeySettingsViewModel? = null,
    nativePicker: AnthropicPicker? = null,
    modelFavorites: io.github.grassified.wristprompt.storage.ModelFavorites? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val appVersion = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
    val diagnostics = proof.diagnostics
    LaunchedEffect(bridge, accounts.failed, accounts.expired, accounts.reauthorizationRequired, accounts.signedOut) {
        diagnostics.observeConnection(bridge, accounts.failed, accounts.expired,
            accounts.reauthorizationRequired, accounts.signedOut)
    }
    val nativeState by proof.state.collectAsStateWithLifecycle()
    // Only the low-frequency busy boundary belongs to the shell. Transcript text is read in ChatScreen.
    val busySource = remember(proof) { proof.chat.map { it.busy }.distinctUntilChanged() to proof.chat.value.busy }
    val chatBusy by busySource.first.collectAsStateWithLifecycle(initialValue = busySource.second)
    val navigation: ShellNavigationViewModel = viewModel(factory = viewModelFactory {
        initializer { ShellNavigationViewModel(initialSurface) }
    })
    val surface by navigation.surface
    var reviewing by remember(surface) { mutableStateOf(false) }
    val events by diagnostics.events.collectAsStateWithLifecycle()
    val favorites = androidx.compose.runtime.key(surface) { rememberFavoritePicker(proof, modelFavorites) }
    val composer = remember(proof) { ComposerInteraction(proof) }
    // Marker stays in the retained owner; a fresh process has neither marker nor token.
    var inputPending by navigation.inputPending
    val interruptedInput = inputPending && !composer.pending
    DisposableEffect(composer) { onDispose { composer.discard() } }
    var inputUnavailable by remember { mutableStateOf(false) }
    val input = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = if (result.resultCode == Activity.RESULT_OK)
            result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(CHAT_INPUT_KEY)?.toString() else null
        // A recreated composition deliberately has no pending interaction to consume.
        if (composer.pending) { composer.result(text); inputPending = false }
    }
    val write: () -> Unit = {
        if (composer.begin()) {
            inputPending = true
            inputUnavailable = false
            try { input.launch(chatInputIntent()) }
            catch (_: ActivityNotFoundException) { composer.discard(); inputPending = false; inputUnavailable = true }
        }
    }
    val anthropicState = anthropic?.state?.collectAsStateWithLifecycle()?.value
    val anthropicStatus = anthropic?.status?.collectAsStateWithLifecycle()?.value
    val openRouterState = openRouter?.state?.collectAsStateWithLifecycle()?.value
    val openRouterStatus = openRouter?.status?.collectAsStateWithLifecycle()?.value
    val routeState = proof.routeSelection?.collectAsStateWithLifecycle()?.value
    val selectorState = routeState ?: RouteSelectionState(
        RouteSelection(InferenceRoute.openAi(key.mode), key.modeRevision).takeIf { key.loaded && !key.storageError }, key.storageError,
    )
    val activeMode = selectorState.selection?.route?.openAiMode
    val catalogRoute = selectorState.availableSelection?.route == InferenceRoute.OPENROUTER_API_KEY
    val textRoute = proof.openRouterTextRoute
    val routerSelection = textRoute?.target?.collectAsStateWithLifecycle()?.value
    val routerKey = textRoute?.keyState?.collectAsStateWithLifecycle()?.value
    val target = routerSelection?.takeIf { textRoute.isCurrent(it) }
    val anthropicRoute = selectorState.selection?.route == InferenceRoute.ANTHROPIC_API_KEY
    val nativeKey = proof.anthropicRoute?.keys?.state?.collectAsStateWithLifecycle()?.value
    val selectedNative by proof.nativeTarget.collectAsStateWithLifecycle()
    val native = selectedNative?.takeIf { proof.anthropicRoute?.current(it, selectorState.availableSelection) == true }
    val state = when {
        anthropicRoute -> nativeState.copy(selectedSlug = native?.model?.id)
        catalogRoute -> nativeState.copy(selectedSlug = target?.model?.id)
        else -> nativeState
    }
    val routeContextReady = routeState == null || routeState.selection?.let {
        state.modeRevision == it.revision && (activeMode == null || state.mode == activeMode)
    } == true
    val selecting by proof.routeSwitching.collectAsStateWithLifecycle()
    val switchBusy by proof.switchBusy.collectAsStateWithLifecycle()
    var pendingRoute by remember(surface) { mutableStateOf<InferenceRoute?>(null) }
    var switchMessage by remember(surface) { mutableStateOf<String?>(null) }
    fun requestRoute(route: InferenceRoute, confirmed: Boolean = false) {
        switchMessage = null
        // Keep the launcher occupied until its callback drains. A committed switch
        // invalidates the token before the callback can write into another route.
        when (proof.switchRoute(route, inputPending, confirmed, onCommitted = { navigation.inputPending.value = false })) {
            RouteSwitchRequest.CONFIRM_DISCARD -> pendingRoute = route
            RouteSwitchRequest.BUSY -> {
                pendingRoute = null
                switchMessage = "Stop or finish the current operation before switching."
            }
            RouteSwitchRequest.STARTED -> pendingRoute = null
            RouteSwitchRequest.UNAVAILABLE -> switchMessage = "Route selection is unavailable."
            RouteSwitchRequest.ALREADY_SELECTED -> pendingRoute = null
        }
    }
    val connectionChanging = changing || selecting
    val baseUi = shellPresentation(accounts, key, state, bridge, connectionChanging, routeState)
    val composerPhotos = photos.takeUnless {
        anthropicRoute && native?.model?.supportsImages != true || catalogRoute && textRoute?.inferenceAccepted != true
    }
    val ui = if (anthropicRoute && !selectorState.storageError && nativeKey?.configured != true) {
        val status = if (nativeKey?.storageError == true) "Recheck Anthropic secure storage." else "Set up an Anthropic key."
        baseUi.copy(status = status, recovery = ErrorPresentation(status, action = RecoveryAction.ACCOUNT))
    } else if (anthropicRoute && native != null && routeContextReady && !connectionChanging) {
        baseUi.copy(model = native.model.name, status = "Single turn · Not saved", recovery = null, proofAvailable = true)
    } else if (catalogRoute && textRoute != null) {
        val ready = textRoute.inferenceAccepted && target != null && !connectionChanging && routeContextReady
        val status = when {
            routerKey?.configured != true -> "Set up an OpenRouter key."
            !textRoute.inferenceAccepted -> "OpenRouter Send requires live account acceptance."
            target == null -> "Choose an OpenRouter model and provider."
            else -> "Ready"
        }
        val recovery = when {
            routerKey?.configured != true -> ErrorPresentation(status, action = RecoveryAction.ACCOUNT)
            target == null -> ErrorPresentation(status, action = RecoveryAction.CHOOSE_MODEL)
            !ready -> ErrorPresentation(status, action = null)
            else -> null
        }
        baseUi.copy(model = target?.model?.name ?: "Choose model", status = status, recovery = recovery,
            proofAvailable = ready, billingNote = target?.candidate?.provider?.name ?: "Provider not selected")
    } else baseUi
    val messages = (ApiProblem.entries.map(::problemText) + listOf(
        R.string.setup_storage_error, R.string.signout_confirmed, R.string.signout_unconfirmed,
        R.string.authorization_failed, R.string.authorization_expired, R.string.proof_cancelled,
        R.string.proof_mismatch, R.string.api_model_warning, R.string.manage_usage_hint,
        R.string.plan_welcome, R.string.got_it, R.string.bridge_idle, R.string.looking_for_phone,
        R.string.auth_request_sent, R.string.companion_unavailable, R.string.bridge_error, R.string.multiple_phones,
    )).associateWith { stringResource(it) }
    val welcome = accounts.planWelcome && activeMode == CredentialMode.CHATGPT_PLAN
    val back = { when {
        pendingRoute != null -> pendingRoute = null
        favorites.managing -> favorites.changeMode()
        else -> navigation.back()
    } }
    val interaction = ShellInteraction(proof, navigation, write)
    BackHandler(enabled = welcome || surface != Surface.CHAT) {
        if (welcome) actions.confirm() else back()
    }
    pendingRoute?.let { target ->
        AlertDialog(
            visible = true,
            onDismissRequest = { pendingRoute = null },
            title = { Text("Discard draft?") },
            text = { Text("Switch to ${target.label()} and clear unsent text, pending keyboard input and photos.") },
        ) {
            item { Button(onClick = { pendingRoute = null }, modifier = Modifier.fillMaxWidth(), label = { Text("Keep draft") }) }
            item { Button(onClick = { requestRoute(target, confirmed = true) }, modifier = Modifier.fillMaxWidth(),
                label = { Text("Discard and switch") }) }
        }
    }
    AppScaffold(timeText = {}) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f)) {
                when {
                    welcome -> ShellList(Modifier.fillMaxSize(), rememberShellScroll(navigation, Surface.CHAT, welcome = true)) {
                        item { ShellText("ChatGPT plan usage", heading = true) }
                        paragraphs(messages.getValue(R.string.plan_welcome))
                        action(messages.getValue(R.string.got_it), onClick = actions.confirm)
                    }
                    !routeContextReady && surface in setOf(Surface.CHAT, Surface.COMPOSER, Surface.HISTORY, Surface.IMAGES, Surface.PROMPTS) ->
                        ShellList(Modifier.fillMaxSize(), rememberShellScroll(navigation, surface)) {
                            item { ShellText(ui.status) }
                            action("Account & Connection") { navigation.open(Surface.CONNECTION) }
                        }
                    surface == Surface.CHAT -> ChatScreen(proof, state, ui, navigation, supplementalGuidance, presentationMetrics)
                    surface == Surface.COMPOSER -> ComposerScreen(proof, state, ui, navigation,
                        interruptedInput, inputUnavailable, write, composerPhotos)
                    surface == Surface.IMAGES && composerPhotos != null -> ImagesScreen(composerPhotos, proof, navigation)
                    surface == Surface.PROMPTS && presets != null -> PromptsScreen(presets, proof, navigation)
                    surface == Surface.HISTORY -> HistoryScreen(proof, navigation)
                    nativePicker != null && (surface == Surface.ANTHROPIC_MODELS ||
                        (surface == Surface.MODELS && anthropicRoute)) -> AnthropicPickerScreen(nativePicker, back)
                    surface in setOf(Surface.MODELS, Surface.OPENROUTER_CATALOG) && catalogRoute && openRouterCatalog != null ->
                        OpenRouterCatalogScreen(openRouterCatalog, back, favorites)
                    else -> ShellList(Modifier.fillMaxSize(), rememberShellScroll(navigation, surface)) {
                        action("Back", onClick = back)

                        when (surface) {
                            Surface.IMAGES -> item { ShellText("Photo library unavailable.") }
                            Surface.PROMPTS -> item { ShellText("Prompts unavailable.") }
                            Surface.MENU -> {
                                item { ShellText("Menu", heading = true) }
                                action("New Chat", onClick = interaction::newChat)
                                if (!anthropicRoute) action("Chats") { proof.refreshHistory(); navigation.open(Surface.HISTORY) }
                                composerPhotos?.let { library ->
                                    action("Photos") { if (library.begin(proof)) navigation.open(Surface.IMAGES) }
                                }
                                action("Account & Connection") { navigation.open(Surface.CONNECTION) }
                                action("Settings & About") { navigation.open(Surface.SETTINGS) }
                            }
                            Surface.SETTINGS -> {
                                item { ShellText("Settings & About", heading = true) }
                                item { ShellText("About WristPrompt", heading = true) }
                                item { ShellText("WristPrompt · ${appVersion}") }
                                if (anthropicRoute) paragraphs("Anthropic turns stay in memory only.")
                                else paragraphs("Chats are saved privately on this watch. Use Chats to reopen, rename or delete them. Unsent drafts are not saved after the app process ends.")
                                action("Diagnostics") { navigation.open(Surface.DETAILS) }
                            }
                            Surface.PROOF -> {
                                item { ShellText("Inference proof", heading = true) }
                                paragraphs("Diagnostic test only. This is separate from your chat replies.")
                                activeMode?.let { paragraphs("Expected output: ${ResponsesProtocol.expected(it)}") }
                                state.attemptId?.let { item { ShellText("Test attempt: $it") } }
                                item { ShellText(ui.status) }
                                ui.account?.let { item { ShellText(it, compact = true) } }
                                item { ShellText("Model: ${ui.model}", compact = true) }
                                if (ui.proofAvailable && !anthropicRoute) {
                                    if (!state.busy && !chatBusy) {
                                        if (ui.canTest) action("Test inference", onClick = proof::test)
                                        action("Reload models", onClick = proof::loadModels)
                                        action("Choose model", enabled = state.models.isNotEmpty(),
                                            onClick = { navigation.open(Surface.MODELS) })
                                    }
                                } else if (!connectionChanging) {
                                    if (activeMode == CredentialMode.CHATGPT_PLAN && ui.showContinue) {
                                        continueAction(ui.canContinue, actions.start)
                                    } else if (activeMode == CredentialMode.OPENAI_API_KEY && !key.configured) {
                                        action("Set up API key", setup != KeySetupStatus.REQUESTING, actions.request)
                                    }
                                }
                                if (ui.showOutput) {
                                    item { ShellText(if (state.completedObserved) "Test output · response.completed observed" else "Test output · not completed") }
                                    paragraphs(state.output)
                                }
                                if (activeMode == CredentialMode.CHATGPT_PLAN && state.problem in
                                    setOf(ApiProblem.USAGE_LIMIT, ApiProblem.USAGE_UNAVAILABLE, ApiProblem.NOT_ELIGIBLE)) {
                                    action("Manage usage", onClick = { proof.manageUsage(); navigation.open(Surface.DETAILS) })
                                }
                                if (setup != KeySetupStatus.IDLE) item { ShellText(keySetupText(setup)) }
                                action("Account & Connection", onClick = { navigation.open(Surface.CONNECTION) })
                                action("Diagnostics", onClick = { navigation.open(Surface.DETAILS) })
                            }
                            Surface.MODELS -> {
                                item { ShellText("Choose model", heading = true) }
                                val catalog = ui.recovery ?: modelCatalogPresentation(state)
                                catalog?.let { item { ShellText(it.text) } }
                                if (state.mode == activeMode && (routeState == null || state.modeRevision == routeState.selection?.revision)) {
                                    favoriteMode(favorites)
                                    val ordered = favoritesFirst(state.models, favorites.ids.orEmpty(), AiModel::slug)
                                    if (favorites.managing) {
                                        favoriteActions(FavoritePicker(favorites.ids, true, favorites.changeMode) { id, saved ->
                                            if (proof.state.value.models.any { it.slug == id }) favorites.set(id, saved)
                                        }, state.models.map { it.slug to modelRowName(it) })
                                    } else modelItems(ordered, state.selectedSlug,
                                        enabled = ui.proofAvailable && !state.busy && !chatBusy && !state.thinkingSaving, onSelect = proof::select)
                                    thinkingItems(state, enabled = ui.proofAvailable && !state.busy && !chatBusy,
                                        onSelect = proof::selectThinking)
                                }
                                val recovery = catalog?.action ?: RecoveryAction.MODELS
                                recoveryAction(recovery, proof, navigation, !state.busy && !chatBusy &&
                                    (recovery != RecoveryAction.MODELS || ui.proofAvailable))

                            }
                            Surface.CONNECTION -> {
                                if (catalogRoute && openRouterCatalog != null) {
                                    action("Choose model", enabled = !selecting && !chatBusy) {
                                        navigation.open(Surface.MODELS)
                                    }
                                }
                                connectionItems(ui, accounts, key, setup, connectionChanging, actions, proof,
                                    selectorState,
                                    switchMessage ?: when {
                                        selectorState.storageError -> "Route selection could not be verified. Restart WristPrompt to check the saved route."
                                        switchBusy -> "Wait for the current operation to finish, then try switching again."
                                        else -> null
                                    },
                                    onRoute = { requestRoute(it) },
                                    onDiagnostics = { navigation.open(Surface.DETAILS) },
                                ) {
                                    proof.manageUsage(); navigation.open(Surface.DETAILS)
                                }
                                if (openRouter != null && openRouterState != null && openRouterStatus != null) {
                                    openRouterKeyItems(openRouterState, openRouterStatus, openRouter::request, openRouter::remove)
                                }
                                if (anthropic != null && anthropicState != null && anthropicStatus != null) {
                                    anthropicKeyItems(anthropicState, anthropicStatus, anthropic, proof.anthropicRoute != null)
                                    if (anthropicRoute && nativePicker?.enabled == true && anthropicState.configured) {
                                        action("Anthropic models") { navigation.open(Surface.ANTHROPIC_MODELS) }
                                    }
                                }
                            }
                            Surface.DETAILS -> {
                                item { ShellText("Diagnostics", heading = true) }
                                action(if (reviewing) "Hide failures" else "Review failures") { reviewing = !reviewing }
                                if (reviewing) {
                                    if (events.isEmpty()) paragraphs("No recent failures")
                                    else {
                                        paragraphs("In memory · newest first")
                                        events.forEach { paragraphs(it.label) }
                                        paragraphs("Copy puts these categories on the system clipboard. Clearing leaves copied text there.")
                                        action("Copy report") {
                                            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(
                                                "WristPrompt", events.redactedReport()))
                                        }
                                        action("Clear failures") { diagnostics.clear() }
                                    }
                                }
                                if (!anthropicRoute) action("Inference proof", !chatBusy) { navigation.open(Surface.PROOF) }
                                ui.account?.let { paragraphs(it) }
                                paragraphs(billingDisclosure(ui.billing))
                                paragraphs("Model: ${ui.model}")
                                item { ShellText(ui.status) }
                                if (key.storageError || accounts.storageError) paragraphs(messages.getValue(R.string.setup_storage_error))
                                if (accounts.signedOut) paragraphs(messages.getValue(if (accounts.revocation == RevocationResult.CONFIRMED)
                                    R.string.signout_confirmed else R.string.signout_unconfirmed))
                                if (!accounts.connected || accounts.reauthorizationRequired) paragraphs(messages.getValue(when (bridge) {
                                    WatchAuthState.IDLE -> R.string.bridge_idle
                                    WatchAuthState.LOOKING_FOR_PHONE -> R.string.looking_for_phone
                                    WatchAuthState.REQUEST_SENT -> R.string.auth_request_sent
                                    WatchAuthState.COMPANION_UNAVAILABLE -> R.string.companion_unavailable
                                    WatchAuthState.ERROR -> R.string.bridge_error
                                    WatchAuthState.MULTIPLE_PHONES -> R.string.multiple_phones
                                }))
                                if (accounts.failed) paragraphs(messages.getValue(R.string.authorization_failed))
                                if (accounts.expired) paragraphs(messages.getValue(R.string.authorization_expired))
                                if (state.mode == activeMode && (routeState == null || state.modeRevision == routeState.selection?.revision)) {
                                    state.problem?.let { paragraphs(messages.getValue(problemText(it))) }
                                    if (state.stage == ProofStage.CANCELLED) paragraphs(messages.getValue(R.string.proof_cancelled))
                                    if (state.stage == ProofStage.OUTPUT_MISMATCH) paragraphs(messages.getValue(R.string.proof_mismatch))
                                    state.protocolDetail?.let { item { ShellText("Category: ${it.name}") } }
                                    state.httpStatus?.let { item { ShellText("HTTP status: $it") } }
                                    // Only existing allowlisted static categories/status are displayed. No raw bodies/exceptions.
                                    if (state.completedObserved) item { ShellText("Observed: response.completed") }
                                }
                                if (accounts.sessionRenewed) item { ShellText(stringResource(R.string.session_renewed)) }
                                if (activeMode == CredentialMode.OPENAI_API_KEY) paragraphs(messages.getValue(R.string.api_model_warning))
                                if (activeMode == CredentialMode.CHATGPT_PLAN && state.usageHint) paragraphs(messages.getValue(R.string.manage_usage_hint))
                                activeMode?.let { mode ->
                                    paragraphs(if (mode == CredentialMode.CHATGPT_PLAN) "Test inference sends: Reply with exactly: WristPrompt works."
                                        else "Test inference sends: Reply exactly: BYOK path works. API billing applies.")
                                }
                            }
                            Surface.OUTPUT -> {
                                item { ShellText("Proof output", heading = true) }
                                item { ShellText(ui.status) }
                                if (ui.showOutput) paragraphs(state.output)
                            }
                            Surface.ANTHROPIC_MODELS -> paragraphs("Discovery disabled.")
                            Surface.OPENROUTER_CATALOG -> item { ShellText("OpenRouter catalog unavailable on this route.") }
                            Surface.CHAT, Surface.COMPOSER, Surface.HISTORY -> Unit
                        }
                    }
                }
            }
            PrimaryControl(surface, welcome, state, chatBusy, ui, proof, interaction, navigation, target, native)
        }
    }
}

@Composable
private fun PrimaryControl(
    surface: Surface, welcome: Boolean, state: ProofState, chatBusy: Boolean,
    ui: ShellPresentation, proof: InferenceViewModel, interaction: ShellInteraction, navigation: ShellNavigationViewModel,
    target: OpenRouterTarget?, native: AnthropicTarget?,
) {
    val action = primaryAction(surface, state.busy || chatBusy, welcome) ?: return
    val textRoute = proof.openRouterTextRoute?.takeIf { ui.billing == "OpenRouter API key" }
    if (textRoute?.inferenceAccepted == false && action != PrimaryAction.STOP && ui.recovery?.action == null) return
    if (textRoute?.inferenceAccepted == false && action == PrimaryAction.SEND) return
    val recoverySource = remember(proof) { proof.chat.map { if (it.limitReached) RecoveryAction.NEW_CHAT else chatError(it)?.action }.distinctUntilChanged() to chatError(proof.chat.value)?.action }
    val chatRecovery by recoverySource.first.collectAsStateWithLifecycle(initialValue = recoverySource.second)
    val readOnlySource = remember(proof) {
        proof.chat.map { it.readOnlyReason != null }.distinctUntilChanged() to (proof.chat.value.readOnlyReason != null)
    }
    val readOnly by readOnlySource.first.collectAsStateWithLifecycle(initialValue = readOnlySource.second)
    val recovery = if (surface == Surface.CHAT && action == PrimaryAction.ASK)
        if (readOnly) RecoveryAction.NEW_CHAT
        else ui.recovery?.action ?: chatRecovery ?: if (state.selectedSlug == null) modelCatalogPresentation(state)?.action else null
        else null
    val canSend = if (action == PrimaryAction.SEND) {
        val sendSource = remember(proof) { proof.chat.map { it.canSend }.distinctUntilChanged() to proof.chat.value.canSend }
        val ready by sendSource.first.collectAsStateWithLifecycle(initialValue = sendSource.second)
        ready && ui.proofAvailable && state.selectedSlug != null
    } else true
    val operationEpoch = proof.operationEpoch
    val reviewed = if (native != null && action == PrimaryAction.SEND) proof.chat.collectAsStateWithLifecycle().value else null
    val consent by proof.nativeConsent.collectAsStateWithLifecycle()
    val photos = proof.nativePhotos.collectAsStateWithLifecycle().value
    val approved = proof.approvedPhotos.collectAsStateWithLifecycle().value
    val available = photos?.store?.images?.collectAsStateWithLifecycle()?.value.orEmpty()
    val validPhotos = photos == null || native?.model?.supportsImages == true && available.containsAll(photos.records)
    var disclosure by remember(surface, target, native, reviewed, photos) { mutableStateOf(false) }
    val needsActivation = (native != null && (consent !== native || approved !== photos)) ||
        (textRoute != null && target != null && !textRoute.canDispatch(target))
    if (disclosure && reviewed != null && native != null) {
        val thumbnails = rememberReviewThumbnails(photos)
        AlertDialog(visible = true, onDismissRequest = { disclosure = false },
            title = { Text("Direct Anthropic API billing") }) {
            item { ShellText(native.model.id) }
            item { ShellText(native.workspace) }
            item { ShellText("Send shares this message and any selected photos with Anthropic and may charge this workspace. Stop may not prevent charges. Single turn only, no saved chat.") }
            if (photos != null) {
                item { ShellText(if (photos.records.size == 1) "Review the selected photo."
                    else "Review ${photos.records.size} photos in sending order.") }
                if (thumbnails == null || !validPhotos) item { ShellText("Checking photos. If unavailable, cancel and select again.") }
                else thumbnails.forEachIndexed { index, bitmap ->
                    item { Image(bitmap, "Photo ${index + 1}", Modifier.fillMaxWidth().height(96.dp)) }
                }
            }
            item { Button(enabled = validPhotos && thumbnails != null, onClick = {
                proof.acceptNativeBilling(native, ANTHROPIC_BILLING_POLICY, reviewed, photos)
                disclosure = false
            }, modifier = Modifier.fillMaxWidth(), label = {
                Text(if (photos == null) "Agree for this session" else "Agree to billing and photos")
            }) }
            item { Button(onClick = { disclosure = false }, modifier = Modifier.fillMaxWidth(), label = { Text("Cancel") }) }
        }
    }
    if (disclosure && action == PrimaryAction.SEND && textRoute != null && target != null) {
        AlertDialog(visible = true, onDismissRequest = { disclosure = false },
            title = { Text("Experimental OpenRouter") }) {
            item { ShellText("The watch requests your chosen model and provider, with fallbacks off and data collection denied. OpenRouter chooses the endpoint.") }
            item { ShellText("OpenRouter and the provider may process and retain prompts, photos and replayed chat history. Stop cancels the watch request. Upstream work and charges can continue.") }
            item { ShellText("Use a dedicated workspace and capped key. Check shared-credit billing and logging. Keep BYOK, private endpoints, and workspace defaults that modify, route or process inputs off.") }
            item { ShellText("The watch cannot verify workspace settings or guarantee the endpoint, billing or retention. Response checks happen after sending.") }
            item { Button(onClick = {
                textRoute.acceptActivation(target, OPENROUTER_ACTIVATION_POLICY_VERSION)
                disclosure = false
            }, modifier = Modifier.fillMaxWidth(), label = { Text("Enable for this session") }) }
            item { Button(onClick = { disclosure = false }, modifier = Modifier.fillMaxWidth(), label = { Text("Cancel") }) }
        }
    }
    val largeFont = LocalDensity.current.fontScale > 1.2f
    if (action == PrimaryAction.SEND) {
        val plan = ui.billing == "ChatGPT plan"
        val disclosureText = if (plan) "OpenAI · ChatGPT plan" else billingDisclosure(ui.billing)
        // Keep billing pinned above Send without taking a third line from the draft at 2x.
        Text(if (largeFont && plan) ui.billing else disclosureText,
            modifier = Modifier.fillMaxWidth().padding(horizontal = if (largeFont) 24.dp else 36.dp)
                .semantics { if (largeFont && plan) contentDescription = disclosureText },
            style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
    }
    // Latest shares the existing measured control band. Stop retains its own full tap target.
    val latest = surface == Surface.CHAT && navigation.latestVisible.value
    Row(Modifier.fillMaxWidth().padding(start = 36.dp, end = 36.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (latest) TextButton(onClick = navigation::latest,
            modifier = (if (largeFont) Modifier.width(48.dp) else Modifier.weight(1f)).heightIn(min = 48.dp)
                .semantics { contentDescription = "Latest" }) {
            Text(if (largeFont) "↓" else "Latest")
        }
        Button(onClick = if (recovery != null && recovery != RecoveryAction.ASK) {
            { performRecovery(recovery, proof, navigation) }
        } else when (action) {
            PrimaryAction.ASK -> interaction::ask
            PrimaryAction.SEND -> {
                {
                    if (needsActivation) disclosure = true
                    else if (native != null && reviewed != null) proof.sendNative(native, reviewed, approved) { navigation.open(Surface.CHAT) }
                    else if (proof.operationEpoch == operationEpoch && proof.nativeTarget.value == null) interaction.send()
                }
            }
            PrimaryAction.STOP -> interaction.stopAction()
        }, enabled = canSend && (action != PrimaryAction.SEND || validPhotos), modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
            if (action == PrimaryAction.STOP) stateDescription = state.operationDescription()
        },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp), label = {
                Text(if (action == PrimaryAction.SEND && needsActivation) "Review" else recovery?.primaryLabel(largeFont) ?: action.label)
            })
    }
}

@Composable
internal fun rememberShellScroll(
    navigation: ShellNavigationViewModel, surface: Surface, welcome: Boolean = false,
): TransformingLazyColumnState {
    val scroll = remember(navigation, surface, welcome) {
        navigation.position(surface, welcome)?.let { TransformingLazyColumnState(it.index, it.offset) }
            ?: TransformingLazyColumnState()
    }
    DisposableEffect(navigation, surface, welcome, scroll) {
        onDispose { navigation.rememberPosition(surface, scroll.anchorItemIndex, scroll.anchorItemScrollOffset, welcome) }
    }
    return scroll
}

@Composable
internal fun ShellList(modifier: Modifier, scroll: TransformingLazyColumnState, spacing: androidx.compose.ui.unit.Dp = 10.dp,
    listModifier: Modifier = Modifier, content: ShellListScope.() -> Unit) {
    ScreenScaffold(scrollState = scroll, modifier = modifier.clipToBounds(), timeText = {},
        contentPadding = PaddingValues(top = 24.dp, bottom = 40.dp)) { padding ->
        TransformingLazyColumn(state = scroll, modifier = listModifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp,
                top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(0.dp),
            horizontalAlignment = Alignment.CenterHorizontally) { content(ShellListScope(this, spacing)) }
    }
}

@Composable
internal fun ShellText(text: String, heading: Boolean = false, compact: Boolean = false, paragraph: Boolean = false) {
    Text(text, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).semantics { if (heading) heading() }, textAlign = if (paragraph) TextAlign.Start else TextAlign.Center,
        style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
        maxLines = if (compact) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
}

internal fun ShellListScope.action(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    item { Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), label = { Text(label, maxLines = 3, overflow = TextOverflow.Ellipsis) }) }
}

internal fun ShellListScope.continueAction(enabled: Boolean, onClick: () -> Unit) {
    item {
        Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = Color.Black, contentColor = Color.White),
            icon = { Image(painterResource(R.drawable.ic_chatgpt), contentDescription = null, modifier = Modifier.size(21.dp)) },
            label = { Text(stringResource(R.string.continue_with_chatgpt)) })
    }
}

// Real paragraphs keep their separation; bounded continuations share zero item spacing.
internal fun ShellListScope.paragraphs(text: String) {
    for (part in shellTextSegments(text)) item(contentType = if (part.continuation) SHELL_CONTINUATION else "shell-paragraph") {
        ShellText(part.text, paragraph = true)
    }
}

internal fun readableChunks(text: String): List<String> = shellTextSegments(text).map { it.text }


// Explicit existing commands only; no resend, automatic discovery, OAuth or credential changes.
private fun performRecovery(action: RecoveryAction, proof: InferenceViewModel, navigation: ShellNavigationViewModel) {
    when (action) {
        RecoveryAction.ACCOUNT -> navigation.open(Surface.CONNECTION)
        RecoveryAction.MODELS -> proof.loadModels()
        RecoveryAction.USAGE -> { proof.manageUsage(); navigation.open(Surface.DETAILS) }
        RecoveryAction.DIAGNOSTICS -> navigation.open(Surface.DETAILS)
        RecoveryAction.NEW_CHAT -> { proof.newChat(); navigation.open(Surface.CHAT) }
        RecoveryAction.ASK -> navigation.open(Surface.COMPOSER)
        RecoveryAction.CHOOSE_MODEL -> navigation.open(Surface.MODELS)
    }
}

private fun ShellListScope.recoveryAction(
    recovery: RecoveryAction, proof: InferenceViewModel, navigation: ShellNavigationViewModel, enabled: Boolean,
) { action(recovery.label, enabled) { performRecovery(recovery, proof, navigation) } }

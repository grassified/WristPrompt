package io.github.grassified.wristprompt

import io.github.grassified.wristprompt.anthropic.AnthropicTextRoute
import io.github.grassified.wristprompt.auth.ActiveRouteRepository
import io.github.grassified.wristprompt.auth.WatchProfiles
import io.github.grassified.wristprompt.auth.ApiKeyRepository
import io.github.grassified.wristprompt.auth.ApiKeySetupBridge
import io.github.grassified.wristprompt.auth.AnthropicKeyProtocol
import io.github.grassified.wristprompt.auth.AnthropicKeyRepository
import io.github.grassified.wristprompt.auth.AnthropicKeySetupBridge
import io.github.grassified.wristprompt.auth.OpenRouterKeyRepository
import io.github.grassified.wristprompt.auth.OpenRouterKeySetupBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import io.github.grassified.wristprompt.auth.OpenAiRevocation
import io.github.grassified.wristprompt.storage.EncryptedRecord
import io.github.grassified.wristprompt.openai.*
import io.github.grassified.wristprompt.openrouter.OpenRouterTextRoute
import io.github.grassified.wristprompt.openrouter.OpenRouterTextTransport
import kotlinx.coroutines.launch
import android.app.Application
import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.WatchAuthBridge
import io.github.grassified.wristprompt.bridge.WearConnectivity
import io.github.grassified.wristprompt.storage.HostIdRepository

internal val Context.anthropicModels by preferencesDataStore(name = "anthropic_models")
private val Context.modelFavoritesStore by preferencesDataStore(name = "model_favorites")
private val Context.routeStore by preferencesDataStore(name = "active_route")

private val Context.installationStore by preferencesDataStore(name = "installation")

private val Context.syncedPresetStore by preferencesDataStore(name = "synced_prompt_presets")

class WristPromptApplication : Application() {
    internal val modelFavorites by lazy { io.github.grassified.wristprompt.storage.ModelFavorites(modelFavoritesStore) }
    val presets by lazy { io.github.grassified.wristprompt.presets.SyncedPresetStore(syncedPresetStore) }
    val presetSync by lazy { io.github.grassified.wristprompt.presets.WatchPresetSync(connectivity, presets) }
    val images by lazy { io.github.grassified.wristprompt.images.ImageFileStore(java.io.File(noBackupFilesDir, "image_library_v1")) }
    val generatedImages by lazy { GeneratedImages(java.io.File(noBackupFilesDir, "generated_images_v1")) }
    val conversationImages by lazy { ConversationImages(java.io.File(noBackupFilesDir, "conversation_images_v1"), images) }
    val imageSync by lazy { io.github.grassified.wristprompt.images.ImageDataSync(this, connectivity, images) }
    override fun onCreate() {
        super.onCreate()
        appScope.launch { presetSync.refresh() }
        appScope.launch { imageSync.refresh() }
        appScope.launch { generatedImages.recover(conversations) }
        appScope.launch { conversationImages.recover(conversations) }
    }
    private val connectivity by lazy { WearConnectivity(this, BridgeProtocol.MOBILE_CAPABILITY) }
    private val hostIds by lazy { HostIdRepository(installationStore) }
    private val sessionClock = SessionClock.SYSTEM
    val profiles by lazy { WatchProfiles(EncryptedRecord(this, "chatgpt_profiles"), now = sessionClock) }
    val apiKeys by lazy { ApiKeyRepository(EncryptedRecord(this, "api_key"), sessionClock) }
    private val anthropicPeer by lazy { WearConnectivity(this, AnthropicKeyProtocol.MOBILE_CAPABILITY) }
    internal val anthropicKeys by lazy { AnthropicKeyRepository(EncryptedRecord(this, AnthropicKeyRepository.RECORD_NAME)) }
    internal val anthropicSetup by lazy {
        AnthropicKeySetupBridge(anthropicKeys, hostIds::getOrCreate, anthropicPeer::localNodeId,
            anthropicPeer::reachablePeers, anthropicPeer::request)
    }
    internal val openRouterKeys by lazy { OpenRouterKeyRepository(EncryptedRecord(this, OpenRouterKeyRepository.RECORD_NAME)) }
    internal val openRouterSetup by lazy {
        OpenRouterKeySetupBridge(openRouterKeys, hostIds::getOrCreate, connectivity::localNodeId,
            connectivity::reachablePeers, connectivity::request)
    }
    val conversations by lazy { io.github.grassified.wristprompt.storage.SqliteConversationStore(this) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val routes by lazy { ActiveRouteRepository(routeStore, AnthropicTextRoute.production(anthropicKeys)) { apiKeys.snapshot().mode } }
    internal val openRouterText by lazy {
        // Enable only after the ordinary-key workspace and routing acceptance in the text contract.
        OpenRouterTextRoute(routes.state, openRouterKeys, OpenRouterTextTransport(), inferenceAccepted = false)
    }
    val credentials by lazy { CredentialRouter(profiles, apiKeys, refresh::refresh, appScope, routes) }
    val apiKeyBridge by lazy { ApiKeySetupBridge(hostIds::getOrCreate, connectivity::reachablePeers, connectivity::request, apiKeys::prepare) }
    private val openAiHttp by lazy { OpenAiHttp() }
    val revocation by lazy { OpenAiRevocation(openAiHttp) }
    private val refresh by lazy { OpenAiRefresh(openAiHttp, sessionClock) }
    val inference by lazy {
        InferenceSession(credentials, OpenAiProvider(openAiHttp), credentials::isCurrent)
    }
    val authBridge by lazy { WatchAuthBridge(hostIds::getOrCreate, connectivity, profiles::prepare) }
}

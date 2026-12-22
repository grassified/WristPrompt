package io.github.grassified.wristprompt.openrouter

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.grassified.wristprompt.auth.ActiveRouteRepository
import io.github.grassified.wristprompt.auth.ApiKeyState
import io.github.grassified.wristprompt.auth.CredentialMode
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.KeySetupStatus
import io.github.grassified.wristprompt.auth.OpenRouterKeyRepository
import io.github.grassified.wristprompt.auth.WatchAccountState
import io.github.grassified.wristprompt.bridge.WatchAuthState
import io.github.grassified.wristprompt.images.AndroidImages
import io.github.grassified.wristprompt.images.ImageFileStore
import io.github.grassified.wristprompt.images.WatchImagesViewModel
import io.github.grassified.wristprompt.openai.ConversationImages
import io.github.grassified.wristprompt.openai.InferenceAccessState
import io.github.grassified.wristprompt.openai.InferenceSession
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.openai.OpenAiHttp
import io.github.grassified.wristprompt.openai.OpenAiProvider
import io.github.grassified.wristprompt.storage.SecretRecord
import io.github.grassified.wristprompt.storage.ModelFavorites
import io.github.grassified.wristprompt.storage.SqliteConversationStore
import io.github.grassified.wristprompt.ui.ConnectionActions
import io.github.grassified.wristprompt.ui.WearShellContent
import io.github.grassified.wristprompt.ui.WristPromptTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

private val Context.fixtureFavoritesStore by preferencesDataStore("debug_openrouter_model_favorites")
private val Context.fixtureRouteStore by preferencesDataStore("openrouter_text_fixture_route")
internal const val FIXTURE_KEY = "sk-or-v1-WristPrompt-openrouter-text-fixture"
internal const val FIXTURE_MODEL = "synthetic/alder"
internal const val FIXTURE_PROVIDER = "fixture-cloud"
internal const val FIXTURE_PROVIDER_NAME = "Fixture Cloud"

private class FixtureTarget(
    val model: String, val name: String, val slug: String, val provider: String, val image: Boolean,
) {
    val modalities = if (image) "\"text\",\"image\"" else "\"text\""
}
private val textTarget = FixtureTarget(FIXTURE_MODEL, "Alder Text Fixture", FIXTURE_PROVIDER, FIXTURE_PROVIDER_NAME, false)
private val imageTarget = FixtureTarget("openai/gpt-4.1", "Alder Image Fixture", "openai", "Fixture Vision", true)

internal fun fixtureSecretRecord() = object : SecretRecord {
    override fun read(): ByteArray =
        """{"provider":"openrouter","version":1,"generation":1,"key":"$FIXTURE_KEY","localIdentity":"12345678-1234-4234-8234-123456789abc"}""".encodeToByteArray()
    override fun write(plaintext: ByteArray) = error("Fixture credential is immutable")
}

internal fun fixtureChunk(delta: String, finish: String = "null", provider: String = FIXTURE_PROVIDER_NAME,
    model: String = FIXTURE_MODEL): String =
    """data: {"id":"synthetic-chat","object":"chat.completion.chunk","model":"$model","provider":"$provider","choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]}""" + "\n\n"

internal fun fixtureTextResponse(text: String = "Alder verification reply."): String =
    fixtureChunk("""{"content":"$text"}""") + fixtureChunk("{}", "\"stop\"") + "data: [DONE]\n\n"

internal fun fixtureResponse(request: okhttp3.Request, code: Int, body: ResponseBody): Response =
    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
        .message("Synthetic response").body(body).build()

/** Exercises the production shell, session, adapter and SQLite in the debug storage namespaces. */
class DebugOpenRouterTextActivity : ComponentActivity() {
    private lateinit var proof: InferenceViewModel

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("draft-fixture", false)) {
            proof.draft(if (intent.getBooleanExtra("continuation", false)) "Follow up from the Wear fixture"
                else "Hello from the disposable Wear fixture")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = applicationContext
        val mode = intent.getStringExtra("fixture")
        val omitLibrary = intent.getBooleanExtra("omit-library", false)
        val fixture = ViewModelProvider(this, viewModelFactory {
            initializer { FixtureOwner(context, mode, omitLibrary) }
        })[FixtureOwner::class.java]
        val viewModels = ViewModelProvider(this, viewModelFactory {
            initializer {
                val blocked = OkHttpClient.Builder().addInterceptor { throw IOException("Unexpected OpenAI request") }.build()
                InferenceViewModel(fixture.access, InferenceSession({ error("Unexpected OpenAI credential") },
                    OpenAiProvider(OpenAiHttp(blocked))) { false }, conversationStore = fixture.storage,
                    conversationImages = fixture.images, routes = fixture.routes, openRouterTextRoute = fixture.text)
            }
            initializer { WatchImagesViewModel(fixture.library) { true } }
            initializer {
                OpenRouterCatalogViewModel(fixture.routes.state, fixture.keys.state, OpenRouterPublicCatalog(fixture.client()),
                    diagnostics = proof.diagnostics, textRoute = fixture.text, providerDiscovery = OpenRouterMetadata(fixture.client()))
            }
        })
        proof = viewModels[InferenceViewModel::class.java]
        val models = viewModels[OpenRouterCatalogViewModel::class.java]
        val photos = viewModels[WatchImagesViewModel::class.java].takeIf { fixture.target.image }
        setContent {
            WristPromptTheme {
                WearShellContent(WatchAccountState(), WatchAuthState.IDLE, ApiKeyState(), KeySetupStatus.IDLE,
                    false, proof, ConnectionActions({}, {}, {}, {}, {}, {}), photos = photos, openRouterCatalog = models,
                    modelFavorites = fixture.favorites)
            }
        }
    }

    private class FixtureOwner(context: Context, mode: String?, omitLibrary: Boolean) : ViewModel() {
        val target = if (mode?.startsWith("images") == true) imageTarget else textTarget
        private val responseMode = mode?.removePrefix("images-")
        private val folder = File(context.noBackupFilesDir, "openrouter_image_fixture")
        val library = ImageFileStore(File(folder, if (omitLibrary) "empty-library" else "library"))
        val images = ConversationImages(File(folder, "replay"), library).takeIf { target.image }
        val routes = ActiveRouteRepository(context.fixtureRouteStore) { CredentialMode.CHATGPT_PLAN }
        val keys = OpenRouterKeyRepository(fixtureSecretRecord())
        val favorites = ModelFavorites(context.fixtureFavoritesStore)
        fun client() = OkHttpClient.Builder().addInterceptor { chain -> fixtureNetwork(chain, target, responseMode) }
        val text = OpenRouterTextRoute(routes.state, keys, OpenRouterTextTransport(client()), inferenceAccepted = true)
        val access = MutableStateFlow(InferenceAccessState(route = null))
        val storage = SqliteConversationStore(FixtureDatabaseContext(context, if (target.image) "openrouter_image_fixture_" else "openrouter_fixture_"))

        init {
            viewModelScope.launch {
                if (target.image) {
                    images?.recover(storage)
                    if (!omitLibrary && library.load().records.isEmpty()) {
                        library.importBatch(6) { index ->
                            val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(Color.rgb(index * 40, 80, 180))
                                val bytes = ByteArrayOutputStream()
                                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes))
                                AndroidImages.normalize(bytes.toByteArray())
                            } finally { bitmap.recycle() }
                        }
                    }
                }
                keys.load()
                routes.load()
                if (routes.current().route != InferenceRoute.OPENROUTER_API_KEY)
                    routes.select(InferenceRoute.OPENROUTER_API_KEY)
                routes.state.collect { selection ->
                    val current = selection.availableSelection
                    access.value = InferenceAccessState(route = current?.route, modeRevision = current?.revision ?: 0)
                }
            }
        }
    }

    private class FixtureDatabaseContext(base: Context, private val prefix: String) : ContextWrapper(base) {
        override fun getDatabasePath(name: String): File = baseContext.getDatabasePath("$prefix$name")

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            baseContext.openOrCreateDatabase("$prefix$name", mode, factory)

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            baseContext.openOrCreateDatabase("$prefix$name", mode, factory, errorHandler)
    }
}

private fun fixtureNetwork(chain: Interceptor.Chain, target: FixtureTarget, mode: String?): Response {
    val request = chain.request()
    check(request.url.host == "openrouter.ai" && request.url.isHttps)
    val path = request.url.encodedPath
    check(request.header("Authorization") == if (path == "/api/v1/models") null else "Bearer $FIXTURE_KEY")
    val json = when (path) {
        "/api/v1/models" -> """
            {"data":[{"id":"${target.model}","canonical_slug":"${target.model}","name":"${target.name}",
             "architecture":{"input_modalities":[${target.modalities}],"output_modalities":["text"]}}],
             "total_count":1,"links":{"next":null}}
            """
        "/api/v1/providers" -> """{"data":[{"name":"${target.provider}","slug":"${target.slug}"}]}"""
        "/api/v1/models/${target.model}/endpoints" -> """
            {"data":{"id":"${target.model}","endpoints":[
            {"provider_name":"${target.provider}","tag":"untrusted-tag","context_length":8192,
            "max_completion_tokens":512,"supported_parameters":["max_tokens"]}]}}
            """
        "/api/v1/chat/completions" -> {
            check(request.method == "POST")
            val kind = if (mode == "error") 404 else 200
            val continued = if (target.image) {
                val payload = Json.parseToJsonElement(Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8()).jsonObject
                val messages = payload.getValue("messages").jsonArray
                check(messages.any { message ->
                    val parts = message.jsonObject["content"] as? JsonArray ?: return@any false
                    parts.first().jsonObject["type"]?.jsonPrimitive?.content == "text" && parts.drop(1).all {
                        it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,")
                    } && parts.size > 1
                })
                messages.size > 1
            } else false
            return fixtureResponse(request, kind, syntheticBody(chain, target, mode, continued))
        }
        else -> error("Fixture URL unrecognized")
    }
    check(request.method == "GET")
    return fixtureResponse(request, 200, body("application/json", Buffer().writeUtf8(json)))
}

private fun syntheticBody(chain: Interceptor.Chain, target: FixtureTarget, mode: String?, continued: Boolean): ResponseBody {
    val source = object : Source {
        private var next = 0
        override fun timeout() = Timeout.NONE
        override fun close() = Unit
        override fun read(sink: Buffer, byteCount: Long): Long {
            val text = when (next++) {
                0 -> {
                    val label = if (continued) "Alder replay verified" else "Alder verification"
                    fixtureChunk("""{"content":"$label"}""", provider = target.provider, model = target.model)
                }
                1 -> {
                    repeat(if (mode == "slow") 180 else 4) {
                        if (chain.call().isCanceled()) throw IOException("Synthetic request stopped")
                        Thread.sleep(50)
                    }
                    fixtureChunk("""{"content":" reply."}""", "\"stop\"", target.provider, target.model) + "data: [DONE]\n\n"
                }
                else -> return -1
            }
            sink.writeUtf8(text)
            return text.toByteArray().size.toLong()
        }
    }.buffer()
    return body("text/event-stream", source)
}

private fun body(type: String, source: okio.BufferedSource) = object : ResponseBody() {
    override fun contentLength() = -1L
    override fun contentType() = type.toMediaType()
    override fun source() = source
}

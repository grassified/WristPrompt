package io.github.grassified.wristprompt.openrouter

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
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
import io.github.grassified.wristprompt.openai.InferenceAccessState
import io.github.grassified.wristprompt.openai.InferenceSession
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.openai.OpenAiHttp
import io.github.grassified.wristprompt.openai.OpenAiProvider
import io.github.grassified.wristprompt.storage.SecretRecord
import io.github.grassified.wristprompt.storage.SqliteConversationStore
import io.github.grassified.wristprompt.ui.ConnectionActions
import io.github.grassified.wristprompt.ui.WearShellContent
import io.github.grassified.wristprompt.ui.WristPromptTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
import java.io.File
import java.io.IOException

private val Context.fixtureRouteStore by preferencesDataStore("openrouter_text_fixture_route")
internal const val FIXTURE_KEY = "sk-or-v1-WristPrompt-openrouter-text-fixture"
internal const val FIXTURE_MODEL = "synthetic/alder"
internal const val FIXTURE_PROVIDER = "fixture-cloud"
internal const val FIXTURE_PROVIDER_NAME = "Fixture Cloud"

internal fun fixtureSecretRecord() = object : SecretRecord {
    override fun read(): ByteArray =
        """{"provider":"openrouter","version":1,"generation":1,"key":"$FIXTURE_KEY","localIdentity":"12345678-1234-4234-8234-123456789abc"}""".encodeToByteArray()
    override fun write(plaintext: ByteArray) = error("Fixture credential is immutable")
}

internal fun fixtureChunk(delta: String, finish: String = "null", provider: String = FIXTURE_PROVIDER_NAME): String =
    """data: {"id":"synthetic-chat","object":"chat.completion.chunk","model":"$FIXTURE_MODEL","provider":"$provider","choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]}""" + "\n\n"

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
        if (intent.getBooleanExtra("draft-fixture", false)) proof.draft("Hello from the disposable Wear fixture")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = applicationContext
        val mode = intent.getStringExtra("fixture")
        val fixture = ViewModelProvider(this, viewModelFactory {
            initializer { FixtureOwner(context, mode) }
        })[FixtureOwner::class.java]
        val viewModels = ViewModelProvider(this, viewModelFactory {
            initializer {
                val blocked = OkHttpClient.Builder().addInterceptor { throw IOException("Unexpected OpenAI request") }.build()
                InferenceViewModel(fixture.access, InferenceSession({ error("Unexpected OpenAI credential") },
                    OpenAiProvider(OpenAiHttp(blocked))) { false }, conversationStore = fixture.storage,
                    routes = fixture.routes, openRouterTextRoute = fixture.text)
            }
            initializer {
                OpenRouterCatalogViewModel(fixture.routes.state, fixture.keys.state, OpenRouterPublicCatalog(fixture.client()),
                    textRoute = fixture.text, providerDiscovery = OpenRouterMetadata(fixture.client()))
            }
        })
        proof = viewModels[InferenceViewModel::class.java]
        val models = viewModels[OpenRouterCatalogViewModel::class.java]
        setContent {
            WristPromptTheme {
                WearShellContent(WatchAccountState(), WatchAuthState.IDLE, ApiKeyState(), KeySetupStatus.IDLE,
                    false, proof, ConnectionActions({}, {}, {}, {}, {}, {}), openRouterCatalog = models)
            }
        }
    }

    private class FixtureOwner(context: Context, private val mode: String?) : ViewModel() {
        val routes = ActiveRouteRepository(context.fixtureRouteStore) { CredentialMode.CHATGPT_PLAN }
        val keys = OpenRouterKeyRepository(fixtureSecretRecord())
        fun client() = OkHttpClient.Builder().addInterceptor { chain -> fixtureNetwork(chain, mode) }
        val text = OpenRouterTextRoute(routes.state, keys, OpenRouterTextTransport(client()), inferenceAccepted = true)
        val access = MutableStateFlow(InferenceAccessState(route = null))
        val storage = SqliteConversationStore(FixtureDatabaseContext(context))

        init {
            viewModelScope.launch {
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

    private class FixtureDatabaseContext(base: Context) : ContextWrapper(base) {
        override fun getDatabasePath(name: String): File = baseContext.getDatabasePath("openrouter_fixture_$name")

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            baseContext.openOrCreateDatabase("openrouter_fixture_$name", mode, factory)

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            baseContext.openOrCreateDatabase("openrouter_fixture_$name", mode, factory, errorHandler)
    }
}

private fun fixtureNetwork(chain: Interceptor.Chain, mode: String?): Response {
    val request = chain.request()
    check(request.url.host == "openrouter.ai" && request.url.isHttps)
    val path = request.url.encodedPath
    check(request.header("Authorization") == if (path == "/api/v1/models") null else "Bearer $FIXTURE_KEY")
    val json = when (path) {
        "/api/v1/models" -> """
            {"data":[{"id":"$FIXTURE_MODEL","canonical_slug":"$FIXTURE_MODEL","name":"Alder Text Fixture",
             "architecture":{"input_modalities":["text"],"output_modalities":["text"]}}],
             "total_count":1,"links":{"next":null}}
            """
        "/api/v1/providers" -> """{"data":[{"name":"$FIXTURE_PROVIDER_NAME","slug":"$FIXTURE_PROVIDER"}]}"""
        "/api/v1/models/$FIXTURE_MODEL/endpoints" -> """
            {"data":{"id":"$FIXTURE_MODEL","endpoints":[
            {"provider_name":"$FIXTURE_PROVIDER_NAME","tag":"untrusted-tag","context_length":8192,
            "max_completion_tokens":512,"supported_parameters":["max_tokens"]}]}}
            """
        "/api/v1/chat/completions" -> {
            check(request.method == "POST")
            val kind = if (mode == "error") 404 else 200
            return fixtureResponse(request, kind, syntheticBody(chain, mode))
        }
        else -> error("Fixture URL unrecognized")
    }
    check(request.method == "GET")
    return fixtureResponse(request, 200, body("application/json", Buffer().writeUtf8(json)))
}

private fun syntheticBody(chain: Interceptor.Chain, mode: String?): ResponseBody {
    val source = object : Source {
        private var next = 0
        override fun timeout() = Timeout.NONE
        override fun close() = Unit
        override fun read(sink: Buffer, byteCount: Long): Long {
            val text = when (next++) {
                0 -> fixtureChunk("""{"content":"Alder verification"}""")
                1 -> {
                    repeat(if (mode == "slow") 180 else 4) {
                        if (chain.call().isCanceled()) throw IOException("Synthetic request stopped")
                        Thread.sleep(50)
                    }
                    fixtureChunk("""{"content":" reply."}""", "\"stop\"") + "data: [DONE]\n\n"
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

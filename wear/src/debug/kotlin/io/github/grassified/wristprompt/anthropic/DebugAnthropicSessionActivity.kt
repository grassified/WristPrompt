package io.github.grassified.wristprompt.anthropic

import android.content.Intent
import android.os.Bundle
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.Base64
import io.github.grassified.wristprompt.images.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okio.Buffer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.WatchAuthState
import io.github.grassified.wristprompt.openai.*
import io.github.grassified.wristprompt.storage.SecretRecord
import io.github.grassified.wristprompt.ui.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

private class MemoryPreferences : DataStore<Preferences> {
    override val data = MutableStateFlow(emptyPreferences())
    override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
        transform(data.value).also { data.value = it }
}

/** Only fixed responses, an ephemeral vault and a fixed draft. No production graph or user input extras. */
class DebugAnthropicSessionActivity : ComponentActivity() {
    private lateinit var proof: InferenceViewModel

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("draft-fixture", false)) proof.draft("Synthetic single turn")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val owners = ViewModelProvider(this, viewModelFactory {
            initializer { Fixture(ImageFileStore(cacheDir.resolve("a4b-fixture")), ::fixture) }
        })
        val fixture = owners[Fixture::class.java]
        val models = ViewModelProvider(this, viewModelFactory {
            initializer { inference(fixture) }
            initializer { WatchImagesViewModel(fixture.library) { true } }
            initializer {
                val route = checkNotNull(fixture.repository.anthropic)
                AnthropicPicker(route.keys, MemoryPreferences(), route.catalog, fixture.repository).apply {
                    workspace(state.value, "wrkspc_Fixture")
                }
            }
        })
        proof = models[InferenceViewModel::class.java]
        val picker = models[AnthropicPicker::class.java]
        val photos = models[WatchImagesViewModel::class.java]
        setContent {
            WristPromptTheme {
                WearShellContent(WatchAccountState(), WatchAuthState.IDLE, ApiKeyState(), KeySetupStatus.IDLE,
                    false, proof, ConnectionActions({}, {}, {}, {}, {}, {}), initialSurface = Surface.MODELS,
                    nativePicker = picker, photos = photos)
            }
        }
    }

    private class Fixture(val library: ImageFileStore, create: (ImageFileStore) -> ActiveRouteRepository) : ViewModel() {
        val repository = create(library)
        init {
            viewModelScope.launch(Dispatchers.IO) {
                if (library.load().records.isEmpty()) library.importBatch(1) {
                    val bitmap = createBitmap(1280, 960)
                    try {
                        bitmap.eraseColor(0xff008080.toInt())
                        val output = ByteArrayOutputStream()
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                        AndroidImages.normalize(output.toByteArray())
                    } finally { bitmap.recycle() }
                }
            }
        }

        val access = repository.state.map { state ->
            val selection = state.availableSelection
            InferenceAccessState(route = selection?.route, modeRevision = selection?.revision ?: 0)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, InferenceAccessState(route = null))
    }

    private fun fixture(library: ImageFileStore): ActiveRouteRepository {
        val keys = AnthropicKeyRepository(object : SecretRecord {
            private var bytes: ByteArray? = null
            override fun read() = bytes?.copyOf()
            override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
        })
        fun response(request: Request, body: String) = Response.Builder().request(request)
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").header(WORKSPACE, "wrkspc_Fixture")
            .header("Content-Type", if (request.method == "GET") "application/json" else "text/event-stream")
            .body(body.toResponseBody()).build()
        val route = AnthropicTextRoute.synthetic(keys, { req, _ ->
            response(req, """{"data":[{"type":"model","id":"claude-fixture","display_name":"Cedar Fixture",
                "capabilities":{"image_input":{"supported":true}}}],
                "has_more":false,"first_id":"claude-fixture","last_id":"claude-fixture"}""")
        }, { req, _ ->
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            val answer = if ("image/jpeg" in body) {
                val image = runBlocking { library.content(library.images.value.single().id) }
                check(body.contains(Base64.getEncoder().encodeToString(image.image)))
                "Cedar verified JPEG."
            } else "Cedar reply."
            fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
            response(req, event("message_start",
                ""","message":{"id":"msg_a","type":"message","role":"assistant","content":[],"model":"claude-fixture","stop_reason":null}""") +
                event("content_block_start", ""","index":0,"content_block":{"type":"text","text":"$answer"}""") +
                event("content_block_stop", ""","index":0""") +
                event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + event("message_stop"))
        }, validate = { record, content ->
            check(Looper.myLooper() != Looper.getMainLooper())
            AndroidImages.validate(record, content)
        })
        val repository = ActiveRouteRepository(MemoryPreferences(), route) { CredentialMode.CHATGPT_PLAN }
        runBlocking {
            val host = BridgeProtocol.newHostId()
            val binding = keys.prepare("watch", "phone", host)
            keys.ready(binding)
            keys.accept("phone", "watch", host, ProfileProtocol.encode(AnthropicKeyTransfer(binding, "synthetic-a3b")))
            repository.load()
            repository.select(InferenceRoute.ANTHROPIC_API_KEY)
        }
        return repository
    }

    private fun inference(fixture: Fixture): InferenceViewModel {
        val blocked = OkHttpClient.Builder().addInterceptor { error("No OpenAI transport") }.build()
        return InferenceViewModel(fixture.access, InferenceSession({ error("No OpenAI lease") },
            OpenAiProvider(OpenAiHttp(blocked))) { false }, routes = fixture.repository)
    }
}

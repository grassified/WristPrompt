package io.github.grassified.wristprompt.anthropic

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.wear.compose.material3.AppScaffold
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.storage.SecretRecord
import io.github.grassified.wristprompt.ui.AnthropicPickerScreen
import io.github.grassified.wristprompt.ui.WristPromptTheme
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

private val Context.fixtureStore by preferencesDataStore("debug_anthropic_models")

/** Closed fixture. No production vault, user-supplied credentials or network. */
class DebugAnthropicCatalogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val model: AnthropicPicker = viewModel(factory = viewModelFactory {
                initializer { fixture() }
            })
            WristPromptTheme {
                AppScaffold(timeText = {}) { AnthropicPickerScreen(model, ::finish) }
            }
        }
    }

    private fun fixture(): AnthropicPicker {
        val keys = AnthropicKeyRepository(object : SecretRecord {
            private var bytes: ByteArray? = null
            override fun read() = bytes?.copyOf()
            override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
        })
        runBlocking {
            val host = BridgeProtocol.newHostId()
            val binding = keys.prepare("watch", "phone", host)
            keys.ready(binding)
            keys.accept("phone", "watch", host, ProfileProtocol.encode(AnthropicKeyTransfer(binding, "synthetic-a2")))
        }
        val catalog = AnthropicCatalog.synthetic(keys) { request, _ ->
            val first = request.url.queryParameter("after_id") == null
            val name = if (first) "Alder" else "Birch"
            val id = "claude-fixture-${name.lowercase()}"
            val json = """{"data":[{"type":"model","id":"$id","display_name":"$name Fixture"}],
                "first_id":"$id","last_id":"$id","has_more":$first}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("anthropic-workspace-id", "wrkspc_Fixture").body(json.toResponseBody()).build()
        }
        return AnthropicPicker(keys, fixtureStore, catalog).apply { workspace(state.value, "wrkspc_Fixture") }
    }
}

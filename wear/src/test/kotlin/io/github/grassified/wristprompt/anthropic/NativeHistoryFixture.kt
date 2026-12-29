package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.storage.SecretRecord
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Real lease and discovery checks against in-memory fixtures only. */
internal class NativeHistoryFixture {
    val keys = AnthropicKeyRepository(object : SecretRecord {
        private var bytes: ByteArray? = null
        override fun read() = bytes?.copyOf()
        override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
    })
    val lease = runBlocking {
        val host = BridgeProtocol.newHostId()
        val binding = keys.prepare("watch", "phone", host)
        keys.ready(binding)
        keys.accept("phone", "watch", host, ProfileProtocol.encode(AnthropicKeyTransfer(binding, "synthetic")))
        checkNotNull(keys.credential())
    }
    val scope = ReplayScope(lease.owner, lease.generation, "wrkspc_Private", "claude-test", ImageLimits.newId())
    var images = true
    private val catalog = AnthropicCatalog.synthetic(keys) { request, _ ->
        reply(request, """{"data":[{"type":"model","id":"claude-test","display_name":"Test",
            "capabilities":{"image_input":{"supported":$images}}}],"has_more":false,
            "first_id":"claude-test","last_id":"claude-test"}""", "application/json")
    }
    val target by lazy { runBlocking { discover() } }
    suspend fun discover() = AnthropicTarget(RouteSelection(InferenceRoute.ANTHROPIC_API_KEY, 1),
        scope.workspace, catalog.load(lease, scope.workspace).single(), lease)

    fun reply(request: Request, wire: String, type: String = "text/event-stream") =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .header("Content-Type", type).header(WORKSPACE, scope.workspace).body(wire.toResponseBody()).build()
}

internal fun NativeArchive.history(scope: ReplayScope, entry: NativeEntry, rows: List<NativePublication>): NativeConversation {
    val directory = NativeConversation.Directory(this, seal(NativeCatalog(listOf(entry), 2)), 2)
    val iterator = rows.iterator()
    return directory.load(scope, 0, { iterator.next().record }) { rows[it.position].photos.getValue(it) }
}

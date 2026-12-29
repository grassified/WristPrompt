package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.AnthropicKeyLease
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.images.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.Base64
import java.util.Collections

@Serializable
internal data class ReplayScope(
    val owner: String, val generation: Long, val workspace: String, val model: String, val conversation: String,
) {
    init {
        require(BridgeProtocol.isRequestId(owner) && generation > 0 && validWorkspace(workspace))
        require(ImageLimits.validId(conversation))
        AnthropicModel(model)
    }

    override fun toString() = "ReplayScope([redacted])"

    fun matches(lease: AnthropicKeyLease, workspace: String) =
        owner == lease.owner && generation == lease.generation && this.workspace == workspace
}

@Serializable
internal sealed interface AnthropicUserBlock {
    @Serializable @SerialName("text")
    class Text(val text: String) : AnthropicUserBlock

    @Serializable @SerialName("jpeg")
    class Jpeg(val record: LibraryImage) : AnthropicUserBlock
}

/** Resolve independently under the requested conversation, never from a mutable library selection. */
internal class NativeAttachment(val scope: ReplayScope, val record: LibraryImage, val content: ImageContent)

internal class AnthropicAttachments(
    private val validate: (LibraryImage, ImageContent) -> Unit = { record, content -> AndroidImages.validate(record, content) },
    private val resolve: (ReplayScope, String) -> NativeAttachment,
) {
    fun read(scope: ReplayScope, record: LibraryImage): ByteArray = snapshot(scope, record).image

    fun snapshot(scope: ReplayScope, record: LibraryImage): ImageContent = try {
        val found = resolve(scope, record.id)
        require(found.scope == scope && found.record == record)
        val source = found.content
        require(source.image.size == record.imageBytes && source.thumbnail.size == record.thumbBytes)
        val copy = ImageContent(source.image.copyOf(), source.thumbnail.copyOf(), source.width, source.height)
        ImageWire.validateContent(record, copy)
        validate(record, copy)
        // Never hand the encoder an array that a validator can still mutate.
        val frozen = ImageContent(copy.image.copyOf(), copy.thumbnail.copyOf(), copy.width, copy.height)
        ImageWire.validateContent(record, frozen)
        frozen
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw IllegalArgumentException("Invalid native attachment")
    }
}

internal class AnthropicBlockRequest(
    val scope: ReplayScope,
    blocks: List<AnthropicUserBlock>,
    val maxTokens: Int,
    attachments: AnthropicAttachments,
    continuation: NativeContinuation? = null,
    checkActive: () -> Unit = {},
) : AnthropicRequest {
    override val model = AnthropicModel(scope.model)
    override val body: String
    val user: List<AnthropicUserBlock>
    private val hasImages: Boolean
    private val selected = continuation?.model
    val token: Identity

    // The stream retains this receipt, never the body or historical JPEGs.
    class Identity(val appendTarget: NativeAppendTarget?, private val wireHash: String,
        private val imageModel: NativeModel?) {
        fun checkImages() = require(imageModel == null || imageModel.supportsImages)
        fun checkBody(body: String) = require(digest(body.encodeToByteArray()) == wireHash)
    }

    fun eligible(model: NativeModel) = (selected == null || selected === model) &&
        (!hasImages || model.supportsImages)

    fun checkCompletion() {
        token.checkImages()
        token.checkBody(body)
    }

    init {
        require(blocks.size in 1..MAX_BLOCKS)
        user = Collections.unmodifiableList(blocks.toList())
        val history = continuation?.history
        val expected = preflight(scope, user, maxTokens, continuation, checkActive)
        hasImages = user.any { it is AnthropicUserBlock.Jpeg } ||
            history?.exchanges.orEmpty().any { turn -> turn.user.any { it is AnthropicUserBlock.Jpeg } }
        body = render(scope, user, maxTokens, history, checkActive) { exchange, index, record ->
            checkActive()
            val bytes = if (exchange == null) attachments.read(scope, record) else exchange.attachment(index).image
            checkActive()
            Base64.getEncoder().encodeToString(bytes)
        }
        val wire = body.encodeToByteArray()
        require(wire.size == expected)
        token = Identity(history?.appendTarget, digest(wire), selected?.takeIf { hasImages })
        checkActive()
        token.checkImages()
    }

    companion object {
        const val MAX_BLOCKS = 64
        const val MAX_BODY = 4 * 1024 * 1024
        const val OUTPUT_TOKENS = 1024

        private fun render(
            scope: ReplayScope, user: List<AnthropicUserBlock>, maxTokens: Int, history: NativeConversation?,
            checkActive: () -> Unit, data: (NativeExchange?, Int, LibraryImage) -> String,
        ) = buildJsonObject {
            put("model", scope.model)
            put("max_tokens", maxTokens)
            put("stream", true)
            putJsonArray("messages") {
                fun userMessage(blocks: List<AnthropicUserBlock>, exchange: NativeExchange?) = addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        blocks.forEachIndexed { index, block ->
                            addJsonObject {
                                when (block) {
                                    is AnthropicUserBlock.Text -> {
                                        put("type", "text")
                                        put("text", block.text)
                                    }
                                    is AnthropicUserBlock.Jpeg -> {
                                        put("type", "image")
                                        putJsonObject("source") {
                                            put("type", "base64")
                                            put("media_type", "image/jpeg")
                                            put("data", data(exchange, index, block.record))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                for (exchange in history?.exchanges.orEmpty()) {
                    checkActive()
                    userMessage(exchange.user, exchange)
                    addJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") {
                            for (block in exchange.assistant) addJsonObject {
                                put("type", "text")
                                put("text", block.text)
                            }
                        }
                    }
                }
                checkActive()
                userMessage(user, null)
            }
        }.toString()

        fun checkUser(scope: ReplayScope, blocks: List<AnthropicUserBlock>, maxTokens: Int) =
            preflight(scope, blocks, maxTokens, null) {}

        // Count escaped JSON and padded Base64 before reading new files or copying historical images.
        fun preflight(scope: ReplayScope, blocks: List<AnthropicUserBlock>, maxTokens: Int,
            continuation: NativeContinuation?, checkActive: () -> Unit): Int {
            checkActive()
            require(maxTokens in 1..4096)
            val history = continuation?.history
            if (history != null) require(history.summary.scope == scope && maxTokens == OUTPUT_TOKENS)
            var text = 0
            var images = 0
            var encoded = 0
            fun count(parts: List<AnthropicUserBlock>) {
                checkActive()
                require(parts.size in 1..MAX_BLOCKS)
                val ids = mutableSetOf<String>()
                for (block in parts) when (block) {
                    is AnthropicUserBlock.Text -> {
                        require(block.text.length <= 16_384 && block.text.isNotBlank())
                        require(Charsets.UTF_8.newEncoder().canEncode(block.text))
                        text += block.text.encodeToByteArray().size
                        require(text <= 64 * 1024)
                    }
                    is AnthropicUserBlock.Jpeg -> {
                        val record = block.record
                        ImageWire.validate(record)
                        images++
                        require(!record.deleted && ids.add(record.id) && images <= ImageLimits.MAX_BATCH)
                        encoded += 4 * ((record.imageBytes + 2) / 3)
                    }
                }
            }
            for (exchange in history?.exchanges.orEmpty()) count(exchange.user)
            count(blocks)
            if (images > 0 && continuation != null) require(continuation.model.supportsImages)
            val overhead = render(scope, blocks, maxTokens, history, checkActive) { _, _, _ -> "" }
                .encodeToByteArray().size
            require(overhead <= 128 * 1024 && overhead + encoded <= MAX_BODY)
            history?.checkCapacity(blocks, maxTokens)
            checkActive()
            return overhead + encoded
        }
    }
}

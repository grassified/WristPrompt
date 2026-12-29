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
    // Local optimistic write precondition only. A4b sends one turn and always targets a new conversation.
    val appendTarget: NativeAppendTarget? = null,
) : AnthropicRequest {
    override val model = AnthropicModel(scope.model)
    override val body: String
    val user: List<AnthropicUserBlock>
    val token = Any()

    init {
        require(blocks.size in 1..MAX_BLOCKS)
        user = Collections.unmodifiableList(blocks.toList())
        val expected = checkUser(scope, user, maxTokens)
        body = render(scope, user, maxTokens) { Base64.getEncoder().encodeToString(attachments.read(scope, it)) }
        require(body.encodeToByteArray().size == expected)
    }

    companion object {
        const val MAX_BLOCKS = 64
        const val MAX_BODY = 4 * 1024 * 1024

        // Count escaped text, keys and punctuation with empty data before reading any image.
        private fun render(
            scope: ReplayScope, user: List<AnthropicUserBlock>, maxTokens: Int, data: (LibraryImage) -> String,
        ) = buildJsonObject {
            put("model", scope.model)
            put("max_tokens", maxTokens)
            put("stream", true)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        for (block in user) addJsonObject {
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
                                        put("data", data(block.record))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }.toString()

        internal fun checkUser(scope: ReplayScope, blocks: List<AnthropicUserBlock>, maxTokens: Int): Int {
            require(maxTokens in 1..4096)
            require(blocks.size in 1..MAX_BLOCKS)
            val ids = mutableSetOf<String>()
            var text = 0
            var encoded = 0
            for (block in blocks) when (block) {
                is AnthropicUserBlock.Text -> {
                    require(block.text.length <= 16_384 && block.text.isNotBlank())
                    require(Charsets.UTF_8.newEncoder().canEncode(block.text))
                    text += block.text.encodeToByteArray().size
                    require(text <= 64 * 1024)
                }
                is AnthropicUserBlock.Jpeg -> {
                    val record = block.record
                    ImageWire.validate(record)
                    require(!record.deleted && ids.add(record.id) && ids.size <= ImageLimits.MAX_BATCH)
                    encoded += 4 * ((record.imageBytes + 2) / 3)
                }
            }
            val overhead = render(scope, blocks, maxTokens) { "" }.encodeToByteArray().size
            require(overhead <= 128 * 1024 && overhead + encoded <= MAX_BODY)
            return overhead + encoded
        }
    }
}

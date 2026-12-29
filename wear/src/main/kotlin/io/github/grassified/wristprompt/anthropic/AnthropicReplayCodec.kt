package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.images.ImageContent
import io.github.grassified.wristprompt.images.LibraryImage
import io.github.grassified.wristprompt.images.digest
import io.github.grassified.wristprompt.protocol.CheckedJson
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Collections

internal class NativeExchange(
    val scope: ReplayScope,
    val maxTokens: Int,
    val user: List<AnthropicUserBlock>,
    val assistant: List<AnthropicTextBlock>,
    private val snapshots: Map<Int, ImageContent>,
) {
    fun attachment(block: Int): ImageContent {
        val file = snapshots.getValue(block)
        return ImageContent(file.image.copyOf(), file.thumbnail.copyOf(), file.width, file.height)
    }
}

/** One complete turn per record. No display text, credentials or materialized image data. */
internal object AnthropicReplayCodec {
    internal const val MAX_BYTES = 512 * 1024
    private val json = Json { encodeDefaults = true }

    @Serializable
    private class Record(
        val scope: ReplayScope,
        val maxTokens: Int,
        val user: List<AnthropicUserBlock>,
        val assistantTextBlocks: List<String>,
        val version: Int = 1,
        val provider: String = "anthropic",
        val route: String = InferenceRoute.ANTHROPIC_API_KEY.name,
        val policy: Int = ANTHROPIC_BILLING_POLICY,
        val api: String = AnthropicMessages.VERSION,
        val stop: String = "end_turn",
    )

    // A nonblank one-byte assistant block is the smallest possible completed exchange.
    fun minimumBytes(scope: ReplayScope, user: List<AnthropicUserBlock>, tokens: Int) =
        canonical(Record(scope, tokens, user, listOf("x"))).size

    fun encode(request: AnthropicBlockRequest, result: AnthropicResult): ByteArray {
        val completed = AnthropicStream.requireCompletion(request, result)
        val record = Record(request.scope, request.maxTokens, request.user, completed.blocks.map { it.text })
        checkOutput(record.assistantTextBlocks)
        require(completed.text == record.assistantTextBlocks.joinToString(""))
        return canonical(record)
    }

    private fun checkOutput(blocks: List<String>) {
        require(blocks.size in 1..AnthropicBlockRequest.MAX_BLOCKS)
        var remaining = 64 * 1024
        for (text in blocks) {
            require(text.length <= remaining && text.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(text))
            remaining -= text.length
        }
    }

    // Detect accidental corruption. The archive must independently authenticate its records.
    private fun canonical(record: Record): ByteArray {
        val payload = json.encodeToString(record).encodeToByteArray()
        require(payload.size + 65 <= MAX_BYTES)
        return (digest(payload) + "\n").encodeToByteArray() + payload
    }

    fun decode(expected: ReplayScope, bytes: ByteArray, attachments: AnthropicAttachments): NativeExchange =
        decode(expected, bytes) { _, _ -> attachments }

    fun decode(expected: ReplayScope, bytes: ByteArray,
        sourceFor: (Int, LibraryImage) -> AnthropicAttachments): NativeExchange = try {
        require(bytes.size in 66..MAX_BYTES)
        val snapshot = bytes.copyOf()
        val payload = snapshot.copyOfRange(65, snapshot.size)
        require(snapshot.decodeToString(0, 65) == digest(payload) + "\n")
        val source = payload.decodeToString(throwOnInvalidSequence = true)
        CheckedJson(source, maxStringChars = 64 * 1024).validate()
        val record = json.decodeFromString<Record>(source)
        // Rebuild with trusted constants. Reject aliases, duplicate keys, omissions and foreign policy.
        val trusted = Record(expected, record.maxTokens, record.user, record.assistantTextBlocks)
        require(canonical(trusted).contentEquals(snapshot))
        checkOutput(record.assistantTextBlocks)
        AnthropicBlockRequest.checkUser(expected, record.user, record.maxTokens)
        val files = mutableMapOf<Int, ImageContent>()
        record.user.forEachIndexed { index, block ->
            if (block is AnthropicUserBlock.Jpeg) {
                files[index] = sourceFor(index, block.record).snapshot(expected, block.record)
            }
        }
        NativeExchange(expected, record.maxTokens, Collections.unmodifiableList(record.user),
            Collections.unmodifiableList(record.assistantTextBlocks.map(::AnthropicTextBlock)), files)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw IllegalArgumentException("Invalid native replay")
    }
}

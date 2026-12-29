package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicProblem.*
import io.github.grassified.wristprompt.protocol.BoundedSseDecoder
import io.github.grassified.wristprompt.protocol.DecodeFailure
import io.github.grassified.wristprompt.protocol.DecodeProblem
import io.github.grassified.wristprompt.protocol.decodeStreamObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class AnthropicTextBlock(val text: String)

internal sealed interface AnthropicResult {
    sealed interface Completed : AnthropicResult {
        val text: String
        val blocks: List<AnthropicTextBlock>
    }
    class Incomplete(val problem: AnthropicProblem, val partialText: String) : AnthropicResult
}

private class Rejected(val problem: AnthropicProblem) : Exception()
private fun reject(problem: AnthropicProblem = MALFORMED): Nothing = throw Rejected(problem)
private fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: reject()
private fun JsonObject.string(key: String) =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: reject()

/** One serialized reader per request. Stop reading on false. Only clean EOF can commit. */
internal class AnthropicStream private constructor(
    private val model: AnthropicModel,
    private val owner: Job,
    private val token: Any?,
) {
    constructor(model: AnthropicModel, owner: Job) : this(model, owner, null)
    constructor(request: AnthropicRequest, owner: Job) :
        this(request.model, owner, (request as? AnthropicBlockRequest)?.token)

    private class Verified(
        override val text: String,
        override val blocks: List<AnthropicTextBlock>,
        val token: Any?,
    ) : AnthropicResult.Completed

    companion object {
        fun requireCompletion(request: AnthropicBlockRequest, result: AnthropicResult): AnthropicResult.Completed {
            require(result is Verified && result.token === request.token)
            request.checkCompletion()
            return result
        }
    }

    private enum class Phase { START, BETWEEN, TEXT, DELTA, STOPPED }

    private val decoder = BoundedSseDecoder()
    private val text = StringBuilder()
    private var phase = Phase.START
    private val blocks = mutableListOf<AnthropicTextBlock>()
    private var blockStart = 0
    private var previewed = 0

    private var reason: String? = null
    private var failure: AnthropicProblem? = null
    private var closed = false

    fun takePreviewDelta(): String = text.substring(previewed).also { previewed = text.length }

    fun feed(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset): Boolean {
        check(!closed)
        require(offset in 0..bytes.size && count in 0..bytes.size - offset)
        if (failure == null) decode {
            decoder.feed(bytes, offset, offset + count, owner::ensureActive, ::accept)
        }
        return failure == null
    }

    fun finish(transportInterrupted: Boolean = false): AnthropicResult {
        check(!closed)
        closed = true
        if (failure == null && !transportInterrupted) decode { decoder.end(owner::ensureActive, ::accept) }
        val output = text.toString()
        text.clear()
        val problem = when {
            owner.isCancelled -> CANCELLED
            failure != null -> failure
            transportInterrupted -> CHECK_CONNECTION
            phase != Phase.STOPPED -> INTERRUPTED
            reason == "max_tokens" || reason == "model_context_window_exceeded" -> TRUNCATED
            reason == "refusal" -> REFUSED
            reason != "end_turn" -> UNSUPPORTED
            output.isBlank() -> EMPTY
            else -> null
        }
        return if (problem == null) Verified(output, java.util.Collections.unmodifiableList(blocks.toList()), token)
        else AnthropicResult.Incomplete(problem, output)
    }

    private inline fun decode(read: () -> Unit) {
        try {
            owner.ensureActive()
            read()
            owner.ensureActive()
        } catch (_: CancellationException) {
            failure = CANCELLED
        } catch (e: Rejected) {
            failure = e.problem
        } catch (e: DecodeFailure) {
            failure = when (e.problem) {
                DecodeProblem.INTERRUPTED -> INTERRUPTED
                DecodeProblem.INVALID_UTF8, DecodeProblem.MALFORMED -> MALFORMED
                else -> LIMIT
            }
        }
    }

    private fun accept(event: String?, payload: String) {
        if (phase == Phase.STOPPED) reject()
        val data = decodeStreamObject(payload)
        if (event != data.string("type")) reject()
        if (event != "error" && "error" in data) reject()
        when (event) {
            "ping" -> Unit
            "error" -> reject(AnthropicProblem.provider(data.obj("error").string("type")))
            "message_start" -> {
                if (phase != Phase.START) reject()
                val message = data.obj("message")
                if (message.string("model") != model.id) reject(MODEL_MISMATCH)
                checkStopSequence(message)
                if (message.string("role") != "assistant" || message.string("type") != "message" ||
                    message.string("id").isBlank() || message["content"] != JsonArray(emptyList()) ||
                    message["stop_reason"] != JsonNull
                ) reject()
                phase = Phase.BETWEEN
            }
            "content_block_start" -> {
                checkBlock(data, Phase.BETWEEN)
                val block = data.obj("content_block")
                if (block.string("type") != "text") reject(UNSUPPORTED)
                if (block["citations"] !in listOf(null, JsonNull, JsonArray(emptyList()))) reject(UNSUPPORTED)
                append(block.string("text"))
                phase = Phase.TEXT
            }
            "content_block_delta" -> {
                checkBlock(data, Phase.TEXT)
                val delta = data.obj("delta")
                if (delta.string("type") != "text_delta") reject(UNSUPPORTED)
                append(delta.string("text"))
            }
            "content_block_stop" -> {
                checkBlock(data, Phase.TEXT)
                if ("incomplete" in data && data["incomplete"] != JsonPrimitive(false)) reject(INTERRUPTED)
                blocks.add(AnthropicTextBlock(text.substring(blockStart)))
                blockStart = text.length
                phase = Phase.BETWEEN
            }
            "message_delta" -> {
                if (phase != Phase.BETWEEN && phase != Phase.DELTA) reject()
                val delta = data.obj("delta")
                if ("model" in delta && delta.string("model") != model.id) reject(MODEL_MISMATCH)
                if ("content" in delta || "role" in delta || "id" in delta) reject(UNSUPPORTED)
                checkStopSequence(delta)
                if ("stop_reason" in delta && delta["stop_reason"] != JsonNull) {
                    if (reason != null) reject()
                    reason = delta.string("stop_reason")
                }
                phase = Phase.DELTA
            }
            "message_stop" -> {
                if (phase != Phase.DELTA || reason == null) reject()
                phase = Phase.STOPPED
            }
            else -> reject(UNSUPPORTED)
        }
    }

    // A0 never sends stop_sequences. A match cannot accompany a valid end_turn.
    private fun checkStopSequence(fields: JsonObject) {
        if ("stop_sequence" in fields && fields["stop_sequence"] != JsonNull) reject()
    }

    private fun checkBlock(data: JsonObject, expected: Phase) {
        if (phase != expected || data["index"] != JsonPrimitive(blocks.size)) reject()
    }

    private fun append(value: String) {
        if (text.length + value.length > 64 * 1024) reject(LIMIT)
        text.append(value)
    }
}

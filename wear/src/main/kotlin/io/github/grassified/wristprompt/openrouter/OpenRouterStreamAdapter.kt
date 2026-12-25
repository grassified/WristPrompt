package io.github.grassified.wristprompt.openrouter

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
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal const val OPENROUTER_MAX_OUTPUT_CHARS = 64 * 1024
private const val MAX_IDENTITY_CHARS = 256

internal enum class OpenRouterStreamEnd { EOF, CANCELLED, NETWORK_INTERRUPTION, HTTP_ERROR }

internal enum class OpenRouterStreamProblem {
    CANCELLED, NETWORK_INTERRUPTION, HTTP_ERROR, PROVIDER_ERROR, INTERRUPTED,
    INVALID_TRANSITION, INVALID_UTF8, MALFORMED, INVALID_IDENTITY, UNSUPPORTED_CHOICE,
    UNSUPPORTED_OUTPUT, LENGTH, CONTENT_FILTER, INVALID_FINISH, EMPTY_OUTPUT,
    LINE_LIMIT, FRAME_LIMIT, STREAM_LIMIT, EVENT_LIMIT, JSON_DEPTH_LIMIT, JSON_VALUE_LIMIT,
    JSON_STRING_LIMIT, OUTPUT_LIMIT,
}

internal sealed interface OpenRouterStreamResult {
    class Completed(val text: String) : OpenRouterStreamResult
    class Incomplete(val problem: OpenRouterStreamProblem, val partialText: String) : OpenRouterStreamResult
}

internal class OpenRouterStreamFailure(val problem: OpenRouterStreamProblem) : Exception()
internal fun streamFailure(problem: OpenRouterStreamProblem): Nothing = throw OpenRouterStreamFailure(problem)
internal fun malformedStream(): Nothing = streamFailure(OpenRouterStreamProblem.MALFORMED)

/**
 * Serialized by the caller, which supplies the existing session Job and owns the transport.
 * A rejected feed asks the caller to stop reading. Only finish(EOF) can return completed text.
 */
internal class OpenRouterStreamAdapter(
    private val expectedModel: String,
    private val owner: Job,
    private val expectedProviders: Set<String> = emptySet(),
    private val requireSharedBilling: Boolean = false,
) {
    init {
        require(expectedModel.validIdentity() && expectedModel.none(Char::isWhitespace))
    }

    private enum class Phase { TEXT, STOP, ACCOUNTING, DONE }

    private val decoder = BoundedSseDecoder()
    private val text = StringBuilder()
    private var phase = Phase.TEXT
    private var responseId: String? = null
    private var reportedProvider: String? = null
    private var nativeStop: String? = null
    private var problem: OpenRouterStreamProblem? = null
    private var closed = false

    /** Ephemeral progress for coalesced display while a body is still being read. */
    fun previewText(): String = text.toString()

    fun feed(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset): Boolean {
        check(!closed)
        require(offset in 0..bytes.size && count in 0..bytes.size - offset)
        owner.ensureActive()
        if (problem != null) return false
        return try {
            decoder.feed(bytes, offset, offset + count, owner::ensureActive, ::accept)
            owner.ensureActive()
            true
        } catch (failure: DecodeFailure) {
            problem = failure.asRouterProblem()
            false
        } catch (failure: OpenRouterStreamFailure) {
            problem = failure.problem
            false
        }
    }

    fun finish(end: OpenRouterStreamEnd): OpenRouterStreamResult {
        check(!closed)
        closed = true
        val failure = when {
            owner.isCancelled || end == OpenRouterStreamEnd.CANCELLED -> OpenRouterStreamProblem.CANCELLED
            end == OpenRouterStreamEnd.HTTP_ERROR -> OpenRouterStreamProblem.HTTP_ERROR
            problem != null -> problem
            end == OpenRouterStreamEnd.NETWORK_INTERRUPTION -> OpenRouterStreamProblem.NETWORK_INTERRUPTION
            else -> finishBody()
        }
        val output = text.toString()
        text.clear()
        return when {
            owner.isCancelled -> OpenRouterStreamResult.Incomplete(OpenRouterStreamProblem.CANCELLED, output)
            failure != null -> OpenRouterStreamResult.Incomplete(failure, output)
            else -> OpenRouterStreamResult.Completed(output)
        }
    }

    private fun finishBody(): OpenRouterStreamProblem? = try {
        owner.ensureActive()
        decoder.end(owner::ensureActive, ::accept)
        when {
            phase != Phase.DONE -> OpenRouterStreamProblem.INTERRUPTED
            text.isBlank() -> OpenRouterStreamProblem.EMPTY_OUTPUT
            else -> null
        }
    } catch (failure: OpenRouterStreamFailure) {
        failure.problem
    } catch (failure: DecodeFailure) {
        failure.asRouterProblem()
    } catch (_: CancellationException) {
        OpenRouterStreamProblem.CANCELLED
    }

    private fun accept(event: String?, payload: String) {
        if (phase == Phase.DONE) invalidTransition()
        if (payload == "[DONE]") {
            if (!event.isNullOrEmpty() && event != "message") invalidTransition()
            if (phase != Phase.STOP && phase != Phase.ACCOUNTING) invalidTransition()
            phase = Phase.DONE
            return
        }

        val chunk = decodeStreamObject(payload)
        rejectStructuredError(chunk)
        if (!event.isNullOrEmpty() && event != "message") malformedStream()
        if (chunk.keys.any { it !in CHUNK_FIELDS }) streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
        checkIdentity(chunk)

        val choices = chunk["choices"] as? JsonArray ?: malformedStream()
        if (choices.size != 1) streamFailure(OpenRouterStreamProblem.UNSUPPORTED_CHOICE)
        val choice = choices.single() as? JsonObject ?: malformedStream()
        if (choice.numberOrNull("index") != 0L) streamFailure(OpenRouterStreamProblem.UNSUPPORTED_CHOICE)
        rejectStructuredError(choice)
        if (choice.keys.any { it !in CHOICE_FIELDS }) streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
        val finish = choice.textOrNull("finish_reason")
        if (finish == "error") streamFailure(OpenRouterStreamProblem.PROVIDER_ERROR)
        val nativeFinish = choice.textOrNull("native_finish_reason")
        val delta = choice.objectOrNull("delta") ?: malformedStream()
        val content = textDelta(delta)
        val usage = chunk.objectOrNull("usage")
        if (usage != null) {
            checkUsage(usage)
            if (requireSharedBilling) {
                val byok = usage["is_byok"]
                if (byok != null && byok != JsonNull && byok != JsonPrimitive(false)) {
                    streamFailure(OpenRouterStreamProblem.INVALID_IDENTITY)
                }
            }
        }

        when (phase) {
            Phase.TEXT -> acceptText(content, finish, nativeFinish, usage != null)
            Phase.STOP -> {
                if (usage == null || !content.isNullOrEmpty() || finish != "stop" || nativeFinish != nativeStop) {
                    invalidTransition()
                }
                phase = Phase.ACCOUNTING
            }
            Phase.ACCOUNTING, Phase.DONE -> invalidTransition()
        }
    }

    private fun acceptText(content: String?, finish: String?, nativeFinish: String?, accounting: Boolean) {
        when (finish) {
            null -> if (nativeFinish != null || accounting) invalidTransition()
            "stop" -> {
                if (accounting && !content.isNullOrEmpty()) invalidTransition()
                nativeStop = nativeFinish
                phase = if (accounting) Phase.ACCOUNTING else Phase.STOP
            }
            "length" -> streamFailure(OpenRouterStreamProblem.LENGTH)
            "content_filter" -> streamFailure(OpenRouterStreamProblem.CONTENT_FILTER)
            "tool_calls", "function_call" -> streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
            else -> streamFailure(OpenRouterStreamProblem.INVALID_FINISH)
        }
        if (content != null) {
            if (text.length + content.length > OPENROUTER_MAX_OUTPUT_CHARS) {
                streamFailure(OpenRouterStreamProblem.OUTPUT_LIMIT)
            }
            owner.ensureActive()
            text.append(content)
        }
    }

    private fun checkIdentity(chunk: JsonObject) {
        if (chunk.textOrNull("object") != "chat.completion.chunk") malformedStream()
        val model = chunk.textOrNull("model")
        val id = chunk.textOrNull("id")
        val provider = chunk.textOrNull("provider")
        if (model != expectedModel || id == null || !id.validIdentity() || id.any(Char::isWhitespace) ||
            (responseId != null && responseId != id) ||
            (provider != null && (!provider.validIdentity() ||
                (expectedProviders.isNotEmpty() && provider !in expectedProviders) ||
                (reportedProvider != null && provider != reportedProvider)))
        ) streamFailure(OpenRouterStreamProblem.INVALID_IDENTITY)
        responseId = id
        if (provider != null) reportedProvider = provider
    }

    private companion object {
        val CHUNK_FIELDS = setOf(
            "object", "created", "id", "model", "provider", "system_fingerprint", "service_tier",
            "openrouter_metadata", "choices", "usage", "error",
        )
        val CHOICE_FIELDS = setOf("index", "delta", "finish_reason", "native_finish_reason", "logprobs")
        val EMPTY_STRING_FIELDS = setOf("reasoning", "reasoning_content", "refusal")
        val EMPTY_ARRAY_FIELDS = setOf("tool_calls", "reasoning_details", "images", "annotations")

        fun String.validIdentity(): Boolean =
            isNotBlank() && length <= MAX_IDENTITY_CHARS && this == trim() && none(Char::isISOControl)

        fun invalidTransition(): Nothing = streamFailure(OpenRouterStreamProblem.INVALID_TRANSITION)

        fun textDelta(delta: JsonObject): String? {
            val role = delta.textOrNull("role")
            if (role != null && role != "assistant") streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
            for ((key, value) in delta) {
                val allowed = when {
                    key == "content" || key == "role" -> true
                    key in EMPTY_STRING_FIELDS -> value == JsonNull || (value is JsonPrimitive && value.isString && value.content.isEmpty())
                    key in EMPTY_ARRAY_FIELDS -> value == JsonNull || (value is JsonArray && value.isEmpty())
                    key == "audio" || key == "function_call" -> value == JsonNull
                    else -> false
                }
                if (!allowed) streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
            }
            return delta.textOrNull("content")
        }

        fun rejectStructuredError(container: JsonObject) {
            if ("error" !in container) return
            val error = container.objectOrNull("error") ?: malformedStream()
            val code = error.numberOrNull("code") ?: malformedStream()
            if (code !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() || error.textOrNull("message") == null) {
                malformedStream()
            }
            if ("metadata" in error) {
                val metadata = error.objectOrNull("metadata") ?: malformedStream()
                if (metadata.textOrNull("error_type") == null ||
                    ("provider_code" in metadata && metadata.textOrNull("provider_code") == null)
                ) malformedStream()
            }
            streamFailure(OpenRouterStreamProblem.PROVIDER_ERROR)
        }

        fun checkUsage(usage: JsonObject) {
            if ((usage.numberOrNull("total_tokens") ?: -1) < 0) malformedStream()
            for (key in listOf("prompt_tokens", "completion_tokens")) {
                if ((usage.numberOrNull(key) ?: 0) < 0) malformedStream()
            }
            usage["cost"]?.takeUnless { it == JsonNull }?.let { value ->
                val cost = (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                if (cost == null || !cost.isFinite() || cost < 0) malformedStream()
            }
            usage.objectOrNull("server_tool_use_details")?.let { details ->
                for (key in listOf("tool_calls_requested", "tool_calls_executed", "web_search_requests")) {
                    val count = details.numberOrNull(key) ?: continue
                    if (count < 0) malformedStream()
                    if (count > 0) streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
                }
            }
            if (usage.objectOrNull("deferred_tools_details") != null) {
                streamFailure(OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
            }
        }
    }
}

private fun JsonObject.textOrNull(key: String): String? = when (val value = get(key)) {
    null, JsonNull -> null
    is JsonPrimitive -> value.takeIf { it.isString }?.content ?: malformedStream()
    else -> malformedStream()
}

private fun JsonObject.numberOrNull(key: String): Long? = when (val value = get(key)) {
    null, JsonNull -> null
    is JsonPrimitive -> value.takeUnless { it.isString }?.longOrNull ?: malformedStream()
    else -> malformedStream()
}

private fun JsonObject.objectOrNull(key: String): JsonObject? = when (val value = get(key)) {
    null, JsonNull -> null
    is JsonObject -> value
    else -> malformedStream()
}

private fun DecodeFailure.asRouterProblem() = when (problem) {
    DecodeProblem.LINE_LIMIT -> OpenRouterStreamProblem.LINE_LIMIT
    DecodeProblem.FRAME_LIMIT -> OpenRouterStreamProblem.FRAME_LIMIT
    DecodeProblem.STREAM_LIMIT -> OpenRouterStreamProblem.STREAM_LIMIT
    DecodeProblem.EVENT_LIMIT -> OpenRouterStreamProblem.EVENT_LIMIT
    DecodeProblem.INVALID_UTF8 -> OpenRouterStreamProblem.INVALID_UTF8
    DecodeProblem.INTERRUPTED -> OpenRouterStreamProblem.INTERRUPTED
    DecodeProblem.JSON_DEPTH_LIMIT -> OpenRouterStreamProblem.JSON_DEPTH_LIMIT
    DecodeProblem.JSON_VALUE_LIMIT -> OpenRouterStreamProblem.JSON_VALUE_LIMIT
    DecodeProblem.JSON_STRING_LIMIT -> OpenRouterStreamProblem.JSON_STRING_LIMIT
    DecodeProblem.MALFORMED -> OpenRouterStreamProblem.MALFORMED
}

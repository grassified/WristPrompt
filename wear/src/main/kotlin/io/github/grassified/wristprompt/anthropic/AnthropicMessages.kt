package io.github.grassified.wristprompt.anthropic

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class AnthropicModel(val id: String) {
    init {
        require(id.length <= 128 && Regex("claude-[a-z0-9]+(?:[.-][a-z0-9]+)*").matches(id))
    }
}

/** Native, text-only history. Legacy request input only, never accepted as a replay record. */
internal class AnthropicExchange(val user: String, val assistant: String)

internal sealed interface AnthropicRequest {
    val model: AnthropicModel
    val body: String
}

internal class AnthropicMessages(
    override val model: AnthropicModel,
    prompt: String,
    maxTokens: Int,
    history: List<AnthropicExchange> = emptyList(),
    system: String? = null,
) : AnthropicRequest {
    override val body: String

    init {
        require(maxTokens in 1..4096 && history.size <= 32)
        var remaining = 64 * 1024
        fun checked(value: String): String {
            require(value.length <= 16_384 && value.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(value))
            remaining -= value.encodeToByteArray().size
            require(remaining >= 0)
            return value
        }
        fun message(role: String, text: String) = buildJsonObject {
            put("role", role)
            put("content", checked(text))
        }
        body = buildJsonObject {
            put("model", model.id)
            put("max_tokens", maxTokens)
            put("stream", true)
            if (system != null) put("system", checked(system))
            put("messages", buildJsonArray {
                for (exchange in history) {
                    add(message("user", exchange.user))
                    add(message("assistant", exchange.assistant))
                }
                add(message("user", prompt))
            })
        }.toString()
        require(body.encodeToByteArray().size <= 128 * 1024)
    }

    companion object {
        const val PATH = "/v1/messages"
        const val VERSION = "2026-10-21"
    }
}

internal enum class AnthropicProblem {
    CHECK_STORAGE, CHECK_KEY, CHECK_BILLING, CHECK_ACCESS, CHECK_LIMITS_OR_WAIT, SERVICE_BUSY,
    CHECK_CONNECTION, CHECK_REQUEST, PROVIDER_ERROR, CANCELLED, INTERRUPTED,
    MALFORMED, MODEL_MISMATCH, UNSUPPORTED, LIMIT, TRUNCATED, REFUSED, EMPTY;

    companion object {
        fun http(status: Int) = when (status) {
            401 -> CHECK_KEY
            402 -> CHECK_BILLING
            403 -> CHECK_ACCESS
            429 -> CHECK_LIMITS_OR_WAIT
            408, 504 -> CHECK_CONNECTION
            in 500..599 -> SERVICE_BUSY
            in 400..499 -> CHECK_REQUEST
            else -> PROVIDER_ERROR
        }

        fun provider(type: String) = when (type) {
            "authentication_error" -> CHECK_KEY
            "billing_error" -> CHECK_BILLING
            "permission_error" -> CHECK_ACCESS
            "rate_limit_error" -> CHECK_LIMITS_OR_WAIT
            "overloaded_error", "api_error" -> SERVICE_BUSY
            "timeout_error" -> CHECK_CONNECTION
            "invalid_request_error", "not_found_error", "request_too_large" -> CHECK_REQUEST
            else -> PROVIDER_ERROR
        }
    }
}

package io.github.grassified.wristprompt.storage

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.openai.ContentPart
import io.github.grassified.wristprompt.openai.ConversationSnapshot
import io.github.grassified.wristprompt.openrouter.OPENROUTER_BILLING_POLICY
import io.github.grassified.wristprompt.openrouter.OPENROUTER_POLICY_VERSION
import io.github.grassified.wristprompt.openrouter.isBaseOpenRouterProvider
import io.github.grassified.wristprompt.openrouter.isConcreteOpenRouterModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class OpenRouterReplayBinding(val upstream: String, val policy: Int = OPENROUTER_POLICY_VERSION,
    val billing: String = OPENROUTER_BILLING_POLICY)

internal object OpenRouterReplayCodec {
    const val PROVIDER = "openrouter"
    const val FORMAT = "openrouter_chat_completions_v1"
    private const val VERSION = 1
    val route = InferenceRoute.OPENROUTER_API_KEY.name

    fun supports(key: ConversationKey) =
        key.route == route && key.provider == PROVIDER && key.replayFormat == FORMAT && isConcreteOpenRouterModel(key.model)

    fun encode(entry: ConversationEntry): String {
        val binding = requireNotNull(entry.openRouterBinding)
        validate(entry.key, entry.snapshot, binding)
        return buildJsonObject {
            put("version", VERSION)
            put("policy", binding.policy)
            put("billing", binding.billing)
            put("upstream", binding.upstream)
            put("model", entry.model)
            put("messages", JsonArray(entry.snapshot.replay))
        }.toString()
    }

    fun decode(key: ConversationKey, display: ConversationSnapshot, replay: JsonObject): Pair<ConversationSnapshot, OpenRouterReplayBinding> {
        require(replay.keys == setOf("version", "policy", "billing", "upstream", "model", "messages"))
        require(replay["version"] == JsonPrimitive(VERSION) && replay["policy"] == JsonPrimitive(OPENROUTER_POLICY_VERSION))
        require(replay["model"] == JsonPrimitive(key.model) && replay["billing"] == JsonPrimitive(OPENROUTER_BILLING_POLICY))
        val upstream = replay["upstream"] as? JsonPrimitive ?: error("Invalid upstream")
        require(upstream.isString)
        val binding = OpenRouterReplayBinding(upstream.content)
        val messages = replay["messages"] as? JsonArray ?: error("Invalid messages")
        val snapshot = display.copy(replay = messages.map { it as? JsonObject ?: error("Invalid message") })
        validate(key, snapshot, binding)
        return snapshot to binding
    }

    fun validate(key: ConversationKey, snapshot: ConversationSnapshot, binding: OpenRouterReplayBinding) {
        require(supports(key) && isBaseOpenRouterProvider(binding.upstream) &&
            binding.policy == OPENROUTER_POLICY_VERSION && binding.billing == OPENROUTER_BILLING_POLICY)
        snapshot.validateDisplay()
        require(snapshot.configuration.controls.isEmpty() && snapshot.partial.isEmpty())
        require(snapshot.terminal == "COMPLETED" && snapshot.messages.isNotEmpty())
        require(snapshot.messages.size == snapshot.replay.size)
        for ((message, item) in snapshot.messages.zip(snapshot.replay)) {
            val text = message.parts.singleOrNull() as? ContentPart.Text ?: error("Invalid text replay")
            require(message.status == "COMPLETED" && text.text.isNotBlank())
            require(item.keys == setOf("role", "content") && item["role"] == JsonPrimitive(message.role.lowercase()) &&
                item["content"] == JsonPrimitive(text.text))
        }
    }
}

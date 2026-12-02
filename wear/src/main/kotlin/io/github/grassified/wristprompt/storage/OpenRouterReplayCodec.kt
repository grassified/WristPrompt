package io.github.grassified.wristprompt.storage

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.openai.ContentPart
import io.github.grassified.wristprompt.openai.ConversationSnapshot
import io.github.grassified.wristprompt.openai.ImageInput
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
    // Keep the SQLite format key stable; the independently versioned envelope distinguishes image replay.
    private const val TEXT_VERSION = 1
    private const val IMAGE_VERSION = 2
    val route = InferenceRoute.OPENROUTER_API_KEY.name

    fun supports(key: ConversationKey) =
        key.route == route && key.provider == PROVIDER && key.replayFormat == FORMAT && isConcreteOpenRouterModel(key.model)

    fun encode(entry: ConversationEntry): String {
        val binding = requireNotNull(entry.openRouterBinding)
        validate(entry.key, entry.snapshot, binding)
        return buildJsonObject {
            put("version", version(entry.snapshot))
            put("policy", binding.policy)
            put("billing", binding.billing)
            put("upstream", binding.upstream)
            put("model", entry.model)
            put("messages", JsonArray(entry.snapshot.replay))
        }.toString()
    }

    fun decode(key: ConversationKey, display: ConversationSnapshot, replay: JsonObject): Pair<ConversationSnapshot, OpenRouterReplayBinding> {
        require(replay.keys == setOf("version", "policy", "billing", "upstream", "model", "messages"))
        require(replay["version"] == JsonPrimitive(version(display)) &&
            replay["policy"] == JsonPrimitive(OPENROUTER_POLICY_VERSION))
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
        validateBinding(key, binding)
        snapshot.validateDisplay()
        require(snapshot.configuration.controls.isEmpty() && snapshot.partial.isEmpty())
        require(snapshot.terminal == "COMPLETED" && snapshot.messages.isNotEmpty())
        require(snapshot.messages.size == snapshot.replay.size)
        var imageCount = 0
        for ((message, item) in snapshot.messages.zip(snapshot.replay)) {
            val text = message.parts.first() as? ContentPart.Text ?: error("Invalid replay")
            require(message.status == "COMPLETED" && text.text.isNotBlank())
            if (message.parts.size == 1) {
                require(item.keys == setOf("role", "content") && item["role"] == JsonPrimitive(message.role.lowercase()) &&
                    item["content"] == JsonPrimitive(text.text))
            } else {
                require(message.role == "USER")
                val ids = message.parts.drop(1).map {
                    (it as? ContentPart.ImageAttachment ?: error("Invalid attachment replay")).attachmentId
                }
                require(item == ImageInput.user(text.text, ids))
                imageCount += ids.size
            }
        }
        require(imageCount <= ImageInput.MAX_REQUEST_IMAGES)
    }

    fun validateReservation(key: ConversationKey, snapshot: ConversationSnapshot, binding: OpenRouterReplayBinding) {
        validateBinding(key, binding)
        snapshot.validateDisplay()
        require(snapshot.replay.isEmpty() && snapshot.messages.all { it.status == "EXCLUDED" } &&
            snapshot.configuration.controls.isEmpty())
    }

    private fun validateBinding(key: ConversationKey, binding: OpenRouterReplayBinding) {
        require(supports(key) && isBaseOpenRouterProvider(binding.upstream) &&
            binding.policy == OPENROUTER_POLICY_VERSION && binding.billing == OPENROUTER_BILLING_POLICY)
    }

    private fun version(snapshot: ConversationSnapshot) =
        if (snapshot.messages.any { message -> message.parts.any { it is ContentPart.ImageAttachment } }) IMAGE_VERSION
        else TEXT_VERSION
}

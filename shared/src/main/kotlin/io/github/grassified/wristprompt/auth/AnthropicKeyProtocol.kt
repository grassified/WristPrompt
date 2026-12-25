package io.github.grassified.wristprompt.auth

import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import io.github.grassified.wristprompt.bridge.SafeDiagnostics
import kotlinx.serialization.Serializable

@Serializable
internal data class AnthropicKeyBinding(
    val provider: String,
    val billing: String,
    val version: Int,
    val watchNode: String,
    val phoneNode: String,
    val hostId: String,
    val requestId: String,
    val transferId: String,
    val generation: Long,
    val issuedAt: Long,
    val expiresAt: Long,
) {
    override fun toString() = SafeDiagnostics.REDACTED
}

@Serializable
internal data class AnthropicKeyStart(val start: AnthropicKeyBinding) {
    override fun toString() = SafeDiagnostics.REDACTED
}

@Serializable
internal data class AnthropicKeyReady(val ready: AnthropicKeyBinding) {
    override fun toString() = SafeDiagnostics.REDACTED
}

@Serializable
internal data class AnthropicKeyTransfer(val binding: AnthropicKeyBinding, val key: String) {
    override fun toString() = SafeDiagnostics.REDACTED
}

@Serializable
internal data class AnthropicKeyAck(val committed: AnthropicKeyBinding) {
    override fun toString() = SafeDiagnostics.REDACTED
}

internal object AnthropicKeyProtocol {
    const val PROVIDER = "anthropic"
    // Credential billing identity only. Never register this as a selectable inference route in A1.
    const val BILLING = "ANTHROPIC_API_KEY"
    const val VERSION = 1
    const val MOBILE_CAPABILITY = "wristprompt_mobile_anthropic_key_v1"
    const val WEAR_CAPABILITY = "wristprompt_wear_anthropic_key_v1"
    const val START_PATH = "/wristprompt/v1/anthropic-key/start"
    const val TRANSFER_PATH = "/wristprompt/v1/anthropic-key/transfer"
    const val MAX_KEY_LENGTH = 1024
    private const val MAX_BYTES = 4096
    private val nodeFormat = Regex("[!-~]{1,128}")

    // Local transport bounds only. No prefix, normalization, inferred provider or authenticity check.
    fun validKey(key: String) = key.length in 1..MAX_KEY_LENGTH && key.all { it.code in 33..126 }

    fun validate(binding: AnthropicKeyBinding) {
        if (binding.provider != PROVIDER || binding.billing != BILLING || binding.version != VERSION ||
            !nodeFormat.matches(binding.watchNode) || !nodeFormat.matches(binding.phoneNode) ||
            binding.watchNode == binding.phoneNode || !BridgeProtocol.isHostId(binding.hostId) ||
            !BridgeProtocol.isRequestId(binding.requestId) || !BridgeProtocol.isRequestId(binding.transferId) ||
            binding.requestId == binding.transferId || binding.generation !in 0 until Long.MAX_VALUE ||
            binding.issuedAt <= 0 || binding.expiresAt <= binding.issuedAt ||
            binding.expiresAt - binding.issuedAt != BridgeProtocol.REQUEST_LIFETIME_MS
        ) throw BridgeProtocolException()
    }

    fun fresh(binding: AnthropicKeyBinding, now: Long): Boolean =
        now > 0 && now < binding.expiresAt && binding.issuedAt - now <= BridgeProtocol.CLOCK_SKEW_MS

    inline fun <reified T> decode(bytes: ByteArray): T = try {
        require(bytes.size in 1..MAX_BYTES)
        val message = ProfileProtocol.json.decodeFromString<T>(bytes.decodeToString(throwOnInvalidSequence = true))
        val canonical = ProfileProtocol.encode(message)
        try {
            require(canonical.contentEquals(bytes))
            message
        } finally {
            canonical.fill(0)
        }
    } catch (_: Exception) {
        throw BridgeProtocolException()
    }

    fun start(bytes: ByteArray, node: String, localNode: String, now: Long): AnthropicKeyBinding =
        decode<AnthropicKeyStart>(bytes).start.also {
            validate(it)
            if (it.watchNode != node || it.phoneNode != localNode || !fresh(it, now)) throw BridgeProtocolException()
        }

    fun transfer(bytes: ByteArray): AnthropicKeyTransfer = decode<AnthropicKeyTransfer>(bytes).also {
        validate(it.binding)
        if (!validKey(it.key)) throw BridgeProtocolException()
    }
}

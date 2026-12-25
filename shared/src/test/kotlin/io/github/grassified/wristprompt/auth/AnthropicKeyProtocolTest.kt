package io.github.grassified.wristprompt.auth

import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import org.junit.Assert.*
import org.junit.Test

class AnthropicKeyProtocolTest {
    private val now = 1_000_000L
    private val key = "synthetic/opaque+=!"
    private val binding = AnthropicKeyBinding(
        "anthropic", "ANTHROPIC_API_KEY", 1, "watch", "phone", BridgeProtocol.newHostId(),
        BridgeProtocol.newRequestId(), BridgeProtocol.newRequestId(), 0, now, now + BridgeProtocol.REQUEST_LIFETIME_MS,
    )

    @Test fun canonicalEnvelopesCarryTheFullBindingWithoutCrossingLegacyPaths() {
        val start = ProfileProtocol.encode(AnthropicKeyStart(binding))
        val payload = ProfileProtocol.encode(AnthropicKeyTransfer(binding, key))
        assertEquals(binding, AnthropicKeyProtocol.start(start, "watch", "phone", now))
        assertEquals(key, AnthropicKeyProtocol.transfer(payload).key)
        assertThrows(BridgeProtocolException::class.java) { ApiKeyProtocol.start(start, now) }
        assertThrows(BridgeProtocolException::class.java) { ApiKeyProtocol.transfer(payload) }
        assertThrows(BridgeProtocolException::class.java) { OpenRouterKeyProtocol.transfer(payload) }
        assertThrows(BridgeProtocolException::class.java) { OpenRouterKeyProtocol.start(start, "watch", "phone", now) }
        val legacy = ApiKeyTransfer(1, binding.requestId, binding.transferId, binding.hostId, key)
        assertThrows(BridgeProtocolException::class.java) { AnthropicKeyProtocol.transfer(ProfileProtocol.encode(legacy)) }
        assertThrows(BridgeProtocolException::class.java) {
            AnthropicKeyProtocol.decode<AnthropicKeyAck>(ProfileProtocol.encode(AnthropicKeyReady(binding)))
        }
    }

    @Test fun opaqueInputIsBoundedWithoutInferringPrefixLengthOrSuffix() {
        for (secret in listOf("!", key, "MiXeD%:123", "\"".repeat(AnthropicKeyProtocol.MAX_KEY_LENGTH))) {
            val wire = ProfileProtocol.encode(AnthropicKeyTransfer(binding, secret))
            assertEquals(secret, AnthropicKeyProtocol.transfer(wire).key)
        }
        for (invalid in listOf("", "a b", " leading", "trailing ", "control\r\n", "\u007f", "é", "x".repeat(1025))) {
            assertFalse(AnthropicKeyProtocol.validKey(invalid))
        }
    }

    @Test fun invalidOrAmbiguousMessagesAreRedacted() {
        val transfer = AnthropicKeyTransfer(binding, key)
        val wire = ProfileProtocol.encode(transfer).decodeToString()
        val invalid = listOf(
            ProfileProtocol.encode(transfer.copy(binding = binding.copy(version = 2))),
            ProfileProtocol.encode(transfer.copy(binding = binding.copy(provider = "openai"))),
            ProfileProtocol.encode(transfer.copy(binding = binding.copy(generation = -1))),
            ProfileProtocol.encode(transfer.copy(binding = binding.copy(expiresAt = Long.MAX_VALUE))),
            wire.replace("\"key\":", "\"key\":\"wrong\",\"key\":").encodeToByteArray(),
            (wire + " ").encodeToByteArray(),
            ProfileProtocol.encode(transfer.copy(binding = binding.copy(billing = "OPENROUTER_API_KEY"))),
            ProfileProtocol.encode(transfer.copy(binding = binding.copy(transferId = binding.requestId))),
            wire.encodeToByteArray() + 0xff.toByte(),
            ByteArray(4097),
        )
        for (dto in listOf(binding, transfer, AnthropicKeyReady(binding), AnthropicKeyStart(binding), AnthropicKeyAck(binding))) {
            assertEquals("[REDACTED]", dto.toString())
        }
        for (bytes in invalid) {
            val failure = assertThrows(BridgeProtocolException::class.java) { AnthropicKeyProtocol.transfer(bytes) }
            assertNull(failure.cause)
            assertFalse(failure.toString().contains(key))
        }
    }

    @Test fun startRejectsWrongEndpointsAndExpiredOrFarFutureRequests() {
        val start = ProfileProtocol.encode(AnthropicKeyStart(binding))
        assertThrows(BridgeProtocolException::class.java) { AnthropicKeyProtocol.start(start, "other", "phone", now) }
        assertThrows(BridgeProtocolException::class.java) { AnthropicKeyProtocol.start(start, "watch", "other", now) }
        assertThrows(BridgeProtocolException::class.java) { AnthropicKeyProtocol.start(start, "watch", "phone", binding.expiresAt) }
        assertThrows(BridgeProtocolException::class.java) {
            AnthropicKeyProtocol.start(start, "watch", "phone", now - BridgeProtocol.CLOCK_SKEW_MS - 1)
        }
    }
}

package io.github.grassified.wristprompt.auth

import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import io.github.grassified.wristprompt.bridge.WearPeer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AnthropicKeyInbox(
    private val localNode: suspend () -> String,
    private val peers: suspend () -> List<WearPeer>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val mutableRequest = MutableStateFlow<AnthropicKeyBinding?>(null)
    val request = mutableRequest.asStateFlow()
    private var acknowledged: AnthropicKeyBinding? = null

    suspend fun receive(node: String, bytes: ByteArray): ByteArray {
        if (peers().none { it.id == node }) throw BridgeProtocolException()
        val phone = localNode()
        return mutex.withLock {
            val binding = AnthropicKeyProtocol.start(bytes, node, phone, now())
            val previous = request.value ?: acknowledged
            if (binding == acknowledged) throw BridgeProtocolException()
            if (previous != null && previous != binding && AnthropicKeyProtocol.fresh(previous, now())) {
                if (previous.watchNode != binding.watchNode || previous.phoneNode != binding.phoneNode ||
                    previous.hostId != binding.hostId || binding.generation < previous.generation ||
                    (previous == acknowledged && binding.generation == previous.generation) ||
                    binding.issuedAt <= previous.issuedAt || previous.requestId == binding.requestId ||
                    previous.transferId == binding.transferId
                ) throw BridgeProtocolException()
            }
            mutableRequest.value = binding
            ProfileProtocol.encode(AnthropicKeyReady(binding))
        }
    }

    suspend fun transfer(binding: AnthropicKeyBinding, envelope: ByteArray, send: suspend (String, String, ByteArray) -> ByteArray) {
        if (AnthropicKeyProtocol.transfer(envelope).binding != binding ||
            peers().none { it.id == binding.watchNode } || localNode() != binding.phoneNode ||
            request.value != binding || !AnthropicKeyProtocol.fresh(binding, now())
        ) throw BridgeProtocolException()
        val response = send(binding.watchNode, AnthropicKeyProtocol.TRANSFER_PATH, envelope)
        mutex.withLock {
            if (request.value != binding || !AnthropicKeyProtocol.fresh(binding, now()) ||
                AnthropicKeyProtocol.decode<AnthropicKeyAck>(response).committed != binding
            ) throw BridgeProtocolException()
            currentCoroutineContext().ensureActive()
            acknowledged = binding
            mutableRequest.value = null
        }
    }
}

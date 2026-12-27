package io.github.grassified.wristprompt.auth

import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import io.github.grassified.wristprompt.bridge.SafeDiagnostics
import io.github.grassified.wristprompt.storage.SecretRecord
import io.github.grassified.wristprompt.storage.SecureStorageException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
private data class AnthropicVault(
    val provider: String = AnthropicKeyProtocol.PROVIDER,
    val billing: String = AnthropicKeyProtocol.BILLING,
    val schema: Int = 1,
    val generation: Long = 0,
    val key: String? = null,
    val owner: String? = null,
    val pending: AnthropicKeyBinding? = null,
    val ready: Boolean = false,
    val committed: AnthropicKeyBinding? = null,
) {
    fun validate() {
        require(provider == AnthropicKeyProtocol.PROVIDER && billing == AnthropicKeyProtocol.BILLING && schema == 1)
        require(generation >= 0 && (key == null) == (owner == null))
        if (key != null) {
            require(generation > 0 && AnthropicKeyProtocol.validKey(key) && BridgeProtocol.isRequestId(checkNotNull(owner)))
            require(committed != null || pending != null)
        }
        require(!ready || pending != null)
        pending?.let {
            AnthropicKeyProtocol.validate(it)
            require(it.generation == generation && committed == null)
        }
        committed?.let {
            AnthropicKeyProtocol.validate(it)
            require(key != null && it.generation == generation - 1)
        }
    }

    override fun toString() = SafeDiagnostics.REDACTED
}

internal class AnthropicKeyLease(
    val generation: Long,
    val owner: String,
    val key: String,
    internal val epoch: Any,
) {
    val billing = AnthropicKeyProtocol.BILLING
    override fun toString() = SafeDiagnostics.REDACTED
}

internal data class AnthropicKeyState(
    val loaded: Boolean = false,
    val configured: Boolean = false,
    val storageError: Boolean = false,
    val pendingUntil: Long? = null,
)

internal class AnthropicKeyRepository(
    private val record: SecretRecord,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(AnthropicKeyState())
    val state = mutableState.asStateFlow()
    private val mutableEpoch = MutableStateFlow(Any())
    val leaseEpoch = mutableEpoch.asStateFlow()
    private val epoch get() = leaseEpoch.value
    private var recordSeen = false

    suspend fun load() = locked {
        try {
            publish(read(recover = true))
        } catch (_: SecureStorageException) {
            // Keep the unavailable state until an explicit reload verifies the durable record.
        }
    }

    suspend fun prepare(watch: String, phone: String, host: String): AnthropicKeyBinding = locked {
        val vault = read()
        val issued = now()
        val binding = AnthropicKeyBinding(
            vault.provider, vault.billing, AnthropicKeyProtocol.VERSION, watch, phone, host,
            BridgeProtocol.newRequestId(), BridgeProtocol.newRequestId(), vault.generation,
            issued, Math.addExact(issued, BridgeProtocol.REQUEST_LIFETIME_MS),
        )
        AnthropicKeyProtocol.validate(binding)
        write(vault.copy(pending = binding, ready = false, committed = null))
        binding
    }

    // A timeout, old companion or mismatched ready response never authorizes transfer.
    suspend fun ready(binding: AnthropicKeyBinding) = locked {
        val vault = read()
        if (vault.pending != binding || !AnthropicKeyProtocol.fresh(binding, now())) throw BridgeProtocolException()
        write(vault.copy(ready = true))
    }

    suspend fun accept(phone: String, watch: String, host: String, bytes: ByteArray): AnthropicKeyAck = locked {
        val transfer = AnthropicKeyProtocol.transfer(bytes)
        val binding = transfer.binding
        if (binding.phoneNode != phone || binding.watchNode != watch || binding.hostId != host) throw BridgeProtocolException()
        val vault = read()
        if (!AnthropicKeyProtocol.fresh(binding, now())) throw BridgeProtocolException()
        // Canonical encoding plus exact binding and content equality. Never rewrite for a lost ACK.
        if (vault.committed == binding && vault.key == transfer.key) {
            return@locked AnthropicKeyAck(binding)
        }
        if (!vault.ready || vault.pending != binding) throw BridgeProtocolException()
        write(AnthropicVault(
            generation = Math.addExact(vault.generation, 1),
            key = transfer.key,
            owner = BridgeProtocol.newRequestId(),
            committed = binding,
        ))
        AnthropicKeyAck(binding)
    }

    suspend fun remove() = locked {
        write(AnthropicVault(generation = Math.addExact(read().generation, 1)))
    }

    suspend fun credential(): AnthropicKeyLease? = locked {
        val vault = read()
        vault.key?.let { AnthropicKeyLease(vault.generation, checkNotNull(vault.owner), it, epoch) }
    }

    suspend fun current(lease: AnthropicKeyLease): Boolean = withCurrent(lease) { true } == true

    // A preview needs the same retirement boundary without a disk read per delta.
    internal suspend fun publishIfActive(lease: AnthropicKeyLease, publish: () -> Unit) = mutex.withLock {
        if (lease.epoch !== epoch) throw kotlinx.coroutines.CancellationException()
        publish()
    }

    // Serialize local preference commits with rotation and removal. Never hold this lock over HTTP.
    suspend fun <T : Any> withCurrent(lease: AnthropicKeyLease, block: suspend () -> T): T? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (lease.epoch !== epoch) return@withLock null
                val vault = read()
                if (vault.owner != lease.owner || vault.generation != lease.generation || vault.key != lease.key)
                    return@withLock null
                block()
            }
        }

    private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    private fun read(recover: Boolean = false): AnthropicVault = protect {
        check(recover || !state.value.storageError)
        val bytes = record.read()
        if (bytes == null) {
            check(!recordSeen)
            return@protect AnthropicVault()
        }
        recordSeen = true
        try {
            AnthropicKeyProtocol.decode<AnthropicVault>(bytes).also { it.validate() }
        } finally {
            bytes.fill(0)
        }
    }

    private fun write(vault: AnthropicVault) = protect {
        vault.validate()
        val bytes = ProfileProtocol.encode(vault)
        try {
            record.write(bytes)
            check(read() == vault)
            if (vault.pending == null) mutableEpoch.value = Any()
            publish(vault)
        } finally {
            bytes.fill(0)
        }
    }

    private fun publish(vault: AnthropicVault) {
        mutableState.value = AnthropicKeyState(
            loaded = true,
            configured = vault.key != null,
            pendingUntil = vault.pending?.takeIf { vault.ready && AnthropicKeyProtocol.fresh(it, now()) }?.expiresAt,
        )
    }

    private inline fun <T> protect(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        mutableEpoch.value = Any()
        mutableState.value = AnthropicKeyState(storageError = true)
        throw SecureStorageException()
    }

    companion object {
        const val RECORD_NAME = "anthropic_api_key"
    }
}

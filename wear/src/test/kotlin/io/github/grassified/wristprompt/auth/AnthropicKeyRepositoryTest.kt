package io.github.grassified.wristprompt.auth

import io.github.grassified.wristprompt.bridge.AuthStartRequest
import io.github.grassified.wristprompt.bridge.AuthStartReceipt
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import io.github.grassified.wristprompt.bridge.WearPeer
import io.github.grassified.wristprompt.storage.SecretRecord
import io.github.grassified.wristprompt.storage.SecureStorageException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AnthropicKeyRepositoryTest {
    private val host = BridgeProtocol.newHostId()
    private var now = 1_000_000L
    private val secret = "Synthetic!opaque+key"
    private val record = Record()
    private val repo = restart()
    private fun restart() = AnthropicKeyRepository(record) { now }
    private suspend fun setup() = repo.prepare("watch", "phone", host).also { repo.ready(it) }
    private fun payload(binding: AnthropicKeyBinding, key: String = secret) =
        ProfileProtocol.encode(AnthropicKeyTransfer(binding, key))
    private suspend fun accept(binding: AnthropicKeyBinding, key: String = secret) =
        repo.accept("phone", "watch", host, payload(binding, key))

    private suspend fun rejected(block: suspend () -> Any?) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue(failure is BridgeProtocolException)
        // Coroutine stack recovery can copy an exception and chain the original.
        assertTrue(generateSequence(failure) { it.cause }.all {
            it is BridgeProtocolException && it.message == BridgeProtocolException().message
        })
    }

    @Test fun restartAndConcurrentLostAckRetriesCommitOnce(): Unit = runBlocking {
        val binding = setup()
        val resumed = restart()
        val before = record.writes
        val wire = payload(binding)
        val acks = List(3) { async { resumed.accept("phone", "watch", host, wire) } }.awaitAll()
        assertTrue(acks.all { it == AnthropicKeyAck(binding) })
        val lease = checkNotNull(resumed.credential())
        assertEquals("ANTHROPIC_API_KEY", lease.billing)
        assertEquals(1L, lease.generation)
        assertEquals("[REDACTED]", lease.toString())
        assertFalse(resumed.state.value.toString().contains(secret))
        assertFalse(resumed.state.value.toString().contains(lease.owner))
        val recovered = restart()
        assertEquals(acks.first(), recovered.accept("phone", "watch", host, wire))
        assertEquals(lease.owner, recovered.credential()?.owner)
        assertEquals(before + 1, record.writes)
        rejected { recovered.accept("phone", "watch", host, payload(binding, "changed")) }
        now = binding.expiresAt
        rejected { recovered.accept("phone", "watch", host, wire) }
        assertEquals(secret, recovered.credential()?.key)
    }

    @Test fun onlyReadyCurrentFreshBindingCanCommit(): Unit = runBlocking {
        val first = repo.prepare("watch", "phone", host)
        rejected { accept(first) }
        val current = setup()
        rejected { repo.ready(first) }
        rejected { accept(first) }
        rejected { repo.accept("other", "watch", host, payload(current)) }
        rejected { repo.accept("phone", "other", host, payload(current)) }
        rejected { repo.accept("phone", "watch", BridgeProtocol.newHostId(), payload(current)) }
        rejected { accept(current.copy(generation = 2)) }
        rejected { accept(current.copy(transferId = BridgeProtocol.newRequestId())) }
        rejected { accept(current.copy(requestId = BridgeProtocol.newRequestId())) }
        rejected { accept(current.copy(issuedAt = now + 1, expiresAt = current.expiresAt + 1)) }
        now = current.expiresAt
        rejected { accept(current) }
        assertNull(repo.credential())
    }

    @Test fun sameSecretRotationChangesOwnerAndRemovalRetiresEveryPendingTransfer(): Unit = runBlocking {
        val initial = setup()
        accept(initial)
        val first = checkNotNull(repo.credential())
        val replacement = setup()
        assertTrue(repo.current(first))
        rejected { accept(initial) }
        accept(replacement)
        val second = checkNotNull(repo.credential())
        assertNotEquals(first.owner, second.owner)
        assertFalse(repo.current(first))
        assertTrue(repo.current(second))
        val next = setup()
        val commit = async { runCatching { accept(next, "replacement") }.exceptionOrNull() }
        val remove = async { repo.remove() }
        val failure = commit.await()
        assertTrue(failure == null || failure is BridgeProtocolException)
        remove.await()
        assertFalse(repo.current(second))
        rejected { accept(next, "replacement") }
        assertNull(restart().credential())
    }

    @Test fun competingReplacementContentHasOneWinnerAndOneGeneration(): Unit = runBlocking {
        accept(setup())
        val previous = checkNotNull(repo.credential())
        val next = setup()
        val results = listOf("replacement-one", "replacement-two").map { candidate ->
            async { candidate to runCatching { accept(next, candidate) } }
        }.awaitAll()
        val winner = results.single { it.second.isSuccess }.first
        assertTrue(results.single { it.first != winner }.second.exceptionOrNull() is BridgeProtocolException)
        val active = checkNotNull(repo.credential())
        assertEquals(winner, active.key)
        assertEquals(previous.generation + 1, active.generation)
        assertFalse(repo.current(previous))
        record.failRead = true
        assertTrue(runCatching { repo.credential() }.exceptionOrNull() is SecureStorageException)
        assertFalse(repo.current(active))
        record.failRead = false
        repo.load()
        assertFalse(repo.current(active))
        assertTrue(repo.current(checkNotNull(repo.credential())))
    }

    @Test fun uncertainWriteNeverAcknowledgesUntilExplicitVerifiedRecovery(): Unit = runBlocking {
        accept(setup())
        val first = checkNotNull(repo.credential())
        val next = setup()
        record.failBefore = true
        val failure = runCatching { accept(next, "replacement") }.exceptionOrNull()
        assertTrue(failure is SecureStorageException)
        assertTrue(generateSequence(failure) { it.cause }.all {
            it is SecureStorageException && it.message == SecureStorageException().message
        })
        assertTrue(repo.state.value.storageError)
        assertFalse(repo.current(first))
        record.failBefore = false
        assertTrue(runCatching { repo.credential() }.exceptionOrNull() is SecureStorageException)
        repo.load()
        assertFalse(repo.current(first))
        assertEquals(first.owner, repo.credential()?.owner)
        record.failAfter = true
        assertTrue(runCatching { accept(next, "replacement") }.exceptionOrNull() is SecureStorageException)
        assertFalse(repo.state.value.configured)
        record.failAfter = false
        repo.load()
        val writes = record.writes
        assertEquals(AnthropicKeyAck(next), accept(next, "replacement"))
        assertEquals(writes, record.writes)
        assertEquals("replacement", repo.credential()?.key)
        record.drop = true
        assertTrue(runCatching { repo.remove() }.exceptionOrNull() is SecureStorageException)
        assertTrue(repo.state.value.storageError)
    }

    @Test fun corruptForeignOrMissingRecordsAreNeverResetOrLeased(): Unit = runBlocking {
        accept(setup())
        val valid = checkNotNull(record.bytes).decodeToString()
        val writes = record.writes
        for (bad in listOf(
            valid.replace("anthropic", "openrouter"),
            valid.replace("ANTHROPIC_API_KEY", "OPENAI_API_KEY"),
            valid.replace("\"schema\":1", "\"schema\":2"),
            valid.replace("\"generation\":1", "\"generation\":0"),
            valid.replace("\"owner\":\"", "\"owner\":\"bad"),
            valid.replace("\"ready\":false", "\"ready\":true"),
            valid.dropLast(1), valid + " ", null,
        )) {
            record.bytes = bad?.encodeToByteArray()
            repo.load()
            assertTrue(repo.state.value.storageError)
            assertTrue(runCatching { repo.remove() }.exceptionOrNull() is SecureStorageException)
            assertTrue(runCatching { repo.credential() }.exceptionOrNull() is SecureStorageException)
            assertEquals(writes, record.writes)
        }
    }

    @Test fun legacyReplyDoesNotArmTransferAndPeerMustRemainReachable(): Unit = runBlocking {
        var sent: AnthropicKeyBinding? = null
        var peers = listOf(WearPeer("phone", true))
        var legacy = true
        val bridge = AnthropicKeySetupBridge(repo, { host }, { "watch" }, { peers }) { node, path, bytes ->
            assertEquals(AnthropicKeyProtocol.START_PATH, path)
            val binding = AnthropicKeyProtocol.start(bytes, "watch", node, now)
            sent = binding
            if (legacy) ProfileProtocol.encode(AuthStartReceipt(1, binding.requestId))
            else ProfileProtocol.encode(AnthropicKeyReady(binding))
        }
        rejected { bridge.request() }
        rejected { bridge.receive("phone", payload(checkNotNull(sent))) }
        legacy = false
        assertTrue(bridge.request())
        peers = emptyList()
        rejected { bridge.receive("phone", payload(checkNotNull(sent))) }
        assertFalse(bridge.request())
        assertNull(repo.credential())
    }

    @Test fun existingProviderVaultsRejectSubstitutionAndStayByteIdentical(): Unit = runBlocking {
        val aiSlot = Record()
        val routerSlot = Record()
        val ai = ApiKeyRepository(aiSlot) { now }
        val router = OpenRouterKeyRepository(routerSlot) { now }
        val request = AuthStartRequest(1, BridgeProtocol.newRequestId(), host, now)
        ai.prepare("phone", request)
        ai.accept("phone", ProfileProtocol.encode(ApiKeyTransfer(
            1, request.requestId, BridgeProtocol.newRequestId(), host, "synthetic-openai",
        )))
        ai.selectMode(CredentialMode.OPENAI_API_KEY)
        val aiLease = ai.credential()
        val start = router.prepare("watch", "phone", host)
        router.accept("phone", "watch", host, ProfileProtocol.encode(OpenRouterKeyTransfer(start, "sk-or-v1-synthetic")))
        val routerLease = checkNotNull(router.credential())
        val before = listOf(aiSlot.read(), routerSlot.read())
        for (slot in listOf(aiSlot, routerSlot)) {
            assertTrue(runCatching { AnthropicKeyRepository(slot).credential() }.exceptionOrNull() is SecureStorageException)
        }
        accept(setup())
        assertTrue(runCatching { OpenRouterKeyRepository(record).credential() }.exceptionOrNull() is SecureStorageException)
        assertTrue(runCatching { ApiKeyRepository(record).snapshot() }.exceptionOrNull() is SecureStorageException)
        repo.remove()
        assertArrayEquals(before[0], aiSlot.read())
        assertArrayEquals(before[1], routerSlot.read())
        assertTrue(ai.current(aiLease))
        assertTrue(router.current(routerLease))
        assertEquals(CredentialMode.OPENAI_API_KEY, ai.snapshot().mode)
    }

    private class Record : SecretRecord {
        var bytes: ByteArray? = null
        var writes = 0
        var failRead = false
        var failBefore = false
        var failAfter = false
        var drop = false
        override fun read(): ByteArray? {
            if (failRead) error("synthetic read failure")
            return bytes?.clone()
        }
        override fun write(plaintext: ByteArray) {
            if (failBefore) error("synthetic write failure")
            if (drop) return
            bytes = plaintext.clone()
            writes++
            if (failAfter) error("synthetic uncertain outcome")
        }
    }
}

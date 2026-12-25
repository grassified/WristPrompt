package io.github.grassified.wristprompt.auth

import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import io.github.grassified.wristprompt.bridge.WearPeer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneAnthropicKeyViewModelTest {
    private val host = BridgeProtocol.newHostId()
    private val key = "synthetic-A1-key"
    private val now = 1_000_000L

    private fun request(issued: Long = now) = AnthropicKeyBinding(
        "anthropic", "ANTHROPIC_API_KEY", 1, "watch", "phone", host, BridgeProtocol.newRequestId(), BridgeProtocol.newRequestId(),
        0, issued, issued + BridgeProtocol.REQUEST_LIFETIME_MS,
    )

    @Test fun responseArrivingAfterTimeoutLeavesExactRetryAvailable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val inbox = AnthropicKeyInbox({ "phone" }, { listOf(WearPeer("watch", true)) }) { now + currentTime }
        val binding = request()
        var calls = 0
        val model = PhoneAnthropicKeyViewModel(inbox, { _, _, _ ->
            if (++calls == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.delay(BridgeProtocol.TIMEOUT_MS + 1)
            }
            ProfileProtocol.encode(AnthropicKeyAck(binding))
        }) { now + currentTime }
        try {
            inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(binding)))
            runCurrent()
            model.submit(binding, key)
            advanceTimeBy(BridgeProtocol.TIMEOUT_MS + 2)
            assertEquals(PhoneKeyStage.RETRY, model.stage.value)
            assertEquals(binding, inbox.request.value)
            model.retryTransfer()
            runCurrent()
            assertEquals(PhoneKeyStage.ACKNOWLEDGED, model.stage.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun acceptedAckSurvivesTimeoutWhileRpcScopeIsFinishing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val inbox = AnthropicKeyInbox({ "phone" }, { listOf(WearPeer("watch", true)) }) { now + currentTime }
        val binding = request()
        var buffer: ByteArray? = null
        val model = PhoneAnthropicKeyViewModel(inbox, { _, _, bytes ->
            buffer = bytes
            // Hold the timeout scope open after the validated ACK consumes the request.
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch {
                kotlinx.coroutines.awaitCancellation()
            }
            ProfileProtocol.encode(AnthropicKeyAck(binding))
        }) { now + currentTime }
        try {
            inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(binding)))
            runCurrent()
            model.submit(binding, key)
            runCurrent()
            assertNull(inbox.request.value)
            advanceTimeBy(BridgeProtocol.TIMEOUT_MS + 1)
            assertEquals(PhoneKeyStage.ACKNOWLEDGED, model.stage.value)
            assertNull(model.activeRequest.value)
            assertTrue(checkNotNull(buffer).all { it == 0.toByte() })
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun retriesExactEnvelopeAfterMismatchedAckThenClearsOnSuccess() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var modelUnderTest: PhoneAnthropicKeyViewModel? = null
        try {
            val inbox = AnthropicKeyInbox({ "phone" }, { listOf(WearPeer("watch", true)) }) { now + currentTime }
            val binding = request()
            val transmitted = mutableListOf<ByteArray>()
            var lastBuffer: ByteArray? = null
            val model = PhoneAnthropicKeyViewModel(inbox, { node, path, bytes ->
                assertEquals("watch", node)
                assertEquals(AnthropicKeyProtocol.TRANSFER_PATH, path)
                assertEquals(binding, AnthropicKeyProtocol.transfer(bytes).binding)
                transmitted += bytes.clone()
                lastBuffer = bytes
                val ack = when (transmitted.size) {
                    1 -> error("Lost acknowledgement")
                    2 -> binding.copy(version = 2)
                    3 -> binding.copy(transferId = BridgeProtocol.newRequestId())
                    else -> binding
                }
                ProfileProtocol.encode(AnthropicKeyAck(ack))
            }) { now + currentTime }
            modelUnderTest = model
            inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(binding)))
            runCurrent()
            model.submit(binding, "synthetic\ninvalid")
            assertEquals(PhoneKeyStage.FORMAT_ERROR, model.stage.value)
            model.submit(binding, key)
            runCurrent()
            repeat(3) {
                assertEquals(PhoneKeyStage.RETRY, model.stage.value)
                model.retryTransfer()
                runCurrent()
            }
            assertEquals(PhoneKeyStage.ACKNOWLEDGED, model.stage.value)
            assertEquals(4, transmitted.size)
            transmitted.forEach { assertArrayEquals(transmitted.first(), it) }
            assertNull(inbox.request.value)
            assertNull(model.activeRequest.value)
            assertTrue(runCatching {
                inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(binding)))
            }.exceptionOrNull() is BridgeProtocolException)
            assertTrue(checkNotNull(lastBuffer).all { it == 0.toByte() })
        } finally {
            modelUnderTest?.viewModelScope?.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun newerRequestRejectsOldInputAndUnpairedExpiredOrStaleStartsCannotReplaceIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var modelUnderTest: PhoneAnthropicKeyViewModel? = null
        try {
            val inbox = AnthropicKeyInbox({ "phone" }, { listOf(WearPeer("watch", true)) }) { now + currentTime }
            val buffers = mutableListOf<ByteArray>()
            val model = PhoneAnthropicKeyViewModel(inbox, { _, _, bytes ->
                buffers += bytes
                error("lost ACK")
            }) { now + currentTime }
            modelUnderTest = model
            val old = request()
            val current = request(now + 1)
            fun start(binding: AnthropicKeyBinding) = ProfileProtocol.encode(AnthropicKeyStart(binding))
            inbox.receive("watch", start(old))
            runCurrent()
            inbox.receive("watch", start(old))
            runCurrent()
            assertEquals(old, model.activeRequest.value)
            model.submit(old, key)
            runCurrent()
            assertEquals(PhoneKeyStage.RETRY, model.stage.value)
            assertTrue(buffers.single().any { it != 0.toByte() })
            inbox.receive("watch", start(current))
            runCurrent()
            assertEquals(PhoneKeyStage.READY, model.stage.value)
            assertTrue(buffers.single().all { it == 0.toByte() })
            for ((node, binding) in listOf("watch" to old, "wrong" to current, "watch" to current.copy(phoneNode = "wrong"))) {
                val failure = runCatching { inbox.receive(node, start(binding)) }.exceptionOrNull()
                assertTrue(failure is BridgeProtocolException)
            }
            assertEquals(current, inbox.request.value)
            model.submit(old, key)
            assertEquals(PhoneKeyStage.READY, model.stage.value)
            model.submit(current, key)
            runCurrent()
            assertEquals(2, buffers.size)
            advanceTimeBy(BridgeProtocol.REQUEST_LIFETIME_MS + 1)
            runCurrent()
            assertTrue(buffers.last().all { it == 0.toByte() })
            assertEquals(PhoneKeyStage.EXPIRED, model.stage.value)
            model.submit(current, key)
            assertEquals(PhoneKeyStage.EXPIRED, model.stage.value)
        } finally {
            modelUnderTest?.viewModelScope?.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun lostResponseNeedsExplicitRetryAndLateAckCannotConfirmSupersededInput() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val inbox = AnthropicKeyInbox({ "phone" }, { listOf(WearPeer("watch", true)) }) { now + currentTime }
        val first = request()
        var calls = 0
        val model = PhoneAnthropicKeyViewModel(inbox, { _, _, _ ->
            calls++
            if (calls == 1) kotlinx.coroutines.awaitCancellation()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.delay(100) }
            ProfileProtocol.encode(AnthropicKeyAck(first))
        }) { now + currentTime }
        try {
            inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(first)))
            runCurrent()
            model.submit(first, key)
            advanceTimeBy(BridgeProtocol.TIMEOUT_MS + 1)
            assertEquals(PhoneKeyStage.RETRY, model.stage.value)
            assertEquals(1, calls)
            model.retryTransfer()
            runCurrent()
            val replacement = request(now + currentTime)
            inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(replacement)))
            advanceTimeBy(101)
            assertEquals(2, calls)
            assertEquals(replacement, model.activeRequest.value)
            assertEquals(PhoneKeyStage.READY, model.stage.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun differentInstallationOrPeerCannotTakeOverAndRestartHasNoTransfer(): Unit = runTest {
        var peers = listOf(WearPeer("watch", true), WearPeer("other", true))
        var phone = "phone"
        fun inbox() = AnthropicKeyInbox({ phone }, { peers }) { now }
        val inbox = inbox()
        val first = request().copy(generation = 3)
        inbox.receive("watch", ProfileProtocol.encode(AnthropicKeyStart(first)))
        val newer = request(now + 1).copy(generation = 3)
        for (binding in listOf(newer.copy(watchNode = "other"), newer.copy(hostId = BridgeProtocol.newHostId()),
            newer.copy(requestId = first.requestId), newer.copy(generation = 2))) {
            assertTrue(runCatching {
                inbox.receive(binding.watchNode, ProfileProtocol.encode(AnthropicKeyStart(binding)))
            }.exceptionOrNull() is BridgeProtocolException)
        }
        suspend fun reject(target: AnthropicKeyInbox, binding: AnthropicKeyBinding = first) {
            val bytes = ProfileProtocol.encode(AnthropicKeyTransfer(binding, key))
            val failure = runCatching {
                target.transfer(first, bytes) { _, _, _ -> fail("Unexpected send"); byteArrayOf() }
            }.exceptionOrNull()
            assertTrue(failure is BridgeProtocolException)
        }
        reject(inbox())
        reject(inbox, newer)
        phone = "wrong"
        reject(inbox)
        phone = "phone"
        peers = emptyList()
        reject(inbox)
    }
}

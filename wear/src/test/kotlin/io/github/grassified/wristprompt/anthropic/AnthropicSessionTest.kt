package io.github.grassified.wristprompt.anthropic

import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.openai.*
import io.github.grassified.wristprompt.storage.*
import io.github.grassified.wristprompt.ui.ComposerInteraction
import io.github.grassified.wristprompt.ui.chatError
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.*
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AnthropicSessionTest {
    private val workspace = "wrkspc_Session"
    private val native = InferenceRoute.ANTHROPIC_API_KEY
    private val readsUntilFailure = AtomicInteger(-1)
    private val keys = AnthropicKeyRepository(object : SecretRecord {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? {
            if (readsUntilFailure.decrementAndGet() == 0) throw SecureStorageException()
            return bytes?.copyOf()
        }
        override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
    })
    private val calls = AtomicInteger()
    private var status = 200
    private var blockEof = false
    private var failConsumerRead = false
    private val blocked = CompletableDeferred<Unit>()
    private val cancelled = CompletableDeferred<Unit>()
    private fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
    private fun block(i: Int, text: String) = event("content_block_start",
        ""","index":$i,"content_block":{"type":"text","text":"$text"}""") + event("content_block_stop", ""","index":$i""")
    private val prefix = event("message_start",
        ""","message":{"id":"msg","type":"message","role":"assistant","content":[],"model":"claude-a","stop_reason":null}""") +
        block(0, "first") + block(1, " second")
    private var wire = prefix + event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + event("message_stop")
    private fun response(request: Request) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .message("sensitive detail").code(200).header(WORKSPACE, checkNotNull(request.header(WORKSPACE)))

    private val route = AnthropicTextRoute.synthetic(keys, { req, _ ->
        response(req).body("""{"data":[{"type":"model","id":"claude-a","display_name":"A"},
            {"type":"model","id":"claude-b","display_name":"B"}],"first_id":"claude-a","last_id":"claude-b","has_more":false}"""
            .toResponseBody()).build()
    }, { req, call ->
        calls.incrementAndGet()
        assertEquals(workspace, req.header(WORKSPACE))
        assertEquals("""{"model":"claude-a","max_tokens":1024,"stream":true,"messages":[{"role":"user","content":"private"}]}""",
            Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        val source = object : ForwardingSource(Buffer().writeUtf8(wire)) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                // Permit A3a's locked terminal check, then fail the session's independent read.
                if (count < 0 && failConsumerRead) readsUntilFailure.set(2)
                if (count < 0 && blockEof) {
                    blocked.complete(Unit)
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (!call.isCanceled() && System.nanoTime() < deadline) Thread.sleep(2)
                    if (call.isCanceled()) cancelled.complete(Unit)
                }
                return count
            }
        }
        response(req).code(status).header("Content-Type", "text/event-stream").body(source.buffer().asResponseBody()).build()
    })
    private val preferences = RoutePreferenceFixture()
    private val routes = ActiveRouteRepository(preferences, route) { CredentialMode.CHATGPT_PLAN }
    private lateinit var vm: InferenceViewModel
    private lateinit var session: InferenceSession
    private lateinit var picker: AnthropicPicker
    private lateinit var router: CredentialRouter

    private suspend fun rotate() {
        val host = BridgeProtocol.newHostId()
        val binding = keys.prepare("watch", "phone", host)
        keys.ready(binding)
        keys.accept("phone", "watch", host, ProfileProtocol.encode(AnthropicKeyTransfer(binding, "synthetic-session")))
    }

    private fun scenario(test: suspend () -> Unit) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try {
                runBlocking(main) {
                    withTimeout(10000) {
                        rotate()
                        routes.load()
                        assertTrue(routes.select(native))
                        val forbidden = object : SecretRecord {
                            override fun read(): ByteArray = throw AssertionError("Foreign vault")
                            override fun write(plaintext: ByteArray) = throw AssertionError("Foreign vault")
                        }
                        val scope = CoroutineScope(SupervisorJob() + main)
                        router = CredentialRouter(WatchProfiles(forbidden), ApiKeyRepository(forbidden),
                            { error("Unexpected refresh") }, scope, routes)
                        router.state.first { it.route == native }
                        val client = OkHttpClient.Builder().addInterceptor { throw AssertionError("Unexpected HTTP") }.build()
                        session = InferenceSession(router, OpenAiProvider(OpenAiHttp(client)), router::isCurrent)
                        val store = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ConversationStore::class.java)) {
                            _, _, _ -> throw AssertionError("Unexpected conversation storage")
                        } as ConversationStore
                        vm = InferenceViewModel(router.state, session, conversationStore = store, routes = routes)
                        picker = AnthropicPicker(keys, RoutePreferenceFixture(), route.catalog, routes)
                        try {
                            picker.workspace(picker.state.value, workspace)
                            picker.refresh(picker.state.value)
                            picker.state.first { it.rows != null }
                            assertNull(vm.nativeTarget.value)
                            assertNull(vm.inputToken())
                            test()
                        } finally {
                            vm.viewModelScope.coroutineContext.job.cancelAndJoin()
                            picker.viewModelScope.coroutineContext.job.cancelAndJoin()
                            scope.coroutineContext.job.cancelAndJoin()
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private suspend fun select(id: String = "claude-a"): AnthropicTarget {
        picker.select(picker.state.value, id)
        return vm.nativeTarget.filterNotNull().first { it.model.id == id }
    }

    private suspend fun ready(): AnthropicTarget {
        val target = select()
        assertTrue(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        vm.draft("private")
        return target
    }

    @Test fun productionCannotSelectOrRestoreNativeAndRouterNeverAcquiresAnotherLease() = scenario {
        assertNull(AnthropicTextRoute.production(keys))
        val production = ActiveRouteRepository(RoutePreferenceFixture()) { CredentialMode.CHATGPT_PLAN }
        production.load()
        assertFalse(production.select(native))
        val restored = ActiveRouteRepository(preferences) { error("No legacy fallback") }
        restored.load()
        assertTrue(restored.state.value.storageError)
        assertFalse(router.state.value.usable)
        assertTrue(runCatching { router.current() }.exceptionOrNull() is ApiFailure)
        vm.loadModels()
        vm.test()
        vm.send()
        assertEquals(0, calls.get())
    }

    @Test fun reviewIsInertAndOnlyExplicitSendCompletesOneTurnWithOrderedNativeBlocks() = scenario {
        val target = select()
        picker.leave()
        val input = ComposerInteraction(vm)
        assertTrue(input.begin())
        input.result("private")
        vm.send()
        assertFalse(vm.acceptNativeBilling(target, 0))
        assertTrue(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        assertEquals(0, calls.get())
        assertEquals("private", vm.chat.value.draft)
        val review = vm.chat.value
        vm.draft("changed")
        vm.sendNative(target, review) { fail() }
        vm.draft("private")
        vm.send()
        vm.send()
        val end = vm.chat.first { it.stage == ChatStage.COMPLETED }
        vm.stop()
        vm.draft("continuation")
        vm.send()
        assertSame(end, vm.chat.value)
        assertEquals("first second", end.messages.last().text)
        assertEquals(listOf("first", " second"), vm.nativeResult!!.blocks.map { it.text })
        assertTrue(end.messages.all { it.status == ChatMessageStatus.COMPLETED })
        assertFalse(end.canSend)
        assertNull(vm.currentHistorySession())
        assertFalse("$end $target ${vm.nativeResult}".contains("private"))
        vm.newChat()
        assertNull(vm.nativeResult)
        assertSame(target, vm.nativeConsent.value)
        vm.draft("private")
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY + 1))
        vm.send()
        assertEquals(1, calls.get())
    }

    @Test fun stopWinsAfterMessageStopButBeforeEofAndLateStopCannotCancelNextSend() = scenario {
        ready()
        blockEof = true
        vm.send()
        val first = vm.operationEpoch
        blocked.await()
        assertEquals("first second", vm.chat.value.partial)
        vm.send()
        assertEquals(RouteSwitchRequest.BUSY, vm.switchRoute(InferenceRoute.OPENROUTER_API_KEY, false))
        assertFalse(session.changeRouteWhenIdle { fail() })
        vm.stop(first)
        cancelled.await()
        val stopped = vm.chat.value
        assertEquals(ChatStage.CANCELLED, stopped.stage)
        assertEquals("first second", stopped.partial)
        assertTrue(chatError(stopped)!!.text.contains("Display only"))
        assertEquals(ChatMessageStatus.EXCLUDED, stopped.messages.single().status)
        assertNull(vm.nativeResult)
        blockEof = false
        vm.newChat()
        vm.draft("private")
        vm.send()
        vm.stop(first)
        vm.chat.first { it.stage == ChatStage.COMPLETED }
        assertEquals(2, calls.get())
    }

    @Test fun rejectedFrameInSameReadStillPublishesBoundedDisplayOnlyText() = scenario {
        ready()
        wire = prefix + event("error", ""","error":{"type":"rate_limit_error","message":"sensitive detail"}""")
        vm.send()
        val failed = vm.chat.first { it.stage == ChatStage.FAILED }
        assertEquals("first second", failed.partial)
        assertEquals(ChatMessageStatus.EXCLUDED, failed.messages.single().status)
        assertNull(vm.nativeResult)
        val text = chatError(failed)!!.text
        assertTrue("Display only" in text && "limits" in text && "sensitive" !in text)
        assertEquals(1, calls.get())
    }

    @Test fun consentCannotOutliveTheViewModelOrBeReusedAfterRediscovery() = scenario {
        val target = ready()
        val other = InferenceViewModel(router.state, session, routes = routes)
        try {
            other.nativeTarget.first { it === target }
            other.draft("private")
            other.send()
            assertNull(other.nativeConsent.value)
            assertEquals(0, calls.get())
        } finally {
            other.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
        picker.refresh(picker.state.value)
        picker.state.first { it.rows != null && !it.loading }
        vm.nativeTarget.first { it == null }
        assertNull(vm.nativeConsent.value)
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        val rediscovered = select()
        assertNotSame(target, rediscovered)
        vm.draft("private")
        vm.send()
        assertEquals(0, calls.get())
    }

    @Test fun storageUncertaintyAfterCleanEofDiscardsTheWholeResultAndRetiresConsent() = scenario {
        val target = ready()
        failConsumerRead = true
        vm.send()
        keys.state.first { it.storageError }
        vm.nativeTarget.first { it == null }
        assertNull(vm.nativeResult)
        assertNull(vm.nativeConsent.value)
        assertTrue(vm.chat.value.messages.isEmpty() && vm.chat.value.partial.isEmpty())
        keys.load()
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        assertEquals(1, calls.get())
    }

    @Test fun changingWorkspaceDuringCredentialAcquisitionPreventsHttpDispatch() = scenario {
        ready()
        val lease = checkNotNull(keys.credential())
        keys.withCurrent(lease) {
            withContext(Dispatchers.Main.immediate) {
                vm.send()
                yield()
                assertTrue(vm.chat.value.busy)
                picker.workspace(picker.state.value, "wrkspc_Other")
            }
        }
        vm.nativeTarget.first { it == null }
        assertEquals(0, calls.get())
        assertNull(vm.nativeConsent.value)
        assertTrue(vm.chat.value.messages.isEmpty())
    }

    @Test fun imagesCannotBeDroppedToMakeANativeRequestAndNoGenerationOrThinkingIsInferred() = scenario {
        ready()
        val photo = java.util.UUID.randomUUID().toString()
        assertTrue(vm.imageSelection.replace(emptyList(), listOf(photo), setOf(photo)))
        vm.generateImage()
        vm.selectThinking("high")
        vm.send()
        assertEquals("private", vm.chat.value.draft)
        assertEquals(listOf(photo), vm.imageSelection.selected.value)
        assertTrue(vm.state.value.configuration.controls.isEmpty())
        assertTrue("Remove photos" in chatError(vm.chat.value)!!.text)
        assertEquals(0, calls.get())
    }

    @Test fun rejectedBillingHasRedactedNativeGuidanceAndNoRetry() = scenario {
        ready()
        status = 402
        vm.send()
        val error = chatError(vm.chat.first { it.stage == ChatStage.FAILED })!!.text
        assertTrue("Claude Console" in error && "sensitive" !in error)
        assertEquals(1, calls.get())
    }

    private fun retire(change: suspend () -> Unit) = scenario {
        val target = ready()
        val stale = vm.chat.value
        blockEof = true
        vm.send()
        blocked.await()
        change()
        cancelled.await()
        vm.chat.first { !it.busy }
        assertTrue(vm.chat.value.partial.isEmpty() && vm.chat.value.messages.isEmpty())
        assertNull(vm.nativeResult)
        assertNull(vm.nativeConsent.value)
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        vm.sendNative(target, stale) { fail() }
        assertEquals(1, calls.get())
    }

    @Test fun replacingSameKeyRetiresHttpAndConsent() = retire { rotate() }
    @Test fun removalRetiresHttpAndConsent() = retire { keys.remove() }
    @Test fun workspaceChangeRetiresHttpAndConsent() = retire { picker.workspace(picker.state.value, "wrkspc_Other") }
    @Test fun modelChangeRetiresHttpAndConsent() = retire { select("claude-b") }
    @Test fun changedRouteRevisionInvalidatesEvenWhenSwitchingBack() = retire {
        routes.select(InferenceRoute.OPENROUTER_API_KEY)
        routes.select(native)
    }

    @Test fun staleKeyboardAndSelectionCannotCrossProviderOrRouteRevision() = scenario {
        val target = ready()
        val snapshot = picker.state.value
        val input = ComposerInteraction(vm)
        assertTrue(input.begin())
        assertEquals(RouteSwitchRequest.CONFIRM_DISCARD, vm.switchRoute(InferenceRoute.OPENROUTER_API_KEY, true))
        assertEquals(RouteSwitchRequest.STARTED, vm.switchRoute(InferenceRoute.OPENROUTER_API_KEY, true, true))
        vm.nativeTarget.first { it == null }
        vm.routeSwitching.first { !it }
        assertEquals(RouteSwitchRequest.STARTED, vm.switchRoute(native, false))
        vm.routeSwitching.first { !it }
        picker.select(snapshot, "claude-a")
        input.result("late text")
        assertTrue(vm.chat.value.draft.isEmpty())
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        assertNull(route.target.value)
        assertEquals(0, calls.get())
    }
}

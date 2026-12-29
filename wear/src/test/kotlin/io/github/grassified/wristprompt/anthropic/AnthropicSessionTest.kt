package io.github.grassified.wristprompt.anthropic

import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.openai.*
import io.github.grassified.wristprompt.images.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.Base64
import javax.imageio.ImageIO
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
    @get:Rule val temp = TemporaryFolder()
    private val directory by lazy { temp.newFolder() }
    private val library by lazy { ImageFileStore(directory) }
    private var expected = emptyList<ImageContent>()
    private var validate: (LibraryImage, ImageContent) -> Unit = { record, content ->
        val bitmap = requireNotNull(ImageIO.read(content.image.inputStream()))
        require(bitmap.width == record.width && bitmap.height == record.height)
    }
    private val calls = AtomicInteger()
    private var status = 200
    private var interruptDispatch = false
    @Volatile private var blockEof = false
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

    private var evidence = ""","capabilities":{"image_input":{"supported":true}}"""
    private val route = AnthropicTextRoute.synthetic(keys, { req, _ ->
        response(req).body("""{"data":[{"type":"model","id":"claude-a","display_name":"A"$evidence},
            {"type":"model","id":"claude-b","display_name":"B"}],"first_id":"claude-a","last_id":"claude-b","has_more":false}"""
            .toResponseBody()).build()
    }, { req, call ->
        calls.incrementAndGet()
        if (interruptDispatch) throw java.io.IOException()
        assertEquals(workspace, req.header(WORKSPACE))
        val images = expected.joinToString("") {
            val encoded = Base64.getEncoder().encodeToString(it.image)
            """{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"$encoded"}},"""
        }
        val content = """[$images{"type":"text","text":"private"}]"""
        assertEquals("""{"model":"claude-a","max_tokens":1024,"stream":true,"messages":[{"role":"user","content":$content}]}""",
            Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        val source = object : ForwardingSource(Buffer().writeUtf8(wire)) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                // Permit A3a's locked terminal check, then fail the session's independent read.
                if (count < 0 && failConsumerRead) readsUntilFailure.set(2)
                if (count < 0 && blockEof) {
                    blocked.complete(Unit)
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (blockEof && !call.isCanceled() && System.nanoTime() < deadline) Thread.sleep(2)
                    if (call.isCanceled()) cancelled.complete(Unit)
                }
                return count
            }
        }
        response(req).code(status).header("Content-Type", "text/event-stream").body(source.buffer().asResponseBody()).build()
    }, validate = { record, bytes -> validate(record, bytes) })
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

    private suspend fun photos(count: Int = 2): NativePhotos {
        expected = List(count) { syntheticImage(0xff shl it) }
        val records = library.importBatch(count) { expected[it] }.records
        assertTrue(vm.applyPhotos(library, emptyList(), records))
        return checkNotNull(vm.nativePhotos.value)
    }

    private fun approve(target: AnthropicTarget, selection: NativePhotos) {
        assertTrue(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY, vm.chat.value, selection))
        assertEquals(0, calls.get())
    }

    @Test fun orderedSixJpegsNeedFreshReviewAndOneExplicitSend() = scenario {
        val target = ready()
        val selected = photos(6)
        vm.send()
        assertEquals(0, calls.get())
        approve(target, selected)
        vm.draft("edited")
        assertNull(vm.approvedPhotos.value)
        vm.draft("private")
        approve(target, selected)
        vm.send()
        vm.send()
        vm.chat.first { it.stage == ChatStage.COMPLETED }
        assertEquals(1, calls.get())
        assertNotNull(vm.nativeResult)
        assertNull(vm.nativePhotos.value)
        assertTrue(vm.imageSelection.selected.value.isEmpty())
        assertNull(vm.currentHistorySession())
        vm.newChat()
        assertNull(vm.nativeResult)
    }

    @Test fun staleSelectionReviewRemovalAndSendNeverApplyAfterReselection() = scenario {
        val target = ready()
        val old = photos()
        val draft = vm.chat.value
        approve(target, old)
        vm.removeDraftImage(old.ids.last())
        assertNull(vm.approvedPhotos.value)
        assertTrue(vm.applyPhotos(library, old.ids.take(1), old.records))
        val replacement = vm.nativePhotos.value!!
        vm.removeDraftImage(old.ids.first(), old)
        assertSame(replacement, vm.nativePhotos.value)
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY, draft, old))
        approve(target, replacement)
        vm.sendNative(target, draft, old) { fail() }
        assertEquals(0, calls.get())
        assertFalse(vm.chat.value.busy)
    }

    @Test fun deletedOrRevisedPhotosNeverBecomeTextOrReplacementRequests() = scenario {
        val target = ready()
        val content = syntheticImage(0x5500)
        val first = content.record()
        val source = ImageLimits.newId()
        suspend fun update(record: LibraryImage) {
            library.accept("phone", setOf("phone"), ImagePacket(source = source, image = record)) { content }
        }
        update(first)
        for (record in listOf(first, first.copy(revision = 2))) {
            assertTrue(vm.applyPhotos(library, vm.imageSelection.selected.value, listOf(record)))
            approve(target, vm.nativePhotos.value!!)
            update(if (record == first) first.copy(revision = 2) else LibraryImage(first.id, 3, deleted = true))
            vm.send()
            assertFalse(vm.chat.value.busy)
            assertEquals("private", vm.chat.value.draft)
            assertEquals(listOf(first.id), vm.imageSelection.selected.value)
            assertEquals(0, calls.get())
        }
    }

    @Test fun refreshInvalidatesImageEvidenceEvenIfTheModelAndLeaseAreIdentical() = scenario {
        val target = ready()
        approve(target, photos())
        route.catalog.load(keys.credential()!!, workspace)
        assertFalse(target.model.supportsImages)
        vm.send()
        assertEquals(0, calls.get())
        vm.nativePhotos.value!!.ids.forEach { vm.removeDraftImage(it) }
        expected = emptyList()
        vm.send()
        vm.chat.first { it.stage == ChatStage.COMPLETED }
        assertEquals(1, calls.get())
    }

    @Test fun mismatchedJpegDigestDoesNotConsumeTheDraftOrStartTransport() = scenario {
        val target = ready()
        val selected = photos(1)
        approve(target, selected)
        validate = { _, copy -> copy.image.fill(0) }
        vm.send()
        val end = vm.chat.first { !it.busy }
        assertEquals("private", end.draft)
        assertEquals(selected.ids, vm.imageSelection.selected.value)
        assertNull(vm.approvedPhotos.value)
        assertNull(vm.nativeResult)
        assertEquals(0, calls.get())
    }

    @Test fun selectionCannotChangeWhilePreparingAndStillSend() = scenario {
        val target = ready()
        val selected = photos()
        approve(target, selected)
        val resume = java.util.concurrent.CountDownLatch(1)
        validate = { _, _ ->
            blocked.complete(Unit)
            check(resume.await(3, java.util.concurrent.TimeUnit.SECONDS))
        }
        vm.send()
        blocked.await()
        vm.imageSelection.clear()
        resume.countDown()
        val rejected = vm.chat.first { !it.busy }
        assertEquals("private", rejected.draft)
        assertNull(vm.approvedPhotos.value)
        assertEquals(0, calls.get())
    }

    @Test fun absentFalseOrMalformedImageEvidenceDoesNotDisableText() = scenario {
        for (field in listOf("", ""","capabilities":{"image_input":{"supported":false}}""",
            ""","capabilities":{"image_input":{"supported":"true"}}""")) {
            evidence = field
            picker.refresh(picker.state.value)
            picker.state.first { it.rows != null && !it.loading }
            vm.nativeTarget.first { it == null }
            val target = ready()
            assertFalse(target.model.supportsImages)
            assertFalse(vm.canPickPhotos())
            vm.send()
            vm.chat.first { it.stage == ChatStage.COMPLETED }
            assertNotNull(vm.nativeResult)
            vm.newChat()
        }
        assertEquals(3, calls.get())
    }

    private fun beforeDispatch(change: (NativePhotos) -> Unit) = scenario {
        val target = ready()
        val selection = photos(1)
        approve(target, selection)
        vm.send { change(selection) }
        val end = vm.chat.first { !it.busy }
        assertEquals(0, calls.get())
        assertEquals("private", end.draft)
        assertTrue(end.messages.isEmpty())
        assertNull(end.readOnlyReason)
        assertSame(selection, vm.nativePhotos.value)
        assertEquals(selection.ids, vm.imageSelection.selected.value)
        assertNull(vm.approvedPhotos.value)
        assertNull(vm.nativeResult)
        if (end.stage != ChatStage.CANCELLED) {
            assertTrue(end.nativeNotice.orEmpty().contains("Not sent"))
            assertFalse(end.nativeNotice.orEmpty().contains("connection"))
        }
    }

    @Test fun deletionAtDispatchBoundaryPreservesDraft() = beforeDispatch {
        runBlocking { library.delete(it.ids.single()) }
    }

    @Test fun corruptFileAtDispatchBoundaryPreservesDraft() = beforeDispatch {
        val file = directory.listFiles()!!.single { it.name.endsWith("-image.jpg") }
        file.writeBytes(ByteArray(file.length().toInt()))
    }

    @Test fun missingThumbnailAtDispatchBoundaryPreservesDraft() = beforeDispatch {
        assertTrue(directory.listFiles()!!.single { it.name.endsWith("-thumb.jpg") }.delete())
    }

    @Test fun stopAtDispatchBoundaryPreservesDraft() = beforeDispatch { vm.stop() }

    @Test fun interruptionBeyondDispatchBoundaryExcludesTurnWithoutRetry() = scenario {
        val target = ready()
        approve(target, photos(1))
        interruptDispatch = true
        vm.send()
        val end = vm.chat.first { !it.busy }
        assertEquals(1, calls.get())
        assertEquals("", end.draft)
        assertTrue(end.nativeNotice.orEmpty().contains("Charges may still apply"))
        assertEquals(ChatMessageStatus.EXCLUDED, end.messages.single().status)
        assertNull(vm.nativePhotos.value)
        assertNull(vm.nativeResult)
    }

    @Test fun stopAfterDispatchBeforeAnyResponseTextExcludesTurn() = scenario {
        val target = ready()
        approve(target, photos(1))
        wire = ""
        blockEof = true
        vm.send()
        blocked.await()
        vm.stop()
        cancelled.await()
        val end = vm.chat.value
        assertEquals(ChatStage.CANCELLED, end.stage)
        assertEquals(ChatMessageStatus.EXCLUDED, end.messages.single().status)
        assertNull(vm.nativePhotos.value)
        assertNull(vm.nativeResult)
        assertEquals(1, calls.get())
    }

    @Test fun syncAfterDispatchCannotRewriteThePrivateSnapshot() = scenario {
        val target = ready()
        val selection = photos(1)
        approve(target, selection)
        blockEof = true
        vm.send()
        blocked.await()
        library.delete(selection.ids.single())
        blockEof = false
        vm.chat.first { it.stage == ChatStage.COMPLETED }
        assertNotNull(vm.nativeResult)
        assertEquals(1, calls.get())
    }

    @Test fun unsupportedTargetRejectsPickerAndImagesButNotTextEligibility() = scenario {
        val target = select("claude-b")
        assertFalse(target.model.supportsImages)
        assertFalse(vm.canPickPhotos())
        assertFalse(vm.applyPhotos(library, emptyList(), emptyList()))
        assertTrue(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        vm.draft("private")
        assertTrue(vm.chat.value.canSend)
    }

    @Test fun aggregateRejectionPrecedesDecodeAndKeepsTheReviewedDraft() = scenario {
        val target = ready()
        val records = library.importBatch(4) {
            ImageContent(ByteArray(ImageLimits.MAX_IMAGE_BYTES), byteArrayOf(1), 8, 8)
        }.records
        validate = { _, _ -> throw AssertionError("Decode before size check") }
        assertTrue(vm.applyPhotos(library, emptyList(), records))
        approve(target, vm.nativePhotos.value!!)
        vm.send()
        val rejected = vm.chat.first { !it.busy }
        assertTrue("4 MiB" in rejected.nativeNotice.orEmpty())
        assertEquals("private", rejected.draft)
        assertEquals(4, vm.imageSelection.selected.value.size)
        assertNull(vm.nativeResult)
        assertEquals(0, calls.get())
    }

    @Test fun stopInterruptsOffMainPreparationBeforeDispatch() = scenario {
        val target = ready()
        approve(target, photos())
        val main = Thread.currentThread()
        validate = { _, _ ->
            assertNotSame(main, Thread.currentThread())
            blocked.complete(Unit)
            try { Thread.sleep(5000) } catch (e: InterruptedException) {
                cancelled.complete(Unit)
                throw e
            }
        }
        vm.send()
        blocked.await()
        vm.send()
        assertFalse(session.changeRouteWhenIdle { fail() })
        vm.stop()
        cancelled.await()
        assertEquals(ChatStage.CANCELLED, vm.chat.value.stage)
        assertEquals("private", vm.chat.value.draft)
        assertNull(vm.approvedPhotos.value)
        assertNull(vm.nativeResult)
        assertEquals(0, calls.get())
    }

    @Test fun revokedPhotoConsentCancelsBlockedStreamAndExcludesWholeExchange() = scenario {
        val target = ready()
        approve(target, photos())
        blockEof = true
        vm.send()
        blocked.await()
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY + 1))
        cancelled.await()
        assertNull(vm.nativeResult)
        assertNull(vm.nativePhotos.value)
        assertEquals(ChatMessageStatus.EXCLUDED, vm.chat.value.messages.single().status)
        assertEquals(1, calls.get())
    }

    @Test fun validButUnencodableImageAnswerRemainsWholeForDisplayOnly() = scenario {
        val target = ready()
        approve(target, photos())
        wire = wire.replace(block(1, " second"), block(1, " ") + block(2, "second"))
        vm.send()
        val display = vm.chat.first { !it.busy }
        assertEquals(ChatStage.COMPLETED, display.stage)
        assertEquals("first second", display.messages.last().text)
        assertTrue("cannot be saved or continued" in chatError(display)!!.text)
        assertNull(vm.nativeResult)
        assertNull(vm.nativePhotos.value)
        assertFalse(display.canSend)
        assertEquals(1, calls.get())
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
        val selected = photos()
        val draft = vm.chat.value
        approve(target, selected)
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
        assertNull(vm.nativePhotos.value)
        assertNull(vm.approvedPhotos.value)
        assertTrue(vm.imageSelection.selected.value.isEmpty())
        vm.sendNative(target, draft, selected) { fail() }
        assertEquals(0, calls.get())
        assertTrue(vm.chat.value.draft.isEmpty())
        assertFalse(vm.acceptNativeBilling(target, ANTHROPIC_BILLING_POLICY))
        assertNull(route.target.value)
        assertEquals(0, calls.get())
    }
}

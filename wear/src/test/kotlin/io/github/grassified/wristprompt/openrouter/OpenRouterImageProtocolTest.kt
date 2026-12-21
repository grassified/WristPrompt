package io.github.grassified.wristprompt.openrouter

import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.OpenRouterKeyRepository
import io.github.grassified.wristprompt.auth.RouteSelection
import io.github.grassified.wristprompt.auth.RouteSelectionState
import io.github.grassified.wristprompt.images.ImageContent
import io.github.grassified.wristprompt.images.ImageFileStore
import io.github.grassified.wristprompt.images.ImageWire
import io.github.grassified.wristprompt.openai.ApiFailure
import io.github.grassified.wristprompt.openai.ApiProblem
import io.github.grassified.wristprompt.openai.ChatConversation
import io.github.grassified.wristprompt.openai.ConversationImages
import io.github.grassified.wristprompt.openai.ChatStage
import io.github.grassified.wristprompt.openai.InferenceAccessState
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.openai.ImageInput
import io.github.grassified.wristprompt.openai.InferenceSession
import io.github.grassified.wristprompt.openai.OpenAiHttp
import io.github.grassified.wristprompt.openai.OpenAiProvider
import io.github.grassified.wristprompt.openai.ResponseEvent
import io.github.grassified.wristprompt.openai.StreamResult
import io.github.grassified.wristprompt.openai.TestConversationStore
import io.github.grassified.wristprompt.storage.ConversationCodec
import io.github.grassified.wristprompt.storage.ConversationEntry
import io.github.grassified.wristprompt.storage.ConversationKey
import io.github.grassified.wristprompt.storage.ConversationStorageException
import io.github.grassified.wristprompt.storage.HistoryScope
import io.github.grassified.wristprompt.storage.OpenRouterReplayBinding
import io.github.grassified.wristprompt.storage.OpenRouterReplayCodec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import javax.imageio.ImageIO

class OpenRouterImageProtocolTest {
    @get:Rule val temp = TemporaryFolder()
    private val model = PublicModelCandidate("openai/gpt-4.1", "openai/gpt-4.1", "GPT-4.1",
        listOf("text", "image"), listOf("text"), listOf("max_tokens"), 32768, 512)
    private val provider = OpenRouterProviderCandidate(OpenRouterProvider("openai", "OpenAI"), 512, 16384)

    @Test fun serializesOrderedLocalImagesAndReplaysPrivateCopiesAfterLibraryRemoval() = runBlocking {
        val f = Fixture()
        val chat = ChatConversation()
        val initial = f.entry(chat)
        chat.completeTurn("First text")
        assertEquals(JsonPrimitive(1), f.save(initial, chat)["version"])
        val (a, b, c) = f.importImages(3)
        val requested = listOf(b, a)
        val first = f.prepare(f.saved(), requested, "  Compare these\n")
        assertTrue(first.body().isOneShot())
        assertEquals("[redacted]", first.toString())
        assertEquals("Reply", f.send(first).output)
        val firstWire = f.posted.single()
        val firstMessages = firstWire.getValue("messages").jsonArray
        assertEquals(JsonPrimitive("First text"), firstMessages[0].jsonObject["content"])
        assertEquals(JsonPrimitive("Reply"), firstMessages[1].jsonObject["content"])
        assertEquals(Json.parseToJsonElement("""{"only":["openai"],"allow_fallbacks":false,"require_parameters":true,"data_collection":"deny"}"""),
            firstWire["provider"])
        val firstParts = firstMessages[2].jsonObject.getValue("content").jsonArray
        assertEquals(Json.parseToJsonElement("""{"type":"text","text":"  Compare these\n"}"""), firstParts.first())
        assertEquals(requested.map { f.imagePart(it) }, firstParts.drop(1))

        chat.completeTurn("  Compare these\n", requested)
        val document = f.save(f.saved(), chat)
        assertEquals(JsonPrimitive(2), document["version"])
        assertFalse(document.toString().contains("base64"))
        assertFalse(document.toString().contains("image_url"))
        assertEquals(chat.snapshot(), f.saved().snapshot)
        val restored = ChatConversation().apply { restore(f.saved().snapshot) }
        assertEquals(requested, restored.state.messages[2].attachments)
        for (id in requested) f.library.delete(id)
        assertEquals("Reply", f.send(f.prepare(f.saved(), listOf(c), "And this?")).output)
        val continued = f.posted.last().getValue("messages").jsonArray
        assertEquals(firstMessages, JsonArray(continued.take(3)))
        assertEquals(f.imagePart(c), continued.last().jsonObject.getValue("content").jsonArray.last())
    }

    @Test fun unknownCapabilityAndMismatchedOwnershipFailBeforeLocalMaterialization() = runBlocking {
        val f = Fixture()
        val chat = ChatConversation()
        val fresh = f.entry(chat)
        val missing = UUID.randomUUID().toString()
        f.select(model.copy(inputModalities = null))
        fails(ApiProblem.IMAGES_UNSUPPORTED) { f.prepare(fresh, listOf(missing)) }
        f.select(model.copy(id = "openai/other-vision"))
        fails(ApiProblem.IMAGES_UNSUPPORTED) { f.prepare(fresh, listOf(missing)) }
        f.select(candidate = provider.copy(provider = OpenRouterProvider("azure", "Azure")))
        fails(ApiProblem.IMAGES_UNSUPPORTED) { f.prepare(fresh, listOf(missing)) }
        f.select()
        fails(ApiProblem.STALE_ACCOUNT) { f.prepare(fresh.copy(owner = UUID.randomUUID().toString()), listOf(missing)) }
        fails(ApiProblem.STALE_ACCOUNT) { f.prepare(fresh.copy(openRouterBinding = OpenRouterReplayBinding("azure")), listOf(missing)) }
        fails(ApiProblem.INVALID_REQUEST) { f.prepare(fresh, listOf(missing, missing)) }
        fails(ApiProblem.IMAGE_UNAVAILABLE) { f.prepare(fresh, listOf(missing)) }
        assertTrue(f.posted.isEmpty())
    }

    @Test fun freshReservationRejectsInvalidImageAndRechecksRevisionBeforeDispatch() = runBlocking {
        val f = Fixture()
        val chat = ChatConversation()
        val fresh = f.entry(chat)
        val invalid = f.library.importBatch(1) { ImageContent(byteArrayOf(1, 2), byteArrayOf(3), 1, 1) }.records.single().id
        fails(ApiProblem.IMAGE_UNAVAILABLE) { f.prepare(fresh, listOf(invalid)) }
        val id = f.importImages(1).single()
        val prepared = f.prepare(fresh, listOf(id))
        chat.completeTurn("Other completion")
        f.save(fresh, chat)
        fails(ApiProblem.IMAGE_UNAVAILABLE) { f.send(prepared) }
        assertTrue(f.posted.isEmpty())
    }

    @Test fun rejectsCumulativeOverflowAndDoesNotSubstituteLibraryForCorruptReplay() = runBlocking {
        val f = Fixture()
        val chat = ChatConversation()
        val fresh = f.entry(chat)
        val ids = f.importImages(6)
        f.prepare(fresh, ids)
        chat.completeTurn("Six images", ids)
        f.save(fresh, chat)
        val extra = f.importImages(1).single()
        fails(ApiProblem.IMAGE_LIMIT) { f.prepare(f.saved(), listOf(extra)) }
        f.select(candidate = provider.copy(inputTokens = 512))
        fails(ApiProblem.INVALID_REQUEST) { f.prepare(f.saved(), emptyList()) }
        f.select()
        val archive = f.archiveRoot.resolve(fresh.id)
        archive.listFiles()!!.single { it.name.startsWith(ids[0]) && it.name.endsWith("-image.jpg") }.writeBytes(byteArrayOf(0))
        fails(ApiProblem.IMAGE_UNAVAILABLE) { f.prepare(f.saved(), emptyList()) }
        assertTrue(f.posted.isEmpty())
    }

    @Test fun replayVersionAndExactOrderedReferencesAreMandatory() = runBlocking {
        val f = Fixture()
        val chat = ChatConversation()
        val fresh = f.entry(chat)
        val ids = f.importImages(2)
        chat.completeTurn("Question", ids)
        val document = f.save(fresh, chat)
        val display = chat.snapshot().copy(replay = emptyList())
        for (version in listOf(1, 3)) {
            assertThrows(IllegalArgumentException::class.java) {
                OpenRouterReplayCodec.decode(f.saved().key, display, JsonObject(document + ("version" to JsonPrimitive(version))))
            }
        }
        val replay = chat.snapshot().replay
        for (user in listOf(
            ImageInput.user("Question", ids.reversed()),
            Json.parseToJsonElement("""{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AA=="}}]}""").jsonObject,
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                ConversationCodec.encode(f.saved().copy(snapshot = chat.snapshot().copy(replay = listOf(user, replay.last()))))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun composerKeepsPreflightDraftsAndContinuesRestoredImagesWithNoNewSelection() = runBlocking {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val fixture = Fixture()
        val viewModels = mutableListOf<InferenceViewModel>()
        suspend fun viewModel(): InferenceViewModel {
            val vm = withContext(main) { fixture.viewModel().also(viewModels::add) }
            withTimeout(5000) { fixture.awaitHistoryLoad() }
            return vm
        }
        suspend fun problem(vm: InferenceViewModel, expected: ApiProblem) =
            withTimeout(5000) { vm.chat.first { it.problem == expected } }
        suspend fun select(vm: InferenceViewModel, ids: List<String>) = withContext(main) {
            assertTrue(vm.imageSelection.replace(vm.imageSelection.selected.value, ids, ids.toSet()))
        }
        try {
            val ids = fixture.importImages(6)
            fixture.select(selectedModel = model.copy(inputModalities = listOf("text")))
            val unsupported = viewModel()
            val draft = "Preserve the draft"
            select(unsupported, ids.take(2))
            withContext(main) { unsupported.draft(draft); unsupported.send() }
            assertEquals(draft, problem(unsupported, ApiProblem.IMAGES_UNSUPPORTED).draft)
            assertEquals(ids.take(2), unsupported.imageSelection.selected.value)
            assertTrue(fixture.posted.isEmpty())
            unsupported.viewModelScope.coroutineContext.job.cancelAndJoin()

            val chat = ChatConversation()
            val initial = fixture.entry(chat)
            fixture.prepare(initial, ids)
            chat.completeTurn("Saved image turn", ids)
            fixture.save(initial, chat)
            val vm = viewModel()
            val restored = withTimeout(5000) { vm.chat.first { it.messages.isNotEmpty() } }
            val message = restored.messages.first()
            assertEquals(ids, message.attachments)
            val oldScope = vm.sentImageScope.value
            val opened = CompletableDeferred<Unit>()
            withContext(main) { vm.openChat(initial.id) { opened.complete(Unit) } }
            withTimeout(5000) { opened.await() }
            assertTrue(vm.sentThumbnail(message, ids.first()).isNotEmpty())
            val current = vm.chat.value.messages.first()
            ids.forEach { id -> assertTrue(vm.viewSentImage(current, id, vm.sentImageScope.value) { it.isNotEmpty() }) }
            val expired = runCatching { vm.viewSentImage(current, ids.first(), oldScope) { it } }
            assertEquals(ApiProblem.IMAGE_UNAVAILABLE, (expired.exceptionOrNull() as? ApiFailure)?.problem)
            val stale = runCatching { vm.sentThumbnail(message, ids.first(), oldScope) }.exceptionOrNull()
            assertEquals(ApiProblem.IMAGE_UNAVAILABLE, (stale as? ApiFailure)?.problem)

            select(vm, ids.take(1))
            // Compose without entering transport when earlier completed turns already used the six images.
            withContext(main) { vm.draft(draft); vm.send() }
            assertEquals(draft, problem(vm, ApiProblem.IMAGE_LIMIT).draft)
            assertEquals(ids.take(1), vm.imageSelection.selected.value)
            assertTrue(fixture.posted.isEmpty())

            select(vm, emptyList())
            // The second validation is the final storage check in the session, after JPEG materialization.
            fixture.failReplayCheck(2)
            withContext(main) { vm.draft(draft); vm.send() }
            assertEquals(draft, problem(vm, ApiProblem.IMAGE_UNAVAILABLE).draft)
            assertTrue(fixture.posted.isEmpty())
            ids.forEach { fixture.library.delete(it) }
            withContext(main) { vm.send() }
            withTimeout(5000) { vm.chat.first { it.stage == ChatStage.COMPLETED && it.messages.size == 4 } }
            val messages = fixture.posted.single().getValue("messages").jsonArray
            assertEquals(7, messages.first().jsonObject.getValue("content").jsonArray.size)
            assertEquals(JsonPrimitive(draft), messages.last().jsonObject["content"])
            assertEquals(2, fixture.saved().snapshot.completedExchanges)
        } finally {
            viewModels.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
            Dispatchers.resetMain()
            main.close()
        }
    }

    private fun ChatConversation.completeTurn(text: String, ids: List<String> = emptyList()) {
        draft(text)
        checkNotNull(begin(ids))
        complete(StreamResult().apply { accept(ResponseEvent.Completed("Reply")); end() })
    }

    private suspend fun fails(expected: ApiProblem, block: suspend () -> Unit) {
        val failure = try {
            block()
            throw AssertionError("Expected preflight failure")
        } catch (failure: ApiFailure) { failure }
        assertEquals(expected, failure.problem)
        assertTrue(failure.requestNotSent)
    }

    private inner class Fixture {
        val library = ImageFileStore(temp.newFolder("library"))
        val archiveRoot = temp.newFolder("archive")
        private val archive = ConversationImages(archiveRoot, library) { record, content ->
            ImageWire.validateContent(record, content)
            require(content.image.take(2) == listOf(0xff.toByte(), 0xd8.toByte()))
            require(ImageIO.read(content.image.inputStream()) != null)
            content
        }
        private val store = Store()
        private val keys = OpenRouterKeyRepository(fixtureSecretRecord())
        val posted = mutableListOf<JsonObject>()
        private val transport = OpenRouterTextTransport(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            posted += Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            val sse = fixtureTextResponse("Reply").replace(FIXTURE_MODEL, model.id).replace(FIXTURE_PROVIDER_NAME, provider.provider.name)
            fixtureResponse(request, 200, sse.toResponseBody("text/event-stream".toMediaType()))
        })
        private val route = OpenRouterTextRoute(
            MutableStateFlow(RouteSelectionState(RouteSelection(InferenceRoute.OPENROUTER_API_KEY, 8))),
            keys, transport, inferenceAccepted = true,
        )

        fun viewModel(): InferenceViewModel {
            store.listed = CompletableDeferred()
            return InferenceViewModel(
                MutableStateFlow(InferenceAccessState(route = InferenceRoute.OPENROUTER_API_KEY, modeRevision = 8)),
                InferenceSession({ error("OpenAI credential requested") }, OpenAiProvider(OpenAiHttp())) { false },
                conversationStore = store, conversationImages = archive, openRouterTextRoute = route,
            )
        }

        suspend fun awaitHistoryLoad() { store.listed.await() }

        fun failReplayCheck(after: Int) { store.checksUntilRejection = after }

        suspend fun select(selectedModel: PublicModelCandidate = model, candidate: OpenRouterProviderCandidate = provider) {
            keys.load()
            route.select(selectedModel, candidate, System.currentTimeMillis())
            check(route.acceptActivation(checkNotNull(route.availableTarget()), OPENROUTER_ACTIVATION_POLICY_VERSION))
        }

        suspend fun entry(chat: ChatConversation): ConversationEntry {
            select()
            return ConversationEntry(owner = store.owner(checkNotNull(route.ownerIdentity())), route = OpenRouterReplayCodec.route,
                model = model.id, title = "Image chat", updated = 1, snapshot = chat.snapshot(), provider = OpenRouterReplayCodec.PROVIDER,
                replayFormat = OpenRouterReplayCodec.FORMAT, openRouterBinding = OpenRouterReplayBinding(provider.provider.slug))
        }

        suspend fun prepare(entry: ConversationEntry, ids: List<String>, text: String = "Question"): PreparedOpenRouterText {
            val target = checkNotNull(route.availableTarget())
            return prepareOpenRouterImages(route, target, route.lease(target), store, entry, archive, ids, text)
        }

        suspend fun send(request: PreparedOpenRouterText): StreamResult =
            InferenceSession({ error("OpenAI credential requested") }, OpenAiProvider(OpenAiHttp())) { false }
                .openRouterText(route, request, route.lease(request.target)) {}

        fun saved() = checkNotNull(store.entry)
        suspend fun save(entry: ConversationEntry, chat: ChatConversation): JsonObject {
            val next = entry.copy(snapshot = chat.snapshot())
            store.save(next)
            return Json.parseToJsonElement(ConversationCodec.encode(next).second).jsonObject
        }

        suspend fun importImages(count: Int) = library.importBatch(count) { index ->
            val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, index * 0x30303) }
            val jpeg = ByteArrayOutputStream().apply { check(ImageIO.write(image, "jpeg", this)) }.toByteArray()
            ImageContent(jpeg, jpeg, 1, 1)
        }.records.takeLast(count).map { it.id }

        suspend fun imagePart(id: String): JsonObject {
            val bytes = library.content(id).image
            val url = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes)
            return Json.parseToJsonElement("""{"type":"image_url","image_url":{"url":"$url","detail":"low"}}""").jsonObject
        }
    }

    private class Store : TestConversationStore() {
        private val owner = UUID.randomUUID().toString()
        var entry: ConversationEntry? = null
        override suspend fun owner(identityHash: String) = owner
        override suspend fun load(key: ConversationKey) = entry?.takeIf { it.key == key }
        var checksUntilRejection = 0
        var listed = CompletableDeferred<Unit>()
        override suspend fun list(scope: HistoryScope) =
            listOfNotNull(entry?.takeIf { scope.canView(it.key) }?.summary()).also { listed.complete(Unit) }
        override suspend fun requireReplayTarget(entry: ConversationEntry) {
            if (checksUntilRejection > 0 && --checksUntilRejection == 0) throw ConversationStorageException()
            super.requireReplayTarget(entry)
        }
        override suspend fun delete(key: ConversationKey, revision: Long) = error("Unused")
        override suspend fun rename(key: ConversationKey, revision: Long, title: String) = error("Unused")
        override suspend fun save(entry: ConversationEntry): ConversationEntry {
            val (body, replay) = ConversationCodec.encode(entry)
            val (restored, binding) = ConversationCodec.decodeOpenRouterReplay(entry.key, ConversationCodec.decodeDisplay(body), replay)
            return entry.copy(revision = entry.revision + 1, snapshot = restored, openRouterBinding = binding)
                .also { this.entry = it }
        }
    }
}

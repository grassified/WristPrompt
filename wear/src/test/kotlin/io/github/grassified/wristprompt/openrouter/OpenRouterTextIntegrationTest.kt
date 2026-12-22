package io.github.grassified.wristprompt.openrouter

import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.openai.LocalDiagnostics
import io.github.grassified.wristprompt.openai.FailureEvent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.github.grassified.wristprompt.storage.ModelFavorites
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.OpenRouterKeyLease
import io.github.grassified.wristprompt.auth.OpenRouterKeyRepository
import io.github.grassified.wristprompt.auth.OpenRouterKeyTransfer
import io.github.grassified.wristprompt.auth.ProfileProtocol
import io.github.grassified.wristprompt.auth.RouteSelection
import io.github.grassified.wristprompt.auth.RouteSelectionState
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.openai.ApiFailure
import io.github.grassified.wristprompt.openai.ApiProblem
import io.github.grassified.wristprompt.openai.ChatStage
import io.github.grassified.wristprompt.openai.InferenceAccessState
import io.github.grassified.wristprompt.openai.InferenceSession
import io.github.grassified.wristprompt.openai.InferenceViewModel
import io.github.grassified.wristprompt.openai.OpenAiHttp
import io.github.grassified.wristprompt.openai.OpenAiProvider
import io.github.grassified.wristprompt.openai.TestConversationStore
import io.github.grassified.wristprompt.storage.ConversationCodec
import io.github.grassified.wristprompt.storage.ConversationEntry
import io.github.grassified.wristprompt.storage.ConversationKey
import io.github.grassified.wristprompt.storage.ConversationStorageException
import io.github.grassified.wristprompt.storage.ConversationSummary
import io.github.grassified.wristprompt.storage.HistoryScope
import io.github.grassified.wristprompt.storage.OpenRouterReplayBinding
import io.github.grassified.wristprompt.storage.SecretRecord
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
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class OpenRouterTextIntegrationTest {
    private val model = PublicModelCandidate(FIXTURE_MODEL, FIXTURE_MODEL, "Alder", listOf("text"), listOf("text"),
        listOf("max_tokens"), 8192, 512)
    private val provider = OpenRouterProviderCandidate(OpenRouterProvider(FIXTURE_PROVIDER, FIXTURE_PROVIDER_NAME), 512, 4096)
    private val selection = RouteSelection(InferenceRoute.OPENROUTER_API_KEY, 8)
    private val routes = MutableStateFlow(RouteSelectionState(selection))
    private val access = MutableStateFlow(InferenceAccessState(route = selection.route, modeRevision = selection.revision))
    private val keys = OpenRouterKeyRepository(fixtureSecretRecord())
    private val models = mutableListOf<InferenceViewModel>()
    private lateinit var main: ExecutorCoroutineDispatcher

    @Before fun setup() {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
    }

    @After fun cleanup(): Unit = runBlocking {
        models.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
        Dispatchers.resetMain()
        main.close()
    }

    private fun target() = OpenRouterTarget(model, provider, selection, 1, System.currentTimeMillis())
    private fun message(text: String) = buildJsonObject { put("role", "user"); put("content", text) }

    @Test fun providerFailureIsRecordedOnceAfterSelection() = runBlocking {
        keys.load()
        val diagnostics = LocalDiagnostics()
        val vm = OpenRouterCatalogViewModel(routes, keys.state, PublicModelCatalog {
            PublicCatalogResult.Loaded(listOf(model))
        }, textRoute = OpenRouterTextRoute(routes, keys, OpenRouterTextTransport()),
            diagnostics = diagnostics, providerDiscovery = OpenRouterProviderDiscovery { _, _ ->
                OpenRouterProviders.Failed(CatalogProblem.MALFORMED)
            })
        try {
            withContext(main) { vm.enter() }
            withTimeout(5000) { vm.state.first { it.result is PublicCatalogResult.Loaded } }
            withContext(main) { vm.chooseModel(model.id) }
            withTimeout(5000) { vm.state.first { it.providers is OpenRouterProviders.Failed } }
            assertEquals(listOf(FailureEvent.CATALOG), diagnostics.events.value)
        } finally {
            vm.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun registryNamesJoinOnlyAuthoritativeSlugsAndCollapseVariants() = runBlocking {
        keys.load()
        val requests = mutableListOf<String>()
        val discovery = OpenRouterMetadata(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer $FIXTURE_KEY", request.header("Authorization"))
            assertEquals("openrouter.ai", request.url.host)
            assertEquals("GET", request.method)
            val path = request.url.encodedPath
            requests += path
            val json = if (path == "/api/v1/providers")
                """{"data":[{"slug":"$FIXTURE_PROVIDER","name":"$FIXTURE_PROVIDER_NAME"}]}"""
            else """{"data":{"id":"$FIXTURE_MODEL","endpoints":[
                {"provider_name":"$FIXTURE_PROVIDER_NAME","tag":"do-not-route-us","context_length":9000,
                 "max_completion_tokens":1024,"supported_parameters":["max_tokens"]},
                {"provider_name":"$FIXTURE_PROVIDER_NAME","tag":"do-not-route-eu","context_length":9000,
                 "max_completion_tokens":512,"supported_parameters":["max_tokens"]}]}}"""
            fixtureResponse(request, 200, json.toResponseBody())
        })
        val lease = checkNotNull(keys.credential())
        val loaded = discovery.load(model, lease) as OpenRouterProviders.Loaded
        assertEquals(listOf("/api/v1/providers", "/api/v1/models/$FIXTURE_MODEL/endpoints"), requests)
        assertEquals(2, loaded.endpoints.size)
        assertEquals(listOf(provider.provider), loaded.providers.map { it.provider })
        assertEquals(512, loaded.providers.single().outputTokens)
        assertTrue(compatibleProviders(model, listOf(provider.provider, provider.provider.copy(slug = "other")),
            loaded.endpoints).isEmpty())
        assertTrue(compatibleProviders(model.copy(id = "openrouter/auto"), listOf(provider.provider), loaded.endpoints).isEmpty())
        assertTrue(compatibleProviders(model, listOf(provider.provider), loaded.endpoints.map {
            it.copy(supportedParameters = listOf("temperature"))
        }).isEmpty())
    }

    @Test fun deniedMetadataDoesNotTryAnonymousOrAnotherEndpoint(): Unit = runBlocking {
        val calls = AtomicInteger()
        val discovery = OpenRouterMetadata(OkHttpClient.Builder().addInterceptor { chain ->
            val code = if (calls.incrementAndGet() == 1) 200 else 403
            val body = """{"data":[{"slug":"$FIXTURE_PROVIDER","name":"$FIXTURE_PROVIDER_NAME"}]}"""
            fixtureResponse(chain.request(), code, body.toResponseBody())
        })
        keys.load()
        assertEquals(OpenRouterProviders.Failed(CatalogProblem.ACCESS_DENIED), discovery.load(model, checkNotNull(keys.credential())))
        assertEquals(2, calls.get())
        assertThrows(CatalogReadException::class.java) { parseRegistry("""{"data":[{"slug":"a/us","name":"A"}]}""".encodeToByteArray()) }
    }

    @Test fun oneSendUsesExactRoutingAndRestartOnlyReplaysCompatibleCompletedTurns() = runBlocking {
        val posted = CopyOnWriteArrayList<JsonObject>()
        val store = Store()
        val route = route(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://openrouter.ai/api/v1/chat/completions", request.url.toString())
            assertEquals("Bearer $FIXTURE_KEY", request.header("Authorization"))
            assertTrue(request.body!!.isOneShot())
            posted += Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            fixtureResponse(request, 200, fixtureTextResponse().toResponseBody("text/event-stream".toMediaType()))
        })
        val first = makeViewModel(route, store)
        val prompt = " ".repeat(120) + "Hello"
        withContext(main) { first.draft(prompt); first.send(); first.send() }
        withTimeout(5000) { first.chat.first { it.stage == ChatStage.COMPLETED } }
        assertEquals(1, posted.size)
        val body = posted.single()
        assertEquals(JsonPrimitive(FIXTURE_MODEL), body["model"])
        assertEquals(JsonPrimitive(512), body["max_tokens"])
        assertEquals(Json.parseToJsonElement("""{"only":["$FIXTURE_PROVIDER"],"allow_fallbacks":false,
            "require_parameters":true,"data_collection":"deny"}"""), body["provider"])
        assertEquals(setOf("model", "messages", "stream", "max_tokens", "provider", "plugins"), body.keys)
        assertTrue(body.getValue("plugins").jsonArray.all { it.jsonObject["enabled"] == JsonPrimitive(false) })
        assertEquals(1, store.saves.get())
        assertEquals("Chat", store.entry?.title)
        assertEquals(prompt, body.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals(2, checkNotNull(store.entry).snapshot.replay.size)
        first.viewModelScope.coroutineContext.job.cancelAndJoin()

        val newRoute = route(routeClient(posted))
        val second = makeViewModel(newRoute, store)
        val id = checkNotNull(store.entry).id
        withTimeout(5000) { second.chat.first { it.messages.size == 2 } }
        assertEquals(1, posted.size)
        withContext(main) {
            newRoute.select(model, provider.copy(provider = OpenRouterProvider("different", "Other")), System.currentTimeMillis())
            second.openChat(id)
        }
        withTimeout(5000) { second.chat.first { it.readOnlyReason != null } }
        withContext(main) { second.draft("Wrong destination"); second.send() }
        assertEquals(1, posted.size)
        val reopened = CompletableDeferred<Unit>()
        withContext(main) {
            select(newRoute)
            second.openChat(id) { reopened.complete(Unit) }
        }
        withTimeout(5000) { reopened.await() }
        withContext(main) { second.draft("Follow up"); second.send() }
        withTimeout(5000) { second.chat.first { it.stage == ChatStage.COMPLETED && it.messages.size == 4 } }
        assertEquals(2, posted.size)
        assertEquals(3, posted.last().getValue("messages").jsonArray.size)
        assertEquals(OpenRouterReplayBinding(FIXTURE_PROVIDER), store.entry!!.openRouterBinding)
    }

    @Test fun historyRefreshRecoversAfterTheInitialStoreListFails() = runBlocking {
        val store = Store().apply { failList = true }
        val posted = CopyOnWriteArrayList<JsonObject>()
        val vm = makeViewModel(route(routeClient(posted)), store)
        withTimeout(5000) { vm.history.first { it.error != null } }
        assertEquals(HistoryScope("11111111-1111-1111-1111-111111111111", selection.route),
            withContext(main) { vm.currentFavoriteScope() })
        withContext(main) { vm.draft("Before history recovery"); vm.send() }
        assertTrue(posted.isEmpty())
        store.failList = false
        withContext(main) { vm.refreshHistory() }
        withTimeout(5000) { vm.history.first { !it.loading && it.error == null } }
        withContext(main) { vm.draft("After history recovery"); vm.send() }
        withTimeout(5000) { vm.chat.first { it.stage == ChatStage.COMPLETED } }
        assertEquals(1, store.saves.get())
        assertEquals(1, posted.size)
    }

    @Test fun acceptedFavoriteWritesSurvivePickerCancellationAndAccountSwitch() = runBlocking {
        val vm = makeViewModel(route(routeClient(CopyOnWriteArrayList())), Store())
        val scope = withContext(main) { checkNotNull(vm.currentFavoriteScope()) }
        val data = MutableStateFlow<Preferences>(emptyPreferences())
        var started = CompletableDeferred<Unit>()
        var release = CompletableDeferred<Unit>()
        val favorites = ModelFavorites(object : DataStore<Preferences> {
            override val data = data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                started.complete(Unit)
                release.await()
                return transform(data.value).also { data.value = it }
            }
        })
        for (favorite in listOf(true, false)) {
            started = CompletableDeferred()
            release = CompletableDeferred()
            val picker = CoroutineScope(main + Job())
            val accepted = CompletableDeferred<Job>()
            picker.launch { accepted.complete(checkNotNull(vm.setFavorite(favorites, scope, FIXTURE_MODEL, favorite))) }
            val write = withTimeout(5000) { accepted.await() }
            picker.cancel()
            withTimeout(5000) { started.await() }
            if (!favorite) withContext(main) {
                access.value = access.value.copy(route = InferenceRoute.CHATGPT_PLAN)
                assertNull(vm.setFavorite(favorites, scope, "stale", true))
            }
            release.complete(Unit)
            withTimeout(5000) { write.join() }
            assertEquals(if (favorite) setOf(FIXTURE_MODEL) else emptySet<String>(), favorites.models(scope).first())
            assertTrue(favorites.models(scope.copy(owner = "another-owner")).first().isEmpty())
        }
    }

    @Test fun cancellationClosesTheRealSocketAndFailedTurnDoesNotPersist() = runBlocking {
        assertStopBeforeEof(fixtureChunk("""{"content":"Partial text"}"""), "Partial text")
    }

    @Test fun stopAfterDoneWhileWaitingForEofStillPreventsDurableCommit() = runBlocking {
        assertStopBeforeEof(fixtureTextResponse("Terminal text"), "Terminal text")
    }

    private suspend fun assertStopBeforeEof(body: String, preview: String) = coroutineScope {
        ServerSocket(0).use { server ->
            val sent = CompletableDeferred<Unit>()
            val disconnected = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    consumeFixtureRequest(socket)
                    val input = socket.getInputStream()
                    val response = body.encodeToByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 9999\r\n\r\n".encodeToByteArray())
                        write(response)
                        flush()
                    }
                    sent.complete(Unit)
                    input.read() == -1
                }
            }
            val loopback = loopbackClient(server.localPort)
            val store = Store()
            val vm = makeViewModel(route(loopback), store)
            withContext(main) { vm.draft("Interrupted"); vm.send() }
            withTimeout(5000) { sent.await(); vm.chat.first { it.partial == preview } }
            withContext(main) { vm.stop() }
            assertEquals(ChatStage.CANCELLED, vm.chat.value.stage)
            assertTrue(withTimeout(5000) { disconnected.await() })
            assertEquals(0, store.saves.get())
        }
    }

    @Test fun oldSelectionCannotCommitAfterProviderChangesAwayAndBack() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val requestClosed = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val builder = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            requestStarted.complete(Unit)
            try {
                repeat(100) {
                    if (chain.call().isCanceled()) throw IOException("Lost fixture selection")
                    Thread.sleep(20)
                }
                fixtureResponse(chain.request(), 200, fixtureTextResponse().toResponseBody("text/event-stream".toMediaType()))
            } finally {
                requestClosed.complete(Unit)
            }
        }
        val route = route(builder)
        val store = Store()
        val vm = makeViewModel(route, store)
        withContext(main) { vm.draft("In flight"); vm.send() }
        withTimeout(5000) { requestStarted.await() }
        withContext(main) {
            route.select(model, provider.copy(provider = OpenRouterProvider("other", "Other")), System.currentTimeMillis())
            select(route)
        }
        withTimeout(5000) { vm.chat.first { it.stage == ChatStage.CANCELLED }; requestClosed.await() }
        assertEquals(1, requests.get())
        assertEquals(0, store.saves.get())
    }

    @Test fun stoppedOperationCannotClearTheNextSendForTheSameSelection() = runBlocking {
        val oldCallStarted = CompletableDeferred<Unit>()
        val newCallStarted = CompletableDeferred<Unit>()
        val releaseOldCall = java.util.concurrent.CountDownLatch(1)
        val newCallClosed = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val route = route(OkHttpClient.Builder().addInterceptor { chain ->
            if (requests.incrementAndGet() == 1) {
                oldCallStarted.complete(Unit)
                check(releaseOldCall.await(5, java.util.concurrent.TimeUnit.SECONDS))
                throw IOException("Old fixture call stopped")
            }
            newCallStarted.complete(Unit)
            try {
                repeat(200) {
                    if (chain.call().isCanceled()) throw IOException("New fixture call stopped")
                    Thread.sleep(10)
                }
                fixtureResponse(chain.request(), 200, fixtureTextResponse().toResponseBody("text/event-stream".toMediaType()))
            } finally {
                newCallClosed.complete(Unit)
            }
        })
        val store = Store()
        val vm = makeViewModel(route, store)
        withContext(main) { vm.draft("First"); vm.send() }
        withTimeout(5000) { oldCallStarted.await() }
        withContext(main) {
            vm.stop()
            vm.draft("Second")
            vm.send()
        }
        releaseOldCall.countDown()
        withTimeout(5000) { newCallStarted.await() }
        withContext(main) {
            route.select(model, provider.copy(provider = OpenRouterProvider("other", "Other")), System.currentTimeMillis())
        }
        withTimeout(5000) { vm.chat.first { it.stage == ChatStage.CANCELLED }; newCallClosed.await() }
        assertEquals(2, requests.get())
        assertEquals(0, store.saves.get())
    }

    @Test fun cancellationWhileRevalidatingBeforeHttpSendsNothing() = runBlocking {
        val validating = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val transport = OpenRouterTextTransport(OkHttpClient.Builder().addInterceptor {
            attempts.incrementAndGet()
            error("Cancelled inference sent")
        })
        keys.load()
        val lease = checkNotNull(keys.credential())
        val request = prepareOpenRouterText(target(), listOf(message("Prepared")))
        val operation = launch {
            transport.stream(request, lease, coroutineContext.job, {
                validating.complete(Unit)
                awaitCancellation()
            }, {})
        }
        withTimeout(5000) { validating.await() }
        operation.cancelAndJoin()
        assertEquals(0, attempts.get())
    }

    @Test fun activationGateAndRouteRevisionsRejectDispatchAndWrongKey() = runBlocking {
        keys.load()
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { attempts.incrementAndGet(); error("Unexpected request") }
        val transport = OpenRouterTextTransport(client)
        val gated = OpenRouterTextRoute(routes, keys, transport)
        gated.select(model, provider, System.currentTimeMillis())
        val current = checkNotNull(gated.availableTarget())
        assertFalse(activate(gated, current))
        assertNotSent { gated.lease(current) }
        val live = route(OkHttpClient.Builder().addInterceptor { attempts.incrementAndGet(); error("Unexpected request") })
        select(live)
        val beforeSwitch = checkNotNull(live.availableTarget())
        val lease = live.lease(beforeSwitch)
        routes.value = RouteSelectionState(RouteSelection(InferenceRoute.OPENAI_API_KEY, 9))
        routes.value = RouteSelectionState(selection.copy(revision = 10))
        live.select(model, provider, System.currentTimeMillis())
        val afterSwitch = checkNotNull(live.availableTarget())
        assertFalse(activate(live, beforeSwitch))
        assertNotSent { live.requireCurrent(beforeSwitch, lease) }
        assertNotSent { live.lease(afterSwitch) }
        assertTrue(activate(live, afterSwitch))
        live.requireCurrent(afterSwitch, lease)
        val valid = prepareOpenRouterText(target(), listOf(message("Hello")))
        val wrong = OpenRouterKeyLease(1, "someone", "sk-openai")
        assertEquals(ApiProblem.INVALID_REQUEST,
            (runCatching { transport.stream(valid, wrong, coroutineContext.job, {}, {}) }.exceptionOrNull() as ApiFailure).problem)
        assertEquals(0, attempts.get())
    }

    @Test fun activationRequiresCurrentPolicyAndReviewedTargetAndDoesNotSurviveRecreation() = runBlocking {
        keys.load()
        val builder = OkHttpClient.Builder().addInterceptor { error("Unexpected request") }
        val live = route(builder)
        live.select(model, provider, System.currentTimeMillis())
        val reviewed = checkNotNull(live.availableTarget())
        assertNotSent { live.lease(reviewed) }
        assertFalse(live.acceptActivation(reviewed, OPENROUTER_ACTIVATION_POLICY_VERSION - 1))
        assertNotSent { live.lease(reviewed) }

        live.select(model, provider, System.currentTimeMillis())
        val reselected = checkNotNull(live.availableTarget())
        assertFalse(activate(live, reviewed))
        assertNotSent { live.lease(reselected) }
        assertTrue(activate(live, reselected))
        live.requireCurrent(reselected, live.lease(reselected))

        val restarted = route(builder)
        restarted.select(model, provider, System.currentTimeMillis())
        assertNotSent { restarted.lease(checkNotNull(restarted.availableTarget())) }
    }

    @Test fun activationDoesNotFollowAReplacementCredential() = runBlocking {
        val now = 1_000_000L
        val record = object : SecretRecord {
            private var bytes = checkNotNull(fixtureSecretRecord().read())
            override fun read() = bytes.clone()
            override fun write(plaintext: ByteArray) { bytes = plaintext.clone() }
        }
        val replaceable = OpenRouterKeyRepository(record) { now }
        replaceable.load()
        val live = OpenRouterTextRoute(routes, replaceable, OpenRouterTextTransport(), inferenceAccepted = true, now = { now })
        live.select(model, provider, now)
        val before = checkNotNull(live.availableTarget())
        assertTrue(activate(live, before))
        val lease = live.lease(before)

        val host = BridgeProtocol.newHostId()
        val binding = replaceable.prepare("watch", "phone", host)
        replaceable.accept("phone", "watch", host, ProfileProtocol.encode(OpenRouterKeyTransfer(binding, "$FIXTURE_KEY-replaced")))
        assertNotSent { live.requireCurrent(before, lease) }
        live.select(model, provider, now)
        val after = checkNotNull(live.availableTarget())
        assertFalse(activate(live, before))
        assertNotSent { live.lease(after) }
        assertTrue(activate(live, after))
        assertNotEquals(lease.generation, live.lease(after).generation)
    }

    @Test fun errorsRedirectsWrongIdentityAndUnsupportedBillingNeverReturnCompletedText() = runBlocking {
        val payloads = listOf(
            307 to fixtureTextResponse(),
            503 to fixtureTextResponse(),
            200 to fixtureTextResponse().replace(FIXTURE_PROVIDER_NAME, "Other provider"),
            200 to fixtureTextResponse().replace(FIXTURE_MODEL, "synthetic/wrong"),
            200 to fixtureChunk("""{"content":"Partial"}""") + fixtureChunk("{}", "\"length\"") + "data: [DONE]\n\n",
            200 to fixtureTextResponse().replace("\"choices\"", "\"usage\":{\"total_tokens\":3,\"is_byok\":true},\"choices\""),
        )
        keys.load()
        val lease = checkNotNull(keys.credential())
        for ((code, payload) in payloads) {
            val calls = AtomicInteger()
            val transport = OpenRouterTextTransport(OkHttpClient.Builder().addInterceptor { chain ->
                calls.incrementAndGet()
                fixtureResponse(chain.request(), code, payload.toResponseBody("text/event-stream".toMediaType()))
                    .newBuilder().header("Location", "https://outside.invalid/target").header("Retry-After", "0").build()
            })
            val request = prepareOpenRouterText(target(), listOf(message("Hello")))
            val result = runCatching { transport.stream(request, lease, coroutineContext.job, {}, {}) }
            assertTrue(result.exceptionOrNull() is ApiFailure)
            assertEquals(1, calls.get())
        }
    }

    @Test fun redirectAndRetryAfterZeroCannotCreateASecondSocketRequest() = runBlocking {
        keys.load()
        val lease = checkNotNull(keys.credential())
        val request = prepareOpenRouterText(target(), listOf(message("One attempt")))
        for (code in listOf(307, 503)) {
            ServerSocket(0).use { server ->
                val requests = AtomicInteger()
                val peer = async(Dispatchers.IO) {
                    server.soTimeout = 5000
                    server.accept().use { socket ->
                        requests.incrementAndGet()
                        consumeFixtureRequest(socket)
                        val response = "HTTP/1.1 $code Synthetic\r\n" +
                            "Location: http://127.0.0.1:${server.localPort}/other\r\n" +
                            "Retry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write(response.encodeToByteArray())
                    }
                    server.soTimeout = 250
                    try {
                        server.accept().use { requests.incrementAndGet() }
                    } catch (_: SocketTimeoutException) {
                        // One request is the expected terminal path.
                    }
                }
                val transport = OpenRouterTextTransport(loopbackClient(server.localPort))
                assertTrue(runCatching { transport.stream(request, lease, coroutineContext.job, {}, {}) }
                    .exceptionOrNull() is ApiFailure)
                withTimeout(5500) { peer.await() }
                assertEquals(1, requests.get())
            }
        }
    }

    private fun consumeFixtureRequest(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream()
        val headers = StringBuilder()
        while (!headers.endsWith("\r\n\r\n")) {
            val next = input.read()
            require(next >= 0 && headers.length < 8192)
            headers.append(next.toChar())
        }
        val length = Regex("(?im)^Content-Length: (\\d+)").find(headers)!!.groupValues[1].toInt()
        assertEquals(length, input.readNBytes(length).size)
    }

    private fun loopbackClient(port: Int) = OkHttpClient.Builder().addInterceptor { chain ->
        val original = chain.request()
        assertEquals("openrouter.ai", original.url.host)
        chain.proceed(original.newBuilder().url("http://127.0.0.1:$port/fixture").build())
    }

    private fun route(builder: OkHttpClient.Builder) =
        OpenRouterTextRoute(routes, keys, OpenRouterTextTransport(builder), inferenceAccepted = true)

    private fun select(route: OpenRouterTextRoute) {
        route.select(model, provider, System.currentTimeMillis())
        check(activate(route, checkNotNull(route.availableTarget())))
    }

    private fun activate(route: OpenRouterTextRoute, target: OpenRouterTarget) =
        route.acceptActivation(target, OPENROUTER_ACTIVATION_POLICY_VERSION)

    private suspend fun assertNotSent(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull() as ApiFailure
        assertEquals(ApiProblem.STALE_ACCOUNT, failure.problem)
        assertTrue(failure.requestNotSent)
    }

    private fun routeClient(posted: MutableList<JsonObject>) = OkHttpClient.Builder().addInterceptor { chain ->
        posted += Json.parseToJsonElement(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()).jsonObject
        fixtureResponse(chain.request(), 200, fixtureTextResponse().toResponseBody("text/event-stream".toMediaType()))
    }

    private suspend fun makeViewModel(route: OpenRouterTextRoute, store: Store): InferenceViewModel {
        keys.load()
        val lists = store.lists.get()
        val model = withContext(main) {
            select(route)
            InferenceViewModel(access, InferenceSession({ error("Unexpected OpenAI credential") }, OpenAiProvider(OpenAiHttp())) { false },
                conversationStore = store, openRouterTextRoute = route)
        }
        models += model
        withTimeout(5000) { while (store.lists.get() <= lists) delay(10) }
        return model
    }

    private class Store : TestConversationStore() {
        val saves = AtomicInteger()
        val lists = AtomicInteger()
        @Volatile var entry: ConversationEntry? = null
        @Volatile var failList = false
        override suspend fun owner(identityHash: String) = "11111111-1111-1111-1111-111111111111"
        override suspend fun list(scope: HistoryScope): List<ConversationSummary> {
            lists.incrementAndGet()
            if (failList) throw ConversationStorageException()
            return listOfNotNull(entry?.takeIf { scope.canView(it.key) }?.summary())
        }
        override suspend fun load(key: ConversationKey) = entry?.takeIf { it.key == key }
        override suspend fun delete(key: ConversationKey, revision: Long) = error("Not used in this fixture")
        override suspend fun rename(key: ConversationKey, revision: Long, title: String) = error("Not used in this fixture")
        override suspend fun save(entry: ConversationEntry): ConversationEntry {
            val (display, replay) = ConversationCodec.encode(entry)
            val decoded = ConversationCodec.decodeOpenRouterReplay(entry.key, ConversationCodec.decodeDisplay(display), replay)
            saves.incrementAndGet()
            return entry.copy(snapshot = decoded.first, openRouterBinding = decoded.second, revision = entry.revision + 1)
                .also { this.entry = it }
        }
    }
}

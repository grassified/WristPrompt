package io.github.grassified.wristprompt.anthropic

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.storage.*
import io.github.grassified.wristprompt.ui.favoritesFirst
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AnthropicCatalogTest {
    @get:Rule val temp = TemporaryFolder()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy {
        PreferenceDataStoreFactory.create(scope = io) { File(temp.root, "models.preferences_pb") }
    }
    private val keys = AnthropicKeyRepository(object : SecretRecord {
        private var bytes: ByteArray? = null
        override fun read() = bytes?.copyOf()
        override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
    })
    private val workspace = "wrkspc_Test"
    private val header = "anthropic-workspace-id"
    private val a = "claude-fixture-a"
    private val b = "claude-fixture-b"
    private val secret = "synthetic-a2"
    private lateinit var picker: AnthropicPicker

    private suspend fun rotate() {
        val host = BridgeProtocol.newHostId()
        val binding = keys.prepare("watch", "phone", host)
        keys.ready(binding)
        keys.accept("phone", "watch", host, ProfileProtocol.encode(AnthropicKeyTransfer(binding, secret)))
    }

    @Before fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking { rotate() }
    }

    @After fun close() {
        if (::picker.isInitialized) picker.viewModelScope.cancel()
        runBlocking { io.coroutineContext.job.cancelAndJoin() }
        Dispatchers.resetMain()
    }

    private fun page(vararg ids: String, more: Boolean = false): String {
        val rows = ids.joinToString { """{"type":"model","id":"$it","display_name":"Name ${it.last()}"}""" }
        return """{"data":[$rows],"first_id":"${ids.first()}","last_id":"${ids.last()}","has_more":$more}"""
    }

    private fun reply(request: Request, body: String = page(a), code: Int = 200, ids: List<String> = listOf(workspace)) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { ids.forEach { addHeader(header, it) } }.body(body.toResponseBody()).build()

    @Test fun onlyLiteralTrueForThisDiscoveryLeaseAndVersionEnablesImages() = runBlocking {
        val lease = keys.credential()!!
        var capability = """{"image_input":{"supported":true}}"""
        var version = AnthropicMessages.VERSION
        val catalog = AnthropicCatalog.synthetic(keys) { request, _ ->
            val body = page(a, b).replace("\"Name a\"", """"Name a","capabilities":$capability""")
            reply(request.newBuilder().header("anthropic-version", version).build(), body)
        }
        val first = catalog.load(lease, workspace)
        assertTrue(first.first().supportsImages)
        assertFalse(first.last().supportsImages)
        assertFalse(first.first().matches("wrkspc_Else", lease))
        assertFalse(first.first().matches(workspace,
            AnthropicKeyLease(lease.generation + 1, lease.owner, lease.key, lease.epoch)))
        version = "2023-06-01"
        assertFalse(catalog.load(lease, workspace).first().supportsImages)
        assertFalse(first.first().supportsImages)
        version = AnthropicMessages.VERSION
        for (bad in listOf("null", "[]", "{}", """{"image_input":true}""", """{"image_input":{}}""",
            """{"image_input":{"supported":"true"}}""", """{"image_input":{"supported":false}}""",
            """{"image_input":{"supported":1}}""")) {
            capability = bad
            val model = catalog.load(lease, workspace).first()
            assertFalse(model.supportsImages)
            assertTrue(model.matches(workspace, lease))
        }
    }

    @Test fun explicitHeadersCursorAndStableOrder(): Unit = runBlocking {
        assertNull(AnthropicCatalog.production(keys))
        val requests = mutableListOf<Request>()
        val catalog = AnthropicCatalog.synthetic(keys) { request, _ ->
            requests.add(request)
            reply(request, if (requests.size == 1) page(b, more = true) else page(a))
        }
        val lease = keys.credential()!!
        for (invalid in listOf("", " wrkspc_Test", "default", "wrkspc_a,b", "wrkspc_a\n")) {
            assertTrue(runCatching { catalog.load(lease, invalid) }.exceptionOrNull() is CatalogFailure)
        }
        val rows = catalog.load(lease, workspace)
        assertEquals(listOf(b, a), rows.map { it.id })
        assertEquals(listOf("Name b", "Name a"), rows.map { it.name })
        assertEquals(listOf(null, b), requests.map { it.url.queryParameter("after_id") })
        for (request in requests) {
            assertEquals("GET", request.method)
            assertEquals("https://api.anthropic.com/v1/models", request.url.toString().substringBefore('?'))
            assertEquals("20", request.url.queryParameter("limit"))
            assertEquals("2026-10-21", request.header("anthropic-version"))
            assertEquals(workspace, request.header(header))
            assertTrue(request.header("Authorization") == "Bearer $secret")
            assertNull(request.header("x-api-key"))
        }
        assertEquals(listOf(2, 4, 1, 3), favoritesFirst(listOf(1, 2, 3, 4), setOf("4", "2")) { it.toString() })
    }

    @Test fun rejectsAmbiguityMalformedPagesAndLoops(): Unit = runBlocking {
        val lease = keys.credential()!!
        suspend fun rejected(body: String, ids: List<String> = listOf(workspace)) {
            val source = AnthropicCatalog.synthetic(keys) { req, _ -> reply(req, body, ids = ids) }
            val failure = runCatching { source.load(lease, workspace) }.exceptionOrNull()
            assertTrue(failure is CatalogFailure && failure.message == null)
        }
        for (ids in listOf(emptyList(), listOf("wrkspc_Other"), listOf(workspace, workspace),
            listOf(workspace, "wrkspc_Other"), listOf("$workspace, $workspace"))) rejected(page(a), ids)
        val empty = """{"data":[],"has_more":false,"first_id":null,"last_id":null}"""
        assertTrue(AnthropicCatalog.synthetic(keys) { req, _ -> reply(req, empty) }.load(lease, workspace).isEmpty())
        for (bad in listOf(page(a, a), page(a, more = true), page("anthropic/$a"), empty.replace("false", "true"),
            page(a).replace("false", "\"false\""), page(a).replace("Name a", " "),
            page(a).replace("Name a", "\\u202eTest"), page(a).replace("model", "other"),
            page(a).replace("first_id", "last_id"), page(a).replace("last_id", "missing"),
            page(a).replaceFirst(a, b), page(a) + " ".repeat(256 * 1024))) rejected(bad)
        var count = 0
        val source = AnthropicCatalog.synthetic(keys) { req, _ ->
            count++
            reply(req, page("claude-fixture-$count", more = true))
        }
        assertTrue(runCatching { source.load(lease, workspace) }.exceptionOrNull() is CatalogFailure)
        assertEquals(10, count)
    }

    @Test fun rejectsChangedWorkspaceMidPaginationAndStaleInput(): Unit = runBlocking {
        var changed = true
        val source = AnthropicCatalog.synthetic(keys) { req, _ ->
            if (req.url.queryParameter("after_id") == null) reply(req, page(a, more = true))
            else reply(req, page(b), ids = listOf(if (changed) "wrkspc_Other" else workspace))
        }
        picker = AnthropicPicker(keys, store, source)
        picker.workspace(state, workspace)
        picker.refresh(state)
        val failed = settled()
        assertNull(failed.rows)
        assertTrue(failed.error!!.contains("workspace"))
        changed = false
        val rows = discover()
        picker.search(rows, " Name b ")
        assertEquals("Name b", state.query)
        picker.refresh(state)
        settled()
        picker.search(rows, "stale")
        picker.select(rows, a)
        assertEquals("", state.query)
        assertNull(state.preferences.selected)
    }

    @Test fun failuresNeverRetryOrLeak(): Unit = runBlocking {
        val lease = keys.credential()!!
        for ((status, problem) in mapOf(401 to AnthropicProblem.CHECK_KEY, 402 to AnthropicProblem.CHECK_BILLING,
            403 to AnthropicProblem.CHECK_ACCESS, 429 to AnthropicProblem.CHECK_LIMITS_OR_WAIT,
            302 to AnthropicProblem.PROVIDER_ERROR, 503 to AnthropicProblem.SERVICE_BUSY, 0 to AnthropicProblem.CHECK_CONNECTION)) {
            var attempts = 0
            val source = AnthropicCatalog.synthetic(keys) { req, _ ->
                attempts++
                if (status == 0) throw IOException(secret)
                reply(req, secret, status).newBuilder().header("Location", "https://invalid.example/")
                    .header("Retry-After", "0").build()
            }
            val failure = runCatching { source.load(lease, workspace) }.exceptionOrNull() as CatalogFailure
            assertEquals(problem, failure.problem)
            assertFalse(failure.toString().contains(secret))
            assertEquals(1, attempts)
        }
    }

    private val state get() = picker.state.value
    private suspend fun settled() = withTimeout(5000) { picker.state.first { !it.loading && !it.saving } }
    private suspend fun discover(id: String = workspace): PickerState {
        picker.workspace(state, id)
        picker.refresh(state)
        return settled().also { assertNotNull(it.rows) }
    }

    @Test fun favoriteEditsPreserveHiddenSelectionAndFavorites(): Unit = runBlocking {
        var body = page(a, b)
        val source = AnthropicCatalog.synthetic(keys) { req, _ -> reply(req, body, ids = listOf(req.header(header)!!)) }
        picker = AnthropicPicker(keys, store, source)
        picker.select(discover(), b)
        picker.favorite(settled(), b, true)
        val full = settled()
        body = page(a)
        val partial = discover()
        assertEquals(NativePreferences(), partial.preferences)
        picker.favorite(full, b, false)
        assertSame(partial, state)
        picker.favorite(partial, a, true)
        assertEquals(NativePreferences(null, setOf(a)), settled().preferences)
        picker.favorite(state, a, false)
        assertEquals(NativePreferences(), settled().preferences)
        body = page(a, b)
        assertEquals(NativePreferences(), discover("wrkspc_Other").preferences)
        val restored = discover()
        assertEquals(b, restored.preferences.selected)
        assertEquals(setOf(b), restored.preferences.favorites)
        rotate()
        picker.favorite(restored, a, true)
        assertEquals(NativePreferences(), discover().preferences)
    }

    @Test fun explicitSelectionReplacesHiddenChoiceWithoutDroppingFavorites(): Unit = runBlocking {
        var body = page(a, b)
        val source = AnthropicCatalog.synthetic(keys) { req, _ -> reply(req, body) }
        picker = AnthropicPicker(keys, store, source)
        picker.select(discover(), b)
        picker.favorite(settled(), b, true)
        settled()
        body = page(a)
        picker.select(discover(), a)
        assertEquals(NativePreferences(a), settled().preferences)
        body = page(a, b)
        val restored = discover()
        assertEquals(a, restored.preferences.selected)
        assertEquals(setOf(b), restored.preferences.favorites)
    }

    @Test fun favoriteEditMergesWithLatestStoredValuesAcrossPickers(): Unit = runBlocking {
        val source = AnthropicCatalog.synthetic(keys) { req, _ -> reply(req, page(a, b)) }
        picker = AnthropicPicker(keys, store, source)
        val original = discover()
        val second = AnthropicPicker(keys, store, source)
        try {
            second.workspace(second.state.value, workspace)
            second.refresh(second.state.value)
            suspend fun ready() = withTimeout(5000) { second.state.first { !it.loading && !it.saving } }
            second.select(ready(), b)
            second.favorite(ready(), b, true)
            assertEquals(NativePreferences(b, setOf(b)), ready().preferences)
            picker.favorite(original, a, true)
            val merged = NativePreferences(b, setOf(a, b))
            assertEquals(merged, settled().preferences)
            assertEquals(merged, discover().preferences)
        } finally {
            second.viewModelScope.cancel()
        }
    }

    @Test fun selectionAndFavoritesRequireExactScopeAndDiscovery(): Unit = runBlocking {
        var body = page(a, b)
        val source = AnthropicCatalog.synthetic(keys) { req, _ -> reply(req, body, ids = listOf(req.header(header)!!)) }
        val foreign = ModelFavorites(store)
        val owner = HistoryScope(keys.credential()!!.owner, InferenceRoute.OPENROUTER_API_KEY)
        foreign.set(owner, a, true)
        picker = AnthropicPicker(keys, store, source)
        val initial = discover()
        assertEquals(NativePreferences(), initial.preferences)
        picker.select(initial, "anthropic/$a")
        assertSame(initial, state)
        picker.select(initial, b)
        picker.favorite(settled(), b, true)
        assertEquals(NativePreferences(b, setOf(b)), settled().preferences)
        assertEquals(setOf(a), foreign.models(owner).first())
        assertEquals(NativePreferences(), discover("wrkspc_Other").preferences)
        picker.select(initial, a)
        assertNull(state.preferences.selected)
        picker.viewModelScope.cancel()
        picker = AnthropicPicker(keys, store, source)
        assertEquals(NativePreferences(b, setOf(b)), discover().preferences)
        body = page(a)
        assertEquals(NativePreferences(), discover().preferences)
        body = page(a, b)
        rotate()
        assertEquals(NativePreferences(), discover().preferences)
    }

    @Test fun cancelsUnderlyingCallAndRejectsRetiredLease(): Unit = runBlocking {
        val lease = keys.credential()!!
        val calls = kotlinx.coroutines.channels.Channel<Call>(5)
        val source = AnthropicCatalog.synthetic(keys) { req, call ->
            calls.trySend(call)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!call.isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
            reply(req)
        }
        picker = AnthropicPicker(keys, store, source)
        suspend fun cancelled(action: suspend () -> Unit) = withTimeout(5000) {
            val call = calls.receive()
            action()
            while (!call.isCanceled()) delay(5)
            assertNull(state.rows)
        }
        picker.workspace(state, workspace)
        picker.refresh(state)
        val superseded = state
        cancelled { picker.refresh(state) }
        val current = state
        picker.stop(superseded)
        assertSame(current, state)
        cancelled { picker.stop(current) }
        assertNull(state.workspace)
        picker.workspace(state, workspace)
        picker.refresh(state)
        cancelled { picker.workspace(state, "wrkspc_Changed") }
        picker.refresh(state)
        cancelled { rotate() }
        assertTrue(runCatching { source.load(lease, workspace) }.exceptionOrNull() is CancellationException)
        picker.workspace(state, workspace)
        picker.refresh(state)
        cancelled { keys.remove() }
        assertNull(state.workspace)
    }
}

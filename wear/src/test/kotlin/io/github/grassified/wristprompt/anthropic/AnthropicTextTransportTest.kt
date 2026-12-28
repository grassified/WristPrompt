package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicProblem.*
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.images.digest
import io.github.grassified.wristprompt.anthropic.AnthropicUserBlock.*
import java.util.Base64
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.storage.SecretRecord
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AnthropicTextTransportTest {
    private val keys = AnthropicKeyRepository(object : SecretRecord {
        private var bytes: ByteArray? = null
        override fun read() = bytes?.copyOf()
        override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
    })
    private val workspace = "wrkspc_Synthetic"
    private val model = AnthropicModel("claude-test")
    private val messages = AnthropicMessages(model, "private", 64)
    private lateinit var lease: AnthropicKeyLease
    private lateinit var selected: NativeModel

    private fun reply(
        request: Request,
        wire: String,
        code: Int = 200,
        ids: List<String> = listOf(workspace),
        type: String = "text/event-stream; charset=utf-8",
        fragment: Long = 8192,
        onRead: (Boolean) -> Unit = {},
    ): Response {
        val source = object : ForwardingSource(Buffer().writeUtf8(wire)) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, minOf(fragment, byteCount))
                onRead(count == -1L)
                return count
            }
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .header("Content-Type", type).apply { ids.forEach { addHeader("anthropic-workspace-id", it) } }
            .body(source.buffer().asResponseBody()).build()
    }

    private suspend fun rotate() {
        val host = BridgeProtocol.newHostId()
        val binding = keys.prepare("watch", "phone", host)
        keys.ready(binding)
        keys.accept("phone", "watch", host, ProfileProtocol.encode(AnthropicKeyTransfer(binding, "synthetic-key")))
    }

    @Before fun setup() = runBlocking { discover() }

    private suspend fun discover() {
        rotate()
        lease = keys.credential()!!
        selected = AnthropicCatalog.synthetic(keys) { req, _ ->
            reply(req, """{"data":[{"type":"model","id":"claude-test","display_name":"Test","capabilities":{"image_input":{"supported":true}}}],
                "has_more":false,"first_id":"claude-test","last_id":"claude-test"}""", type = "application/json")
        }.load(lease, workspace).single()
    }

    private fun event(name: String, fields: String = "") = "event: $name\ndata: {\"type\":\"$name\"$fields}\n\n"
    private val start = event("message_start",
        ""","message":{"id":"msg_a","type":"message","role":"assistant","content":[],"model":"claude-test","stop_reason":null}""")
    private fun block(i: Int, text: String) =
        event("content_block_start", ""","index":$i,"content_block":{"type":"text","text":""}""") +
            event("content_block_delta", ""","index":$i,"delta":{"type":"text_delta","text":"$text"}""") +
            event("content_block_stop", ""","index":$i""")
    private val partial = start + block(0, "one🌙")
    private val end = event("message_delta", ""","delta":{"stop_reason":"end_turn","stop_sequence":null}""") +
        event("message_stop")
    private val wire = partial + block(1, " two") + end

    private suspend fun AnthropicTextTransport.send(preview: (String) -> Unit = {}) =
        stream(lease, workspace, selected, messages, preview)

    private fun problem(result: AnthropicResult) = (result as AnthropicResult.Incomplete).problem

    @Test fun fixedOneShotRequestAndFragmentedPreview(): Unit = runBlocking {
        assertNull(AnthropicTextTransport.production(keys))
        val previews = mutableListOf<String>()
        val transport = AnthropicTextTransport.synthetic(keys) { request, _ ->
            assertEquals("https://api.anthropic.com/v1/messages", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals(Headers.headersOf("Authorization", "Bearer synthetic-key",
                "anthropic-version", "2026-10-21", "anthropic-workspace-id", workspace,
                "Accept", "text/event-stream", "Accept-Encoding", "identity", "Content-Type", "application/json"),
                request.headers)
            val body = request.body!!
            assertTrue(body.isOneShot())
            assertEquals("""{"model":"claude-test","max_tokens":64,"stream":true,"messages":[{"role":"user","content":"private"}]}""",
                Buffer().also(body::writeTo).readUtf8())
            reply(request, wire, fragment = 1)
        }
        val result = transport.send { previews.add(it) } as AnthropicResult.Completed
        assertEquals(listOf("one🌙", " two"), previews)
        assertEquals(previews, result.blocks.map { it.text })
        assertEquals("one🌙 two", result.text)
        assertFalse("one" in "$result ${result.blocks}")
    }

    @Test fun cannotRebindCatalogRowOrDispatchStaleLease(): Unit = runBlocking {
        val transport = AnthropicTextTransport.synthetic(keys) { _, _ -> throw AssertionError() }
        assertEquals(CHECK_ACCESS, problem(transport.stream(lease, "wrkspc_Other", selected, messages) {}))
        val other = AnthropicMessages(AnthropicModel("claude-other"), "private", 1)
        assertEquals(MODEL_MISMATCH, problem(transport.stream(lease, workspace, selected, other) {}))
        rotate()
        assertEquals(CHECK_KEY, problem(transport.send()))
        assertEquals(CHECK_ACCESS, problem(transport.stream(keys.credential()!!, workspace, selected, messages) {}))
    }

    @Test fun rejectsHeadersAndHttpErrorsWithoutReadingOrRepeating(): Unit = runBlocking {
        suspend fun checkReply(expected: AnthropicProblem, response: (Request) -> Response) {
            val calls = AtomicInteger()
            val transport = AnthropicTextTransport.synthetic(keys) { req, _ ->
                calls.incrementAndGet()
                response(req)
            }
            assertEquals(expected, problem(transport.send { throw AssertionError() }))
            assertEquals(1, calls.get())
        }
        for (ids in listOf(emptyList(), listOf("wrong"), listOf(workspace, workspace), listOf("$workspace,other"))) {
            checkReply(CHECK_ACCESS) { reply(it, wire, ids = ids) { throw AssertionError() } }
        }
        checkReply(MALFORMED) { reply(it, wire, type = "application/json") { throw AssertionError() } }
        checkReply(MALFORMED) { reply(it, wire).newBuilder().header("Content-Encoding", "gzip").build() }
        for (status in listOf(307, 401, 402, 403, 429, 503)) {
            checkReply(AnthropicProblem.http(status)) {
                reply(it, "private", status) { throw AssertionError() }.newBuilder()
                    .header("Location", "https://invalid.example").header("Retry-After", "0").build()
            }
        }
    }

    @Test fun rejectsStreamFailuresAndLateData(): Unit = runBlocking {
        val error = event("error", ""","error":{"type":"rate_limit_error","message":"private"}""")
        for ((data, expected) in listOf(
            wire.replace("claude-test", "claude-other") to MODEL_MISMATCH,
            wire.replace("\"end_turn\"", "\"end_turn\",\"model\":\"claude-other\"") to MODEL_MISMATCH,
            partial + error to CHECK_LIMITS_OR_WAIT, partial to INTERRUPTED,
            wire + event("ping") to MALFORMED, wire.replace("text_delta", "thinking_delta") to UNSUPPORTED,
            wire.replace("end_turn", "max_tokens") to TRUNCATED,
        )) {
            val result = AnthropicTextTransport.synthetic(keys) { req, _ -> reply(req, data) }.send()
            assertEquals(expected, problem(result))
            assertFalse("private" in result.toString())
        }
    }

    @Test fun readFailurePreservesOnlyBoundedDisplayTextEvenAfterMessageStop(): Unit = runBlocking {
        for ((input, expected) in listOf(partial to "one🌙", wire to "one🌙 two")) {
            val broken = AnthropicTextTransport.synthetic(keys) { req, _ ->
                reply(req, input, fragment = 3) { eof -> if (eof) throw IOException("private") }
            }
            val preview = StringBuilder()
            val result = broken.send { preview.append(it) } as AnthropicResult.Incomplete
            assertEquals(CHECK_CONNECTION, result.problem)
            assertEquals(expected, preview.toString())
            assertEquals(expected, result.partialText)
            assertFalse("private" in result.toString() || "one" in result.toString())
        }
    }

    @Test fun retirementDuringClaimCannotCancelReplacement() {
        val slot = AtomicReference<AnthropicTextTransport.Operation?>()
        val stale = AnthropicTextTransport.Operation(Job(), lease.epoch)
        val replacement = AnthropicTextTransport.Operation(Job(), Any())
        var epoch = stale.epoch

        val claimed = stale.claim(slot) {
            val observed = epoch
            if (observed === stale.epoch) {
                // Rotate and start a replacement before the stale epoch read returns.
                epoch = replacement.epoch
                assertTrue(replacement.claim(slot) { epoch })
            }
            observed
        }

        assertFalse(claimed)
        assertSame(replacement, slot.get())
        assertTrue(replacement.owner.isActive)
    }

    @Test(timeout = 10000) fun newerOperationSupersedesPendingVaultRead() = runBlocking {
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            keys.withCurrent(lease) {
                locked.complete(Unit)
                release.await()
            }
        }
        locked.await()
        val calls = AtomicInteger()
        val transport = AnthropicTextTransport.synthetic(keys) { req, _ ->
            calls.incrementAndGet()
            reply(req, wire)
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { transport.send() }
        val next = async(start = CoroutineStart.UNDISPATCHED) { transport.send() }
        release.complete(Unit)
        holder.join()
        assertEquals(CANCELLED, problem(first.await()))
        assertTrue(next.await() is AnthropicResult.Completed)
        assertEquals(1, calls.get())
    }

    @Test(timeout = 15000) fun stopRetirementAndSupersessionCancelActualCallBeforeLateEof() = runBlocking {
        for (action in listOf("stop", "supersede", "supersedeAtEof", "rotate", "remove")) {
            if (action == "remove") discover()
            val reading = CompletableDeferred<Call>()
            val cancelled = CompletableDeferred<Unit>()
            val transport = AnthropicTextTransport.synthetic(keys) { req, call ->
                reply(req, wire) { eof ->
                    // Supersede while the first bytes are blocked. Other cases race clean EOF.
                    if (eof == (action != "supersede") && reading.complete(call)) {
                        val until = System.nanoTime() + 3_000_000_000L
                        while (!call.isCanceled() && System.nanoTime() < until) Thread.sleep(2)
                        assertTrue(call.isCanceled())
                        cancelled.complete(Unit)
                    }
                }
            }
            val previews = mutableListOf<String>()
            val first = async { transport.send { previews.add(it) } }
            val call = reading.await()
            when (action) {
                "stop" -> first.cancel()
                "supersede", "supersedeAtEof" -> assertTrue(transport.send() is AnthropicResult.Completed)
                "rotate" -> rotate()
                "remove" -> keys.remove()
            }
            cancelled.await()
            assertTrue(call.isCanceled())
            if (action == "stop") first.cancelAndJoin() else {
                val result = first.await() as AnthropicResult.Incomplete
                assertEquals(CANCELLED, result.problem)
                assertEquals("", result.partialText)
            }
            if (action == "supersede") assertTrue(previews.isEmpty())
        }
    }

    @Test fun nativeBlockBytesAndWholeReplay(): Unit = runBlocking {
        val scope = ReplayScope(lease.owner, lease.generation, workspace, model.id, ImageLimits.newId())
        fun file(rgb: Int) = syntheticImage(rgb).let { NativeAttachment(scope, it.record(), it) }
        val first = file(0xff0000)
        val last = file(0x00ff00)
        val archive = fixtures(first, last)
        val blocks = mutableListOf(Jpeg(first.record), Text("Q🌙"), Jpeg(last.record), Text("!"))
        val request = AnthropicBlockRequest(scope, blocks, 64, archive)
        blocks.clear()
        fun image(file: NativeAttachment): String {
            val data = Base64.getEncoder().encodeToString(file.content.image)
            return """{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"$data"}}"""
        }
        val content = """[${image(first)},{"type":"text","text":"Q🌙"},${image(last)},{"type":"text","text":"!"}]"""
        val body = """{"model":"claude-test","max_tokens":64,"stream":true,"messages":[{"role":"user","content":$content}]}"""
        val transport = AnthropicTextTransport.synthetic(keys) { req, _ ->
            assertArrayEquals(body.encodeToByteArray(), Buffer().also(req.body!!::writeTo).readByteArray())
            reply(req, wire)
        }
        val result = transport.stream(lease, workspace, selected, request) {}
        val encoded = AnthropicReplayCodec.encode(request, result)
        val payload = encoded.decodeToString(65)
        assertFalse("base64" in payload || "synthetic-key" in payload || "/9j/" in payload)
        val restored = AnthropicReplayCodec.decode(scope, encoded, archive)
        assertEquals(listOf("one🌙", " two"), restored.assistant.map { it.text })
        val rebuilt = AnthropicBlockRequest(restored.scope, restored.user, restored.maxTokens, archive)
        assertEquals(body, rebuilt.body)
        assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.encode(rebuilt, result) }

        val foreign = scope.copy(owner = ImageLimits.newId())
        for (other in listOf(foreign, scope.copy(generation = scope.generation + 1),
            scope.copy(workspace = "wrkspc_Other"), scope.copy(model = "claude-other"),
            scope.copy(conversation = ImageLimits.newId()))) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.decode(other, encoded, archive) }
        }
        for (files in listOf(fixtures(last), fixtures(NativeAttachment(foreign, first.record, first.content), last),
            fixtures(NativeAttachment(scope, first.record.copy(revision = 2), first.content), last),
            fixtures(NativeAttachment(scope, first.record, last.content), last))) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.decode(scope, encoded, files) }
        }
        for ((from, to) in listOf("anthropic" to "openrouter", "ANTHROPIC_API_KEY" to "OPENAI_API_KEY",
            "\"policy\":1" to "\"policy\":2", "\"version\":1" to "\"version\":2",
            "end_turn" to "max_tokens", "jpeg" to "url", "one🌙" to "",
            "\"stop\"" to "\"stop\":\"end_turn\",\"stop\"", "assistantTextBlocks" to "thinking")) {
            require(from in payload)
            val changed = payload.replaceFirst(from, to).encodeToByteArray()
            val recomputed = (digest(changed) + "\n").encodeToByteArray() + changed
            assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.decode(scope, recomputed, archive) }
        }
        val deep = ("[".repeat(5000) + "]".repeat(5000)).encodeToByteArray()
        val nested = (digest(deep) + "\n").encodeToByteArray() + deep
        assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.decode(scope, nested, archive) }
        encoded[encoded.lastIndex] = 0
        assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.decode(scope, encoded, archive) }
    }

    @Test fun noForeignDispatchOrPartialReplay(): Unit = runBlocking {
        val scope = ReplayScope(lease.owner, lease.generation, workspace, model.id, ImageLimits.newId())
        fun request(binding: ReplayScope) = AnthropicBlockRequest(binding, listOf(Text("question")), 1, fixtures())
        val transport = AnthropicTextTransport.synthetic(keys) { req, _ -> reply(req, partial) }
        val other = request(scope.copy(owner = ImageLimits.newId()))
        assertEquals(CHECK_ACCESS, problem(transport.stream(lease, workspace, selected, other) {}))
        val current = request(scope)
        val complete = AnthropicTextTransport.synthetic(keys) { req, _ -> reply(req, wire) }
            .stream(lease, workspace, selected, current) {}
        val textOnly = AnthropicReplayCodec.decode(scope, AnthropicReplayCodec.encode(current, complete), fixtures())
        assertEquals("question", (textOnly.user.single() as Text).text)
        assertEquals(scope, textOnly.scope)
        val result = transport.stream(lease, workspace, selected, current) {}
        assertEquals(INTERRUPTED, problem(result))
        assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.encode(current, result) }
    }

    @Test fun cleanEndTurnStillRequiresWholeReplayEligibility(): Unit = runBlocking {
        val scope = ReplayScope(lease.owner, lease.generation, workspace, model.id, ImageLimits.newId())
        val request = AnthropicBlockRequest(scope, List(2) { Text("q" + "\u0001".repeat(10_900)) }, 4096, fixtures())
        suspend fun complete(count: Int, text: String, last: String = text): AnthropicResult.Completed {
            val events = start + (0 until count).joinToString("") { block(it, if (it == count - 1) last else text) } + end
            return AnthropicTextTransport.synthetic(keys) { req, _ -> reply(req, events) }
                .stream(lease, workspace, selected, request) {} as AnthropicResult.Completed
        }
        val limit = complete(64, "a")
        val bytes = AnthropicReplayCodec.encode(request, limit)
        assertEquals(64, AnthropicReplayCodec.decode(scope, bytes, fixtures()).assistant.size)
        val tooMany = complete(65, "a")
        // Each escaped control adds six record bytes. Calibrate the final block against
        // the actual envelope so a generation with more digits cannot move the boundary.
        val chunk = "a" + "\\u0001".repeat(4095)
        val base = AnthropicReplayCodec.encode(request, complete(16, chunk, "a"))
        val room = 512 * 1024 - base.size
        val last = "a" + "\\u0001".repeat(room / 6) + "b".repeat(room % 6)
        val exact = AnthropicReplayCodec.encode(request, complete(16, chunk, last))
        assertEquals(512 * 1024, exact.size)
        assertEquals(16, AnthropicReplayCodec.decode(scope, exact, fixtures()).assistant.size)
        val tooLarge = complete(16, chunk, last + "b")
        assertEquals(65, tooMany.blocks.size)
        assertTrue(tooLarge.text.length <= 65_536)
        for (result in listOf(tooMany, tooLarge, unboundCompletion())) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicReplayCodec.encode(request, result) }
        }
    }

    private fun unboundCompletion(): AnthropicResult.Completed {
        val stream = AnthropicStream(model, Job())
        assertTrue(stream.feed(wire.encodeToByteArray()))
        return stream.finish() as AnthropicResult.Completed
    }
}

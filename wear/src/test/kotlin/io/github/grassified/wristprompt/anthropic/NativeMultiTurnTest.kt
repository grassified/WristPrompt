package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicUserBlock.*
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.images.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import javax.crypto.KeyGenerator

class NativeMultiTurnTest {
    private val fixture = NativeHistoryFixture()
    private val scope = fixture.scope
    private val lease = fixture.lease
    private val target = fixture.target
    private val archive = NativeArchive(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) { _, _ -> }
    private val rows = mutableListOf<NativePublication>()
    private val entry get() = rows.last().entry
    private fun history() = archive.history(scope, entry, rows)
    private fun file(color: Int, id: String = ImageLimits.newId(), revision: Long = 1): NativeAttachment {
        val content = syntheticImage(color)
        return NativeAttachment(scope, content.record(id).copy(revision = revision), content)
    }

    private fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
    private fun wire(answer: String) =
        event("message_start",
            ""","message":{"type":"message","role":"assistant","id":"msg","model":"claude-test","content":[],"stop_reason":null}""") +
            listOf(answer, " !").mapIndexed { i, text ->
                event("content_block_start", ""","index":$i,"content_block":{"type":"text","text":${JsonPrimitive(text)}}""") +
                    event("content_block_stop", ""","index":$i""")
            }.joinToString("") + event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + event("message_stop")

    private fun build(blocks: List<AnthropicUserBlock>, files: List<NativeAttachment> = emptyList(),
        history: NativeConversation? = rows.lastOrNull()?.let { history() },
        current: () -> Boolean = { true },
        validate: (LibraryImage, ImageContent) -> Unit = { _, _ -> }) =
        AnthropicTurn.fromSnapshots(scope, blocks, 1024, files,
            history?.let { NativeContinuation(it, target, lease) }, current, validate)

    private suspend fun send(turn: AnthropicTurn, answer: String, check: (String) -> Unit = {}): AnthropicResult {
        var calls = 0
        val transport = AnthropicTextTransport.synthetic(fixture.keys) { request, _ ->
            calls++
            check(Buffer().also(request.body!!::writeTo).readUtf8())
            fixture.reply(request, wire(answer))
        }
        val result = transport.stream(lease, scope.workspace, target.model, turn.request) {}
        assertEquals(1, calls)
        return result
    }

    private suspend fun save(turn: AnthropicTurn, answer: String = "A") {
        val replay = checkNotNull(AnthropicTurn.Replay.verify(turn, send(turn, answer)) { true })
        val prev = rows.lastOrNull()?.entry
        rows += archive.append(scope, 0, prev, prev?.revision ?: 0, if (prev == null) "title" else null, replay)
    }

    @Test fun exactOccurrencesAcrossRevisionsAndOnlyNewPairIsArchived(): Unit = runBlocking {
        val red = file(0xff0000)
        val green = file(0x00ff00)
        val blue = file(0x0000ff, red.record.id, 2)
        val next = file(0xeeeeee, red.record.id, 3)
        fun image(file: NativeAttachment): String {
            val data = Base64.getEncoder().encodeToString(file.content.image)
            return """{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"$data"}}"""
        }
        val expected = """{"model":"claude-test","max_tokens":1024,"stream":true,"messages":[""" +
            """{"role":"user","content":[${image(red)},{"type":"text","text":"a\nb"},${image(green)}]},""" +
            """{"role":"assistant","content":[{"type":"text","text":"old🌙"},{"type":"text","text":" !"}]},""" +
            """{"role":"user","content":[{"type":"text","text":"b"},${image(blue)}]},""" +
            """{"role":"assistant","content":[{"type":"text","text":"second"},{"type":"text","text":" !"}]},""" +
            """{"role":"user","content":[${image(next)},{"type":"text","text":"new"}]}]}"""
        save(build(listOf(Jpeg(red.record), Text("a\nb"), Jpeg(green.record)), listOf(green, red)), "old🌙")
        save(build(listOf(Text("b"), Jpeg(blue.record)), listOf(blue)), "second")
        val snapshot = history()
        snapshot.exchanges[0].attachment(0).image.fill(1)
        rows.first().record.fill(2)
        rows.last().photos.values.single().fill(3)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.exchanges as MutableList).clear() }
        val blocks = mutableListOf(Jpeg(next.record), Text("new"))
        val files = mutableListOf(next)
        val turn = build(blocks, files, snapshot)
        blocks.clear()
        files.clear()
        next.content.image.fill(0)
        next.content.thumbnail.fill(0)
        val result = send(turn, "latest") { assertEquals(expected, it) }
        val replay = checkNotNull(AnthropicTurn.Replay.verify(turn, result) { true })
        val published = archive.append(scope, 0, entry, 2, null, replay)
        val ref = published.photos.keys.single()
        assertEquals(2, ref.position)
        val exchange = archive.restore(scope, 0, 2, published.record, listOf(ref)) { published.photos.getValue(it) }
        assertEquals(2, exchange.user.size)
        assertEquals(next.record, (exchange.user.first() as Jpeg).record)
        assertEquals("new", (exchange.user.last() as Text).text)
        assertEquals(listOf("latest", " !"), exchange.assistant.map { it.text })
    }

    @Test fun substitutionReconstructionAndInterruptedStreamsCannotAuthorizeAppend(): Unit = runBlocking {
        save(build(listOf(Text("first"))))
        val original = rows.single()
        val snapshot = history()
        suspend fun prepare(history: NativeConversation) = AnthropicTurn.prepareContinuation(scope, history,
            target, lease, "next", null, { true }) { _, _ -> error("no image") }
        val foreign = scope.copy(conversation = ImageLimits.newId())
        assertTrue(runCatching {
            AnthropicTurn.prepareContinuation(foreign, snapshot, target, lease, "next", null, { true }) { _, _ -> }
        }.exceptionOrNull() is IllegalArgumentException)
        val turn = prepare(snapshot)
        val result = send(turn, "reply")
        val rebuilt = prepare(history())
        assertEquals(turn.request.body, rebuilt.request.body)
        assertNull(AnthropicTurn.Replay.verify(rebuilt, result) { true })
        val replay = checkNotNull(AnthropicTurn.Replay.verify(turn, result) { true })
        val partial = AnthropicTextTransport.synthetic(fixture.keys) { request, _ ->
            fixture.reply(request, wire("partial").substringBefore("event: message_stop"))
        }.stream(lease, scope.workspace, target.model, turn.request) {}
        assertTrue(partial is AnthropicResult.Incomplete)
        assertNull(AnthropicTurn.Replay.verify(turn, partial) { true })
        rows.clear()
        save(build(listOf(Text("fork"))))
        assertThrows(IllegalArgumentException::class.java) { archive.history(scope, entry, listOf(original)) }
        assertNull(AnthropicTurn.Replay.verify(prepare(history()), result) { true })
        for ((slot, stale) in listOf(0 to entry, 0 to original.entry.rename("renamed"), 1 to original.entry)) {
            assertThrows(IllegalArgumentException::class.java) {
                archive.append(scope, slot, stale, stale.revision, null, replay)
            }
        }
        val continuation = NativeContinuation(snapshot, target, lease)
        assertThrows(IllegalArgumentException::class.java) {
            AnthropicBlockRequest(scope.copy(conversation = ImageLimits.newId()), turn.request.user, 1024, fixtures(), continuation)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AnthropicBlockRequest(scope, turn.request.user, 4096, fixtures(), continuation)
        }
    }

    @Test fun historicalImageRequiresCurrentDiscoveryEvenForTextFollowUp(): Unit = runBlocking {
        val photo = file(1)
        save(build(listOf(Jpeg(photo.record)), listOf(photo)))
        val snapshot = history()
        suspend fun prepare(selected: AnthropicTarget) = AnthropicTurn.prepareContinuation(scope, snapshot,
            selected, lease, "text", null, { true }) { _, _ -> error("historical image consulted new files") }
        val turn = prepare(target)
        val result = send(turn, "answer")
        val pending = checkNotNull(AnthropicTurn.Replay.verify(turn, result) { true })
        fixture.images = false
        val textOnly = fixture.discover()
        for (selected in listOf(target, textOnly)) {
            assertTrue(runCatching { prepare(selected) }.exceptionOrNull() is IllegalArgumentException)
            val transport = AnthropicTextTransport.synthetic(fixture.keys) { _, _ -> error("unexpected dispatch") }
            val rejected = transport.stream(lease, scope.workspace, selected.model, turn.request) {}
            assertEquals(AnthropicProblem.UNSUPPORTED, (rejected as AnthropicResult.Incomplete).problem)
        }
        assertNull(AnthropicTurn.Replay.verify(turn, result) { true })
        assertThrows(IllegalArgumentException::class.java) { archive.append(scope, 0, entry, 1, null, pending) }
        val wrongWorkspace = AnthropicTarget(RouteSelection(InferenceRoute.ANTHROPIC_API_KEY, 1),
            "wrkspc_Other", textOnly.model, lease)
        assertThrows(IllegalArgumentException::class.java) { NativeContinuation(snapshot, wrongWorkspace, lease) }
        for (foreign in listOf(AnthropicKeyLease(lease.generation + 1, lease.owner, "fixture", lease.epoch),
            AnthropicKeyLease(lease.generation, ImageLimits.newId(), "fixture", lease.epoch),
            AnthropicKeyLease(lease.generation, lease.owner, "fixture", Any()))) {
            assertThrows(IllegalArgumentException::class.java) { NativeContinuation(snapshot, target, foreign) }
        }
    }

    @Test fun cumulativeOccurrencesAndWireOverflowFailBeforeNewImageValidation(): Unit = runBlocking {
        val files = List(6) { file(it) }
        save(build(files.map { Jpeg(it.record) }, files))
        build(listOf(Text("six")))
        val next = files.first()
        assertThrows(IllegalArgumentException::class.java) {
            build(listOf(Jpeg(next.record)), listOf(next)) { _, _ -> throw AssertionError() }
        }

        rows.clear()
        val large = files.take(4).map {
            val image = it.content
            val padded = ImageContent(image.image.copyOf(ImageLimits.MAX_IMAGE_BYTES), image.thumbnail, 8, 8)
            NativeAttachment(scope, padded.record(), padded)
        }
        save(build(listOf(Jpeg(large.first().record)), large.take(1)))
        val more = large.drop(1)
        assertThrows(IllegalArgumentException::class.java) {
            build(more.map { Jpeg(it.record) }, more) { _, _ -> throw AssertionError() }
        }
        val three = build(more.take(2).map { Jpeg(it.record) }, more.take(2))
        val continuation = NativeContinuation(history(), target, lease)
        fun size(n: Int, pad: Int = 0) = AnthropicBlockRequest.preflight(scope,
            three.request.user + Jpeg(more.last().record.copy(imageBytes = n)) + Text("x".repeat(1 + pad)),
            1024, continuation) {}
        val room = AnthropicBlockRequest.MAX_BODY - size(3)
        val last = (room / 4 + 1) * 3
        assertEquals(AnthropicBlockRequest.MAX_BODY, size(last, room % 4))
        assertThrows(IllegalArgumentException::class.java) { size(last + 1, room % 4) }
    }

    @Test fun cumulativeTextAndEscapedAssistantOverheadAreBounded(): Unit = runBlocking {
        val part = Text("a".repeat(16384))
        save(build(List(3) { part }))
        build(listOf(part))
        assertThrows(IllegalArgumentException::class.java) { build(listOf(part, Text("!"))) }
        rows.clear()
        save(build(listOf(Text("question"))), "a" + "\u0001".repeat(4000))
        assertThrows(IllegalArgumentException::class.java) {
            build(List(2) { Text("q" + "\u0001".repeat(10000)) })
        }
    }

    @Test fun cancellationAndValidationFailureDoNotReturnPartialTurns(): Unit = runBlocking {
        save(build(listOf(Text("history"))))
        val snapshot = history()
        var checks = 0
        assertThrows(CancellationException::class.java) {
            build(listOf(Text("new")), history = snapshot, current = { ++checks < 5 })
        }
        val photo = file(1)
        val blocks = listOf(Jpeg(photo.record))
        val files = listOf(photo)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            build(blocks, files, snapshot) { _, _ -> error("private payload") }
        }
        assertNull(failure.cause)
        assertEquals("Invalid native turn", failure.message)
        var active = true
        assertThrows(CancellationException::class.java) {
            build(blocks, files, snapshot, { active }) { _, _ -> active = false }
        }
        val entered = CompletableDeferred<Unit>()
        val resume = java.util.concurrent.CountDownLatch(1)
        val operation = async(Dispatchers.Default) {
            AnthropicTurn.prepareContinuation(scope, snapshot, target, lease, "text", null, {
                entered.complete(Unit)
                resume.await()
                isActive
            }) { _, _ -> }
        }
        entered.await()
        operation.cancel()
        resume.countDown()
        operation.join()
        assertTrue(operation.isCancelled)
    }
}

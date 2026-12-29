package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicUserBlock.*
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.images.digest
import io.github.grassified.wristprompt.storage.GcmRecord
import kotlinx.coroutines.Job
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class NativeArchiveTest {
    private val scope = ReplayScope(ImageLimits.newId(), 4, "wrkspc_Private", "claude-test", ImageLimits.newId())
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val archive = NativeArchive(key)
    private val request = AnthropicBlockRequest(scope, listOf(Text("private question"), Text("🌙")), 128, fixtures())
    private val title = "private title"
    private fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
    private fun complete(input: AnthropicBlockRequest, interrupted: Boolean = false): AnthropicResult {
        val stream = AnthropicStream(input, Job())
        val wire = event("message_start",
            ""","message":{"type":"message","role":"assistant","id":"msg_a","model":"claude-test","content":[],"stop_reason":null}""") +
            listOf("private answer", " Δ").mapIndexed { i, text ->
                event("content_block_start", ""","index":$i,"content_block":{"type":"text","text":"$text"}""") +
                    event("content_block_stop", ""","index":$i""")
            }.joinToString("") + event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + event("message_stop")
        check(stream.feed(wire.encodeToByteArray()))
        return stream.finish(interrupted)
    }

    private val candidate = AnthropicTurn.Replay.verifyText(request, complete(request))
    private fun first() = archive.append(scope, 0, null, 0, title, candidate)
    private fun rejects(block: () -> Unit) { assertThrows(Exception::class.java) { block() } }

    @Test fun authenticatedMetadataAndWholeBlocksSurviveReopen() {
        candidate.textBytes(scope).fill(0)
        val (entry, record) = first()
        val sealed = archive.seal(NativeCatalog(listOf(entry), 1))
        val reopened = NativeArchive(key)
        val metadata = reopened.open(sealed).entries.single()
        assertEquals(title, metadata.title)
        assertEquals(scope, metadata.scope)
        assertEquals(digest(record), metadata.hashes.single())
        val exchange = reopened.restore(scope, 0, 0, record)
        assertEquals(listOf("private question", "🌙"), exchange.user.map { (it as Text).text })
        assertEquals(listOf("private answer", " Δ"), exchange.assistant.map { it.text })
        assertEquals(128, exchange.maxTokens)
        assertFalse(first().second.contentEquals(record))
        for (needle in listOf(title, scope.workspace, scope.owner, scope.model, "private question", "private answer")) {
            assertFalse(needle in "${record.decodeToString()}${sealed.decodeToString()}$candidate$metadata${metadata.summary()}$exchange")
        }
    }

    @Test fun noForeignBindingOrReordering() {
        val (entry, record) = first()
        val history = NativeHistoryScope(scope.owner, scope.generation, scope.workspace, scope.model)
        assertTrue(history.includes(scope))
        for (other in listOf(scope.copy(owner = ImageLimits.newId()), scope.copy(generation = 5),
            scope.copy(workspace = "wrkspc_B"), scope.copy(model = "claude-other"),
            scope.copy(conversation = ImageLimits.newId()))) {
            assertEquals(other.conversation != scope.conversation, history.includes(other))
            rejects { archive.restore(other, 0, 0, record) }
            rejects { archive.append(other, 0, null, 0, title, candidate) }
            rejects { entry.requireLive(other, 1) }
        }
        rejects { archive.restore(scope, 1, 0, record) }
        rejects { archive.restore(scope, 0, 1, record) }
        val (next, second) = archive.append(scope, 0, entry, 1, null, candidate)
        assertEquals(entry.hashes + digest(second), next.hashes)
        rejects { archive.restore(scope, 0, 0, second) }
        rejects { archive.append(scope, 0, next, 1, null, candidate) }
        rejects { archive.append(scope, 0, next, 2, "replacement", candidate) }
    }

    @Test fun rejectCorruptionKeyMismatchAndUnknownVersions() {
        val (entry, record) = first()
        val sealed = archive.seal(NativeCatalog(listOf(entry), 1))
        val wrong = NativeArchive(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        rejects { wrong.open(sealed) }
        rejects { wrong.restore(scope, 0, 0, record) }
        for (index in listOf(0, 1, 16, record.lastIndex)) {
            rejects { archive.restore(scope, 0, 0, record.copyOf().also { it[index]++ }) }
        }
        for (index in listOf(0, 1, 16, sealed.lastIndex)) {
            rejects { archive.open(sealed.copyOf().also { it[index]++ }) }
        }
        rejects { archive.open(record) }
        rejects { archive.open(ByteArray(NativeArchive.MAX_CATALOG + 1)) }
        rejects { archive.restore(scope, 0, 0, record.dropLast(1).toByteArray()) }
        rejects { NativeCatalog(listOf(entry), 2) }
        rejects { NativeCatalog(listOf(entry, entry), 1) }
    }

    @Test fun authenticatedDomainAndCatalogVersionArePinned() {
        val domain = "wristprompt/native/1/anthropic/ANTHROPIC_API_KEY/1/2026-10-21"
        val aad = "$domain/exchange/0/0/${Json.encodeToString(scope)}"
        val record = first().second
        assertArrayEquals(candidate.textBytes(scope), GcmRecord.decrypt(record, key, aad.encodeToByteArray()))
        for ((from, to) in listOf("anthropic" to "openrouter", "ANTHROPIC_API_KEY" to "OPENAI_API_KEY",
            "/1/2026" to "/2/2026", "2026-10-21" to "2026-10-22")) {
            rejects { GcmRecord.decrypt(record, key, aad.replace(from, to).encodeToByteArray()) }
        }
        for (body in listOf("""{"entries":[],"version":2}""", """{"entries":[],"version":1,"version":1}""")) {
            val sealed = GcmRecord.encrypt(body.encodeToByteArray(), key, "$domain/catalog".encodeToByteArray())
            rejects { archive.open(sealed) }
        }
    }

    @Test fun incompleteRebuiltAndImageInputsCannotBecomeTextCandidates() {
        rejects { AnthropicTurn.Replay.verifyText(request, complete(request, true)) }
        val rebuilt = AnthropicBlockRequest(scope, request.user, request.maxTokens, fixtures())
        rejects { AnthropicTurn.Replay.verifyText(rebuilt, complete(request)) }
        val image = syntheticImage(0)
        val file = NativeAttachment(scope, image.record(), image)
        val withImage = AnthropicBlockRequest(scope, request.user + Jpeg(file.record), 128, fixtures(file))
        val result = complete(withImage)
        val bytes = AnthropicReplayCodec.encode(withImage, result)
        rejects { AnthropicTurn.Replay.verifyText(withImage, result) }
        rejects { AnthropicTurn.Replay.decodeText(scope, bytes) }
    }

    @Test fun revisionsAndTombstonesCannotWrapOrResurrect() {
        val entry = first().first
        val renamed = entry.rename("another")
        assertEquals(2L, renamed.revision)
        assertEquals(entry.hashes, renamed.hashes)
        for (bad in listOf("", " ", "\ud800", "a".repeat(121))) rejects { entry.rename(bad) }
        val deleted = renamed.tombstone()
        assertEquals(3L, deleted.revision)
        assertTrue(deleted.deleted && deleted.title.isEmpty() && deleted.bytes == 0)
        for (revision in 0L..3L) rejects { archive.append(scope, 0, deleted, revision, null, candidate) }
        rejects { NativeEntry(scope, title, Long.MAX_VALUE, entry.hashes, entry.bytes).rename("new") }
    }

    @Test fun enforceAllCatalogQuotasIncludingDeletedIds() {
        val (entry, _) = first()
        fun rows(count: Int, bytes: Int = entry.bytes) = List(count) {
            NativeEntry(scope.copy(conversation = ImageLimits.newId()), title, 1, entry.hashes, bytes)
        }
        val limit = 2 * 1024 * 1024
        NativeCatalog(rows(4, limit), 1)
        rejects { NativeCatalog(rows(5, limit), 1) }
        rejects { rows(1, limit + 1) }
        NativeCatalog(rows(32), 1)
        rejects { NativeCatalog(rows(33), 1) }
        NativeCatalog(rows(128).map { it.tombstone() }, 1)
        rejects { NativeCatalog(rows(129).map { it.tombstone() }, 1) }
        var current = entry
        repeat(15) { current = archive.append(scope, 0, current, current.revision, null, candidate).first }
        rejects { archive.append(scope, 0, current, 16, null, candidate) }
    }
}

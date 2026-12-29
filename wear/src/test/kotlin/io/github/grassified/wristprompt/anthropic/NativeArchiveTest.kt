package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicUserBlock.*
import io.github.grassified.wristprompt.images.ImageFileStore
import io.github.grassified.wristprompt.images.LibraryImage
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.images.digest
import io.github.grassified.wristprompt.storage.GcmRecord
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import javax.imageio.ImageIO
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator

class NativeArchiveTest {
    private val fixture = NativeHistoryFixture()
    private val scope = fixture.scope
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val archive = NativeArchive(key)
    private val request = AnthropicBlockRequest(scope, listOf(Text("private question"), Text("🌙")), 1024, fixtures())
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
    private val rows = mutableMapOf<String, NativePublication>()
    private fun NativePublication.remember() = also { rows[entry.hashes.last()] = this }
    private fun continuation(entry: NativeEntry): NativeContinuation {
        val history = images.history(scope, entry, entry.hashes.map(rows::getValue))
        return NativeContinuation(history, fixture.target, fixture.lease)
    }

    private fun after(entry: NativeEntry): AnthropicTurn.Replay {
        val next = AnthropicBlockRequest(scope, request.user, 1024, fixtures(), continuation(entry))
        return AnthropicTurn.Replay.verifyText(next, complete(next))
    }

    private fun first() = archive.append(scope, 0, null, 0, title, candidate).remember()
    private fun rejects(block: () -> Unit) { assertThrows(Exception::class.java) { block() } }

    @Test fun authenticatedMetadataAndWholeBlocksSurviveReopen() {
        candidate.textBytes(scope, null, 0).fill(0)
        val (entry, record) = first()
        val sealed = archive.seal(NativeCatalog(listOf(entry), 1))
        val reopened = NativeArchive(key)
        val metadata = reopened.open(sealed, 1).entries.single()
        assertEquals(title, metadata.title)
        assertEquals(scope, metadata.scope)
        assertEquals(digest(record), metadata.hashes.single())
        val exchange = reopened.restore(scope, 0, 0, record)
        assertEquals(listOf("private question", "🌙"), exchange.user.map { (it as Text).text })
        assertEquals(listOf("private answer", " Δ"), exchange.assistant.map { it.text })
        assertEquals(1024, exchange.maxTokens)
        assertFalse(first().record.contentEquals(record))
        for (needle in listOf(title, scope.workspace, scope.owner, scope.model, "private question", "private answer")) {
            assertFalse(needle in "${record.decodeToString()}${sealed.decodeToString()}$candidate$metadata${metadata.summary()}$exchange")
        }
    }

    @Test fun cannotRebaseCompletedReplayWithUpdatedRevision() {
        val entry = first().entry
        rejects { archive.append(scope, 0, entry, 1, null, candidate) }
    }

    @Test fun rewrappingTheSameCompletionCannotAuthorizeAnotherPosition() {
        val entry = first().entry
        val again = AnthropicTurn.Replay.verifyText(request, candidate.result)
        rejects { archive.append(scope, 0, entry, 1, null, again) }
    }

    @Test fun aDifferentFirstTurnCannotBecomeASecondTurn() {
        val competitor = AnthropicBlockRequest(scope, listOf(Text("different")), 128, fixtures())
        val other = AnthropicTurn.Replay.verifyText(competitor, complete(competitor))
        val entry = first().entry
        rejects { archive.append(scope, 0, entry, 1, null, other) }
    }

    @Test fun sameTextDistinctCompletionsAndUncertainCommit() {
        val entry = first().entry
        val second = after(entry)
        assertArrayEquals(candidate.textBytes(scope, null, 0), second.textBytes(scope, entry, 0))
        // Preparing an encrypted row is not publication. Only the committed catalog advances the prefix.
        archive.append(scope, 0, entry, 1, null, second)
        val (next, _) = archive.append(scope, 0, entry, 1, null, second)
        val reopened = NativeArchive(key).open(archive.seal(NativeCatalog(listOf(next), 1)), 1).entries.single()
        assertEquals(2, reopened.hashes.size)
        rejects { archive.append(scope, 0, reopened, 2, null, second) }
        rejects { archive.append(scope, 0, reopened, 2, null, after(entry)) }
    }

    @Test fun expectedRevisionPositionAndExactOrderedHistoryMustAllMatch() {
        val entry = first().entry
        val pending = after(entry)
        rejects { archive.append(scope, 0, null, 0, title, pending) }
        rejects { archive.append(scope, 0, entry.rename("new"), 2, null, pending) }
        val fork = first().entry
        rejects { archive.append(scope, 0, fork, 1, null, pending) }
        val (next, _) = archive.append(scope, 0, entry, 1, null, pending).remember()
        val third = after(next)
        val reordered = NativeEntry(scope, title, 2, next.hashes.reversed(), next.bytes)
        rejects { archive.append(scope, 0, reordered, 2, null, third) }
        rejects { archive.append(scope, 0, entry.rename("new"), 2, null, third) }
        rejects { continuation(entry.tombstone()) }
        val rebound = AnthropicBlockRequest(scope, request.user, 1024, fixtures(), continuation(entry))
        rejects { AnthropicTurn.Replay.verifyText(rebound, candidate.result) }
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
        val (next, second) = archive.append(scope, 0, entry, 1, null, after(entry))
        assertEquals(entry.hashes + digest(second), next.hashes)
        rejects { archive.restore(scope, 0, 0, second) }
        rejects { archive.append(scope, 0, next, 1, null, candidate) }
        rejects { archive.append(scope, 0, next, 2, "replacement", candidate) }
    }

    @Test fun rejectCorruptionKeyMismatchAndUnknownVersions() {
        val (entry, record) = first()
        val sealed = archive.seal(NativeCatalog(listOf(entry), 1))
        val wrong = NativeArchive(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())
        rejects { wrong.open(sealed, 1) }
        rejects { wrong.restore(scope, 0, 0, record) }
        for (index in listOf(0, 1, 16, record.lastIndex)) {
            rejects { archive.restore(scope, 0, 0, record.copyOf().also { it[index]++ }) }
        }
        for (index in listOf(0, 1, 16, sealed.lastIndex)) {
            rejects { archive.open(sealed.copyOf().also { it[index]++ }, 1) }
        }
        rejects { archive.open(record, 1) }
        rejects { archive.open(ByteArray(NativeArchive.MAX_CATALOG + 1), 1) }
        rejects { archive.restore(scope, 0, 0, record.dropLast(1).toByteArray()) }
        rejects { NativeCatalog(listOf(entry), 3) }
        rejects { NativeCatalog(listOf(entry, entry), 1) }
    }

    @Test fun authenticatedDomainAndCatalogVersionArePinned() {
        val domain = "wristprompt/native/1/anthropic/ANTHROPIC_API_KEY/1/2026-10-21"
        val aad = "$domain/exchange/0/0/${Json.encodeToString(scope)}"
        val record = first().record
        assertArrayEquals(candidate.textBytes(scope, null, 0), GcmRecord.decrypt(record, key, aad.encodeToByteArray()))
        for ((from, to) in listOf("anthropic" to "openrouter", "ANTHROPIC_API_KEY" to "OPENAI_API_KEY",
            "/1/2026" to "/2/2026", "2026-10-21" to "2026-10-22")) {
            rejects { GcmRecord.decrypt(record, key, aad.replace(from, to).encodeToByteArray()) }
        }
        for (body in listOf("""{"entries":[],"version":2}""", """{"entries":[],"version":1,"version":1}""")) {
            val sealed = GcmRecord.encrypt(body.encodeToByteArray(), key, "$domain/catalog".encodeToByteArray())
            rejects { archive.open(sealed, 1) }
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
        val entry = first().entry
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
        val full = NativeCatalog(rows(128).map { it.tombstone() }, 1)
        rejects { full.replace(128, entry) }
        val lastLive = NativeCatalog(full.entries.take(127) + entry, 1)
        val renamed = lastLive.replace(127, entry.rename("allowed"))
        assertTrue(renamed.replace(127, renamed.entries.last().tombstone()).entries.all { it.deleted })
        rejects { NativeCatalog(rows(129).map { it.tombstone() }, 1) }
        var current = entry
        repeat(15) { current = archive.append(scope, 0, current, current.revision, null, after(current)).remember().entry }
        rejects { after(current) }
        rejects { NativeEntry(scope, title, 17, current.hashes + current.hashes.first(), current.bytes) }
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun interleavedImagesSurviveLibraryDeletionWithoutSubstitution() = runBlocking {
        val library = ImageFileStore(temp.newFolder())
        val sources = listOf(syntheticImage(0xff0000), syntheticImage(0x0000ff))
        val records = library.importBatch(2) { sources[it] }.records
        val files = NativePhotos(library, records).snapshot(scope) { true }
        val blocks = listOf(Jpeg(records.last()), Text("between"), Jpeg(records.first()))
        val turn = AnthropicTurn.fromSnapshots(scope, blocks, 128, files, null, { true }) { _, _ -> }
        val replay = checkNotNull(AnthropicTurn.Replay.verify(turn, complete(turn.request)) { true })
        library.delete(records.first().id)
        val row = images.append(scope, 0, null, 0, title, replay)
        library.delete(records.last().id)
        assertTrue(library.images.value.isEmpty())
        val refs = row.entry.photos
        assertEquals(listOf(0, 2), refs.map { it.block })
        val restored = images.restore(scope, 0, 0, row.record, refs) { row.photos.getValue(it) }
        assertArrayEquals(sources.last().image, restored.attachment(0).image)
        assertArrayEquals(sources.first().thumbnail, restored.attachment(2).thumbnail)
        rejects { images.restore(scope, 0, 0, row.record, refs.take(1)) { row.photos.getValue(it) } }
        rejects { images.restore(scope, 0, 0, row.record, refs) { row.photos.getValue(refs.last()) } }
        var reads = 0
        assertThrows(CancellationException::class.java) {
            images.restore(scope, 0, 0, row.record, refs) {
                if (++reads == 2) throw CancellationException()
                row.photos.getValue(it)
            }
        }
        assertEquals(2, reads)
    }

    private val photo = syntheticImage(0xff0000).also {
        syntheticImage(0x00ff00).thumbnail.copyInto(it.thumbnail)
    }
    private val image = photo.record().copy(revision = 7)
    private val images = NativeArchive(key) { record, file ->
        for (bytes in listOf(file.image, file.thumbnail)) {
            val bitmap = checkNotNull(ImageIO.read(bytes.inputStream()))
            require(bitmap.width == record.width && bitmap.height == record.height)
        }
    }

    private fun photoCandidate(entry: NativeEntry? = null) = runBlocking {
        val turn = AnthropicTurn.fromSnapshots(scope, listOf(Text("before"), Jpeg(image), Text("after")), 1024,
            listOf(NativeAttachment(scope, image, photo)), entry?.let(::continuation), { true }) { _, _ -> }
        checkNotNull(AnthropicTurn.Replay.verify(turn, complete(turn.request)) { true })
    }

    @Test fun callerMutationAfterPreparationCannotChangeReplay() = runBlocking {
        val original = photo.image.copyOf()
        val thumbnail = photo.thumbnail.copyOf()
        val turn = AnthropicTurn.fromSnapshots(scope, listOf(Jpeg(image), Text("after")), 128,
            listOf(NativeAttachment(scope, image, photo)), null, { true }) { _, _ -> }
        photo.image.fill(0)
        photo.thumbnail.fill(0)
        val replay = checkNotNull(AnthropicTurn.Replay.verify(turn, complete(turn.request)) { true })
        val row = images.append(scope, 0, null, 0, title, replay)
        val file = images.restore(scope, 0, 0, row.record, row.entry.photos) { row.photos.getValue(it) }.attachment(0)
        assertArrayEquals(original, file.image)
        assertArrayEquals(thumbnail, file.thumbnail)
    }

    @Test fun repeatedIdentitiesStayBoundToEachOccurrenceAndSnapshot() {
        val first = photoCandidate()
        rejects { first.textBytes(scope, null, 0) }
        val one = images.append(scope, 0, null, 0, title, first).remember()
        val second = photoCandidate(one.entry)
        val two = images.append(scope, 0, one.entry, 1, null, second)
        rejects { images.append(scope, 0, two.entry, 2, null, second) }
        rejects { images.append(scope, 0, one.entry.rename("changed"), 2, null, second) }
        val fork = one.entry.photos.single().copy(hash = two.entry.photos.last().hash)
        val different = NativeEntry(scope, title, 1, one.entry.hashes, one.entry.bytes, listOf(fork))
        rejects { images.append(scope, 0, different, 1, null, second) }
        val sealed = images.seal(NativeCatalog(listOf(two.entry), 2))
        rejects { images.open(sealed, 1) }
        val entry = images.open(sealed, 2).entries.single()
        assertEquals(listOf(0, 1), entry.photos.map { it.position })
        assertNotEquals(entry.photos[0].hash, entry.photos[1].hash)
        assertTrue(entry.tombstone().photos.isEmpty())
        val original = photo.image.copyOf()
        val thumbnail = photo.thumbnail.copyOf()
        photo.image.fill(0)
        photo.thumbnail.fill(0)
        val published = images.append(scope, 0, null, 0, title, first)
        val saved = images.restore(scope, 0, 0, published.record, published.entry.photos) {
            published.photos.getValue(it)
        }.attachment(1)
        assertArrayEquals(original, saved.image)
        assertArrayEquals(thumbnail, saved.thumbnail)
        for ((index, row) in listOf(one, two).withIndex()) {
            val ref = entry.photos[index]
            val payload = row.photos.getValue(ref)
            assertEquals(original.size + thumbnail.size + 29, payload.size)
            val exchange = images.restore(scope, 0, index, row.record, listOf(ref)) { payload }
            assertEquals(image, (exchange.user[1] as Jpeg).record)
            exchange.attachment(1).image.fill(1)
            assertArrayEquals(original, exchange.attachment(1).image)
            assertArrayEquals(thumbnail, exchange.attachment(1).thumbnail)
            rejects { exchange.attachment(0) }
            rejects { images.restore(scope, 0, index, row.record) }
            rejects { images.restore(scope, 0, index, row.record, listOf(ref, ref)) { payload } }
            rejects { images.restore(scope, 0, index, row.record, listOf(ref)) { payload.copyOf().also { it[15]++ } } }
            rejects { images.restore(scope, 0, index, row.record, listOf(ref)) { ByteArray(NativePhotoRef.MAX_BYTES + 1) } }
        }
    }

    @Test fun gcmBindsEveryScopeFieldBlockMetadataAndExactExchangeEvenWithMatchingCiphertextHash() {
        val row = images.append(scope, 0, null, 0, title, photoCandidate())
        val ref = row.entry.photos.single()
        val payload = row.photos.getValue(ref)
        val cipher = NativePhotoCipher(key)
        val hash = row.entry.hashes.single()
        fun open(binding: ReplayScope = scope, slot: Int = 0, prefix: String = hash,
            reference: NativePhotoRef = ref, record: LibraryImage = image) =
            cipher.open(binding, slot, prefix, reference, record, payload)
        assertArrayEquals(photo.thumbnail, open().content.thumbnail)
        for (foreign in listOf(scope.copy(owner = ImageLimits.newId()), scope.copy(generation = 5),
            scope.copy(workspace = "wrkspc_B"), scope.copy(model = "claude-other"),
            scope.copy(conversation = ImageLimits.newId()))) rejects { open(foreign) }
        rejects { open(slot = 1) }
        rejects { open(prefix = digest(payload)) }
        rejects { open(reference = ref.copy(position = 1)) }
        rejects { open(reference = ref.copy(block = 2)) }
        for (changed in listOf(image.copy(id = ImageLimits.newId()), image.copy(revision = 8),
            image.copy(width = 9), image.copy(height = 9), image.copy(imageDigest = ref.hash),
            image.copy(thumbDigest = ref.hash), image.copy(imageBytes = image.imageBytes - 1,
                thumbBytes = image.thumbBytes + 1))) rejects { open(record = changed) }
    }

    @Test fun cancellationAndInvalidSnapshotsExcludeWholePair() {
        val replay = photoCandidate()
        val cancelled = NativeArchive(key, { throw CancellationException() }) { _, _ -> }
        assertThrows(CancellationException::class.java) { cancelled.append(scope, 0, null, 0, title, replay) }
        val mutating = NativeArchive(key) { _, content -> content.thumbnail.fill(0) }
        rejects { mutating.append(scope, 0, null, 0, title, replay) }
        photo.thumbnail[0]++
        rejects { photoCandidate() }
    }

    @Test fun attachmentQuotasIncludeDuplicatesAndRecoverOnlyAfterTombstone() {
        val hash = digest(byteArrayOf(1))
        fun entry(count: Int, bytes: Int) = NativeEntry(scope.copy(conversation = ImageLimits.newId()),
            title, 3, listOf(hash, hash, hash), 1024, List(count) {
                NativePhotoRef(it / 6, it % 6, bytes, hash)
            })
        val half = 512 * 1024
        val full = NativeCatalog(List(2) { entry(8, half) }, 2)
        rejects { full.replace(2, entry(1, 31)) }
        full.replace(1, full.entries.last().tombstone()).replace(2, entry(8, half))
        rejects { entry(8, half + 1) }
        rejects { entry(1, NativePhotoRef.MAX_BYTES + 1) }
        rejects { entry(13, 31) }
        val many = NativeCatalog(List(4) { entry(12, 31) }, 2)
        rejects { many.replace(4, entry(1, 31)) }
        rejects { NativeCatalog(many.entries, 1) }
    }
}

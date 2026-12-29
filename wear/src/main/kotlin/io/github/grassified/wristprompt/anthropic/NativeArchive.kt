package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.images.*
import io.github.grassified.wristprompt.storage.GcmRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.crypto.SecretKey

internal class NativeHistoryScope(
    private val owner: String, private val generation: Long, private val workspace: String, private val model: String,
) {
    fun includes(scope: ReplayScope) = owner == scope.owner && generation == scope.generation &&
        workspace == scope.workspace && model == scope.model
}

internal class NativeSummary(val scope: ReplayScope, val title: String, val revision: Long, val count: Int)
internal class NativeConversation(entry: NativeEntry, val exchanges: List<NativeExchange>) {
    val summary = entry.summary()
    val appendTarget = NativeAppendTarget(entry)
}

/** Captured before request construction. The ordered prefix fixes both history and next position. */
internal class NativeAppendTarget(entry: NativeEntry) {
    private val scope = entry.scope
    private val revision = entry.revision
    private val prefix = entry.hashes.toList()
    private val photos = entry.photos.toList()

    init { require(!entry.deleted) }

    fun requireMatch(current: NativeEntry) {
        current.requireLive(scope, revision)
        require(current.hashes == prefix && current.photos == photos)
    }
}

/** A slot is permanent. Even deletion retains the authenticated scope and advances revision. */
@Serializable
internal class NativeEntry(
    val scope: ReplayScope,
    val title: String,
    val revision: Long,
    val hashes: List<String>,
    val bytes: Int,
    val photos: List<NativePhotoRef> = emptyList(),
) {
    val deleted get() = hashes.isEmpty()
    fun summary() = NativeSummary(scope, title, revision, hashes.size)

    init {
        require(revision > 0 && revision >= hashes.size)
        require(photos.size <= 12 && photos.sumOf { it.bytes } <= 4 * 1024 * 1024)
        var last = -1
        photos.forEach {
            val index = it.position * AnthropicBlockRequest.MAX_BLOCKS + it.block
            require(it.position in hashes.indices && index > last)
            last = index
        }
        require(photos.groupingBy { it.position }.eachCount().values.all { it <= ImageLimits.MAX_BATCH })
        if (deleted) require(title.isEmpty() && bytes == 0 && revision > 1)
        else {
            require(title.length in 1..120 && title.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(title))
            require(hashes.size <= 16 && hashes.all { it.matches(Regex("[0-9a-f]{64}")) })
            require(bytes in 1..2 * 1024 * 1024)
        }
    }

    fun requireLive(expected: ReplayScope, expectedRevision: Long) {
        require(!deleted && expected == scope && revision == expectedRevision)
    }

    fun rename(value: String) = NativeEntry(scope, value, Math.addExact(revision, 1), hashes, bytes, photos)
    fun tombstone() = NativeEntry(scope, "", Math.addExact(revision, 1), emptyList(), 0)
}

@Serializable
internal class NativeCatalog(val entries: List<NativeEntry>, val version: Int) {
    init {
        require(version in 1..2 && entries.size <= 128 && entries.count { !it.deleted } <= 32)
        require(entries.distinctBy { it.scope.conversation }.size == entries.size)
        require(entries.sumOf { it.bytes } <= 8 * 1024 * 1024)
        val photos = entries.flatMap { it.photos }
        require(version == 2 || photos.isEmpty())
        require(photos.size <= 48 && photos.sumOf { it.bytes.toLong() } <= 8L * 1024 * 1024)
    }

    fun slot(scope: ReplayScope): Int = entries.indexOfFirst { it.scope.conversation == scope.conversation }

    fun replace(slot: Int, next: NativeEntry): NativeCatalog {
        val updated = entries.toMutableList()
        if (slot == entries.size) updated.add(next) else updated[slot] = next
        return NativeCatalog(updated, version)
    }
}

/** Authenticate the entire directory, including the ordered ciphertext commitments for every slot. */
internal class NativeArchive(
    private val key: SecretKey,
    private val checkActive: () -> Unit = {},
    private val validate: (LibraryImage, ImageContent) -> Unit = { image, file -> AndroidImages.validate(image, file) },
) {
    private val cipher = NativePhotoCipher(key)
    private val checkImage: (LibraryImage, ImageContent) -> Unit = { image, file ->
        checkActive()
        validate(image, file)
        checkActive()
    }

    companion object {
        const val MAX_CATALOG = 256 * 1024
        const val MAX_EXCHANGE = AnthropicReplayCodec.MAX_BYTES + 29
        val domain = "wristprompt/native/1/anthropic/${InferenceRoute.ANTHROPIC_API_KEY.name}/" +
            "$ANTHROPIC_BILLING_POLICY/${AnthropicMessages.VERSION}"
        private fun catalogAad(version: Int) = when (version) {
            1 -> "$domain/catalog"
            2 -> "$domain/catalog/2"
            else -> error("Unknown catalog")
        }.encodeToByteArray()
    }

    private fun aad(scope: ReplayScope, slot: Int, position: Int) =
        "$domain/exchange/$slot/$position/${Json.encodeToString(scope)}".encodeToByteArray()

    fun seal(catalog: NativeCatalog): ByteArray {
        val bytes = Json.encodeToString(catalog).encodeToByteArray()
        require(bytes.size <= MAX_CATALOG - 29)
        return GcmRecord.encrypt(bytes, key, catalogAad(catalog.version))
    }

    fun open(record: ByteArray, version: Int): NativeCatalog {
        require(record.size in 30..MAX_CATALOG)
        val source = GcmRecord.decrypt(record, key, catalogAad(version)).decodeToString(throwOnInvalidSequence = true)
        val catalog = Json.decodeFromString<NativeCatalog>(source)
        require(catalog.version == version && Json.encodeToString(catalog) == source)
        return catalog
    }

    fun append(scope: ReplayScope, slot: Int, previous: NativeEntry?, revision: Long,
        initialTitle: String?, candidate: AnthropicTurn.Replay): NativePublication {
        if (previous == null) require(revision == 0L && initialTitle != null)
        else {
            previous.requireLive(scope, revision)
            require(initialTitle == null)
        }
        val hashes = previous?.hashes.orEmpty()
        val (bytes, exchange) = candidate.forArchive(scope, previous, checkImage)
        checkActive()
        val record = GcmRecord.encrypt(bytes, key, aad(scope, slot, hashes.size))
        require(record.size <= MAX_EXCHANGE)
        val hash = digest(record)
        val photos = cipher.seal(exchange, slot, hashes.size, hash, checkActive)
        val next = NativeEntry(scope, previous?.title ?: requireNotNull(initialTitle), Math.addExact(revision, 1),
            hashes + hash, (previous?.bytes ?: 0) + record.size, previous?.photos.orEmpty() + photos.keys)
        return NativePublication(next, record, photos)
    }

    fun restore(scope: ReplayScope, slot: Int, position: Int, record: ByteArray,
        photos: List<NativePhotoRef> = emptyList(),
        read: (NativePhotoRef) -> ByteArray = { error("Missing attachment") }): NativeExchange {
        checkActive()
        require(record.size in 30..MAX_EXCHANGE)
        val bytes = GcmRecord.decrypt(record, key, aad(scope, slot, position))
        if (photos.isEmpty()) return AnthropicTurn.Replay.decodeText(scope, bytes)
        val hash = digest(record)
        val pending = photos.iterator()
        val exchange = AnthropicReplayCodec.decode(scope, bytes) { block, image ->
            checkActive()
            val ref = pending.next()
            require(ref.position == position && ref.block == block)
            AnthropicAttachments(checkImage) { _, _ -> cipher.open(scope, slot, hash, ref, image, read(ref)) }
        }
        require(!pending.hasNext())
        return exchange
    }
}

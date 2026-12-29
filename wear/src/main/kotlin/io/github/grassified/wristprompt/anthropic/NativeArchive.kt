package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.images.digest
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

    init { require(!entry.deleted) }

    fun requireMatch(current: NativeEntry) {
        current.requireLive(scope, revision)
        require(current.hashes == prefix)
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
) {
    val deleted get() = hashes.isEmpty()
    fun summary() = NativeSummary(scope, title, revision, hashes.size)

    init {
        require(revision > 0 && revision >= hashes.size)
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

    fun rename(value: String) = NativeEntry(scope, value, Math.addExact(revision, 1), hashes, bytes)
    fun tombstone() = NativeEntry(scope, "", Math.addExact(revision, 1), emptyList(), 0)
}

@Serializable
internal class NativeCatalog(val entries: List<NativeEntry>, val version: Int) {
    init {
        require(version == 1 && entries.size <= 128 && entries.count { !it.deleted } <= 32)
        require(entries.distinctBy { it.scope.conversation }.size == entries.size)
        require(entries.sumOf { it.bytes } <= 8 * 1024 * 1024)
    }

    fun slot(scope: ReplayScope): Int = entries.indexOfFirst { it.scope.conversation == scope.conversation }

    fun replace(slot: Int, next: NativeEntry): NativeCatalog {
        val updated = entries.toMutableList()
        if (slot == entries.size) updated.add(next) else updated[slot] = next
        return NativeCatalog(updated, version)
    }
}

/** Authenticate the entire directory, including the ordered ciphertext commitments for every slot. */
internal class NativeArchive(private val key: SecretKey) {
    companion object {
        const val MAX_CATALOG = 256 * 1024
        const val MAX_EXCHANGE = AnthropicReplayCodec.MAX_BYTES + 29
        private val domain = "wristprompt/native/1/anthropic/${InferenceRoute.ANTHROPIC_API_KEY.name}/" +
            "$ANTHROPIC_BILLING_POLICY/${AnthropicMessages.VERSION}"
        private val catalogAad = "$domain/catalog".encodeToByteArray()
    }

    private fun aad(scope: ReplayScope, slot: Int, position: Int) =
        "$domain/exchange/$slot/$position/${Json.encodeToString(scope)}".encodeToByteArray()

    fun seal(catalog: NativeCatalog): ByteArray {
        val bytes = Json.encodeToString(catalog).encodeToByteArray()
        require(bytes.size <= MAX_CATALOG - 29)
        return GcmRecord.encrypt(bytes, key, catalogAad)
    }

    fun open(record: ByteArray): NativeCatalog {
        require(record.size in 30..MAX_CATALOG)
        val source = GcmRecord.decrypt(record, key, catalogAad).decodeToString(throwOnInvalidSequence = true)
        val catalog = Json.decodeFromString<NativeCatalog>(source)
        require(Json.encodeToString(catalog) == source)
        return catalog
    }

    fun append(scope: ReplayScope, slot: Int, previous: NativeEntry?, revision: Long,
        initialTitle: String?, candidate: AnthropicTurn.Replay): Pair<NativeEntry, ByteArray> {
        if (previous == null) require(revision == 0L && initialTitle != null)
        else {
            previous.requireLive(scope, revision)
            require(initialTitle == null)
        }
        val hashes = previous?.hashes.orEmpty()
        val record = GcmRecord.encrypt(candidate.textBytes(scope, previous), key, aad(scope, slot, hashes.size))
        require(record.size <= MAX_EXCHANGE)
        val next = NativeEntry(scope, previous?.title ?: requireNotNull(initialTitle), Math.addExact(revision, 1),
            hashes + digest(record), (previous?.bytes ?: 0) + record.size)
        return next to record
    }

    fun restore(scope: ReplayScope, slot: Int, position: Int, record: ByteArray): NativeExchange {
        require(record.size in 30..MAX_EXCHANGE)
        val bytes = GcmRecord.decrypt(record, key, aad(scope, slot, position))
        return AnthropicTurn.Replay.decodeText(scope, bytes)
    }
}

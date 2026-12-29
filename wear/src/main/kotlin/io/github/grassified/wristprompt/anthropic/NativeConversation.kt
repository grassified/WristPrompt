package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.AnthropicKeyLease
import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.images.LibraryImage
import io.github.grassified.wristprompt.images.digest
import java.util.Collections

/** No constructor from caller-supplied entries, decoded exchanges or display data. */
internal class NativeConversation private constructor(
    slot: Int, entry: NativeEntry, catalog: NativeCatalog, val exchanges: List<NativeExchange>,
) {
    val summary = entry.summary()
    val appendTarget = NativeAppendTarget(slot, entry)
    private val freeBytes = minOf(NativeEntry.MAX_BYTES - entry.bytes,
        NativeCatalog.MAX_BYTES - catalog.entries.sumOf { it.bytes })
    private val freePhotos = minOf(NativeEntry.MAX_PHOTOS - entry.photos.size,
        NativeCatalog.MAX_PHOTOS - catalog.entries.sumOf { it.photos.size })
    private val freePhotoBytes = minOf(NativeEntry.MAX_PHOTO_BYTES - entry.photos.sumOf { it.bytes },
        NativeCatalog.MAX_BYTES - catalog.entries.sumOf { row -> row.photos.sumOf { it.bytes } })

    fun checkCapacity(user: List<AnthropicUserBlock>, tokens: Int) {
        require(summary.count < NativeEntry.MAX_TURNS && summary.revision < Long.MAX_VALUE)
        val photos = user.filterIsInstance<AnthropicUserBlock.Jpeg>()
        require(photos.size <= freePhotos && photos.sumOf { sealedBytes(it.record) } <= freePhotoBytes)
        require(AnthropicReplayCodec.minimumBytes(summary.scope, user, tokens) + 29 <= freeBytes)
    }

    private fun sealedBytes(image: LibraryImage) = image.imageBytes + image.thumbBytes + 29

    /** The directory and its nested commitment lists stay immutable across row callbacks. */
    class Directory(private val archive: NativeArchive, sealed: ByteArray, version: Int) {
        val catalog = NativeCatalog(Collections.unmodifiableList(archive.open(sealed, version).entries.map {
            NativeEntry(it.scope, it.title, it.revision, Collections.unmodifiableList(it.hashes),
                it.bytes, Collections.unmodifiableList(it.photos))
        }), version)

        fun load(scope: ReplayScope, slot: Int, next: () -> ByteArray,
            photo: (NativePhotoRef) -> ByteArray): NativeConversation {
            val entry = catalog.entries[slot]
            require(entry.scope == scope && !entry.deleted)
            var total = 0
            val exchanges = entry.hashes.mapIndexed { position, expected ->
                val source = next()
                require(source.size in 30..NativeArchive.MAX_EXCHANGE)
                val record = source.copyOf()
                require(digest(record) == expected)
                total += record.size
                val refs = entry.photos.filter { it.position == position }
                archive.restore(scope, slot, position, record, refs) { ref ->
                    val payload = photo(ref)
                    require(payload.size == ref.bytes)
                    payload.copyOf()
                }
            }
            require(total == entry.bytes)
            return NativeConversation(slot, entry, catalog, Collections.unmodifiableList(exchanges))
        }
    }
}

/** Only the small immutable prefix survives into replay. */
internal class NativeAppendTarget(private val slot: Int, private val entry: NativeEntry) {
    fun requireMatch(current: NativeEntry, position: Int) {
        current.requireLive(entry.scope, entry.revision)
        require(slot == position && current.hashes == entry.hashes && current.photos == entry.photos &&
            current.bytes == entry.bytes)
    }
}

/** Keep discovery evidence, never the credential. */
internal class NativeContinuation(val history: NativeConversation, target: AnthropicTarget, lease: AnthropicKeyLease) {
    val model = target.model

    init {
        val scope = history.summary.scope
        require(target.route.route == InferenceRoute.ANTHROPIC_API_KEY && target.matches(lease))
        require(scope.matches(lease, target.workspace) && scope.model == model.id)
    }
}

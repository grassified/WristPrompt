package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.images.ImageContent
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.images.LibraryImage
import io.github.grassified.wristprompt.images.digest
import io.github.grassified.wristprompt.storage.GcmRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.crypto.SecretKey

/** Only the encrypted catalog carries sizes and commitments. One row per occurrence, never per ID. */
@Serializable
internal data class NativePhotoRef(val position: Int, val block: Int, val bytes: Int, val hash: String) {
    init {
        require(position in 0 until 16 && block in 0 until AnthropicBlockRequest.MAX_BLOCKS)
        require(bytes in 31..MAX_BYTES && hash.matches(Regex("[0-9a-f]{64}")))
    }

    fun checkRecord(payload: ByteArray) {
        require(payload.size == bytes && digest(payload) == hash)
    }

    override fun toString() = "NativePhotoRef([redacted])"

    companion object {
        const val MAX_BYTES = ImageLimits.MAX_IMAGE_BYTES + ImageLimits.MAX_THUMB_BYTES + 29
    }
}

internal data class NativePublication(
    val entry: NativeEntry,
    val record: ByteArray,
    val photos: Map<NativePhotoRef, ByteArray>,
) {
    override fun toString() = "NativePublication([redacted])"
}

/** The sealed exchange commits to all replay metadata. Its digest also distinguishes competing writes. */
internal class NativePhotoCipher(private val key: SecretKey) {
    private val json = Json { encodeDefaults = true }

    private fun aad(scope: ReplayScope, slot: Int, position: Int, exchangeHash: String, block: Int, image: LibraryImage) =
        ("${NativeArchive.domain}/attachment/2/$slot/$position/$exchangeHash/$block/" +
            "${json.encodeToString(scope)}/${json.encodeToString(image)}").encodeToByteArray()

    fun seal(exchange: NativeExchange, slot: Int, position: Int, exchangeHash: String,
        checkActive: () -> Unit): Map<NativePhotoRef, ByteArray> = buildMap {
        exchange.user.forEachIndexed { block, part ->
            if (part is AnthropicUserBlock.Jpeg) {
                checkActive()
                val file = exchange.attachment(block)
                val payload = GcmRecord.encrypt(file.image + file.thumbnail, key,
                    aad(exchange.scope, slot, position, exchangeHash, block, part.record))
                put(NativePhotoRef(position, block, payload.size, digest(payload)), payload)
            }
        }
    }

    fun open(scope: ReplayScope, slot: Int, exchangeHash: String, ref: NativePhotoRef,
        image: LibraryImage, payload: ByteArray): NativeAttachment {
        ref.checkRecord(payload)
        require(ref.bytes == image.imageBytes + image.thumbBytes + 29)
        val bytes = GcmRecord.decrypt(payload, key, aad(scope, slot, ref.position, exchangeHash, ref.block, image))
        val file = ImageContent(bytes.copyOfRange(0, image.imageBytes),
            bytes.copyOfRange(image.imageBytes, bytes.size), image.width, image.height)
        return NativeAttachment(scope, image, file)
    }
}

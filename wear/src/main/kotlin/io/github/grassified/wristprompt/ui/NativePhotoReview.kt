package io.github.grassified.wristprompt.ui

import android.graphics.BitmapFactory
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.grassified.wristprompt.anthropic.NativePhotos
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.images.digest
import kotlinx.coroutines.*

/** Decode all six or fewer reviewed thumbnails before enabling approval, even off screen. */
@Composable
internal fun rememberReviewThumbnails(photos: NativePhotos?): List<ImageBitmap>? {
    if (photos == null) return emptyList()
    return key(photos) {
        produceState<List<ImageBitmap>?>(null) {
            value = try {
                withContext(Dispatchers.IO) {
                    photos.records.map { record ->
                        val bytes = photos.store.thumbnail(record.id)
                        require(digest(bytes) == record.thumbDigest)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        require(bounds.outMimeType == "image/jpeg" && bounds.outWidth in 1..ImageLimits.THUMB_EDGE &&
                            bounds.outHeight in 1..ImageLimits.THUMB_EDGE)
                        requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).asImageBitmap()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }.value
    }
}

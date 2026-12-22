package io.github.grassified.wristprompt.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.openai.InferenceViewModel
import kotlinx.coroutines.*

/** Caller keys this subtree to the canonical message identity. No URI or full image in UI state. */
@Composable
internal fun SentImageRow(proof: InferenceViewModel, reference: SentImageReference) {
    val scope by proof.sentImageScope.collectAsState()
    key(proof, scope, reference) {
        var open by remember { mutableStateOf(false) }
        SentThumbnail(proof, reference, scope) { open = true }
        if (open) SentImageViewer(proof, reference, scope) { open = false }
    }
}

@Composable
private fun SentThumbnail(proof: InferenceViewModel, reference: SentImageReference, scope: Long, open: () -> Unit) {
    var loaded by remember { mutableStateOf(false) }
    val bitmap by produceState<Bitmap?>(null, proof, reference) {
        value = try {
            val bytes = proof.sentThumbnail(reference.message, reference.attachmentId, scope)
            withContext(Dispatchers.Default) { decodeSentThumbnail(bytes) }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { null }
        loaded = true
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        ShellText("Photo ${reference.position}")
        val image = bitmap
        if (image != null) Image(image.asImageBitmap(), "Sent photo ${reference.position}",
            Modifier.fillMaxWidth().height(96.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Open photo", onClick = open), contentScale = ContentScale.Fit)
        else ShellText(if (loaded) "Photo unavailable" else "Loading photo…")
    }
}

// Dialog-local state drops the bitmap and cancels pending work on dismissal or owner replacement.
// Compose may still draw a submitted frame, so leave reclamation of displayed pixels to Android.
@Composable
private fun SentImageViewer(proof: InferenceViewModel, reference: SentImageReference, scope: Long, close: () -> Unit) {
    var loading by remember { mutableStateOf(true) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(Unit) {
        bitmap = try {
            proof.viewSentImage(reference.message, reference.attachmentId, scope, ::decodeSentImage)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { null }
        loading = false
    }
    val image = bitmap
    ImageViewer(image, reference.attachmentId, image?.width ?: 1, image?.height ?: 1,
        "Fullscreen photo ${reference.position}", close, loading)
}

internal fun decodeSentImage(bytes: ByteArray) = decodeJpeg(bytes, ImageLimits.MAX_IMAGE_BYTES, ImageLimits.MAX_EDGE)

internal fun decodeSentThumbnail(bytes: ByteArray) = decodeJpeg(bytes, ImageLimits.MAX_THUMB_BYTES, ImageLimits.THUMB_EDGE)

/** Bounds are checked before allocation even when local metadata passed integrity checks. */
private fun decodeJpeg(bytes: ByteArray, limit: Int, edge: Int): Bitmap? {
    if (bytes.isEmpty() || bytes.size > limit) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..edge ||
        bounds.outHeight !in 1..edge) return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
        inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888
    })
}

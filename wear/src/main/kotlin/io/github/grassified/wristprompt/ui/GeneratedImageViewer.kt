package io.github.grassified.wristprompt.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TextButton
import io.github.grassified.wristprompt.openai.*
import kotlinx.coroutines.*

private data class ImageLoad(val bitmap: Bitmap?, val loading: Boolean = false)

@Composable
private fun generatedBitmap(proof: InferenceViewModel, image: GeneratedAttachment, thumbnail: Boolean): ImageLoad = key(proof, image, thumbnail) {
    val bitmap by produceState(ImageLoad(null, loading = true)) {
        value = ImageLoad(try {
            withContext(Dispatchers.IO) {
                val content = proof.generatedContent(image)
                val bytes = if (thumbnail) content.thumbnail else content.image
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { null })
    }
    bitmap
}

@Composable
internal fun GeneratedImageRow(proof: InferenceViewModel, image: GeneratedAttachment, open: () -> Unit) {
    val (bitmap, loading) = generatedBitmap(proof, image, true)
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = open)
        .semantics { contentDescription = "Open generated image" }) {
        if (bitmap == null) ShellText(if (loading) "Loading preview…" else "Preview unavailable")
        else Image(bitmap.asImageBitmap(), "Generated image", Modifier.fillMaxWidth().height(150.dp), contentScale = ContentScale.Fit)
        ShellText("Open image")
    }
}

@Composable
internal fun GeneratedImageViewer(proof: InferenceViewModel, image: GeneratedAttachment, close: () -> Unit) {
    val (bitmap, loading) = generatedBitmap(proof, image, false)
    ImageViewer(bitmap, image.id, image.width, image.height, "Generated image", close, loading)
}

@Composable
internal fun ImageViewer(bitmap: Bitmap?, id: String, widthPx: Int, heightPx: Int, description: String,
    close: () -> Unit, loading: Boolean) {
    var viewport by remember(id) { mutableStateOf(ImageViewport()) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black).padding(top = 32.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            // Inscribed round-screen area keeps the complete aspect-fit image visible at 1x.
            Box(Modifier.fillMaxWidth(0.70f).weight(1f).clipToBounds()
                .onSizeChanged { size = it }
                .semantics { contentDescription = "Image viewer"; stateDescription = "Zoom ${viewport.scale}x; pan ${viewport.x}, ${viewport.y}" }
                .pointerInput(id, size, widthPx, heightPx, bitmap != null) {
                    if (bitmap == null) return@pointerInput
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        viewport = viewport.transform(zoom, pan.x, pan.y, centroid.x - size.width / 2f,
                            centroid.y - size.height / 2f, size.width.toFloat(), size.height.toFloat(), widthPx, heightPx)
                    }
                }, contentAlignment = Alignment.Center) {
                if (bitmap == null) Text(if (loading) "Loading…" else "Image unavailable", modifier = Modifier.fillMaxWidth())
                else Image(bitmap.asImageBitmap(), description, modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = viewport.scale; scaleY = viewport.scale
                    translationX = viewport.x; translationY = viewport.y
                }, contentScale = ContentScale.Fit)
            }
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = close, modifier = Modifier.fillMaxWidth(0.60f).heightIn(min = 48.dp)) { Text("Close") }
        }
    }
}

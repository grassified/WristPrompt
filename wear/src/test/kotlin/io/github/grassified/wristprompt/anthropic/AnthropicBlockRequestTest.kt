package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicUserBlock.*
import io.github.grassified.wristprompt.images.*
import org.junit.Assert.*
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

internal fun syntheticImage(color: Int): ImageContent {
    val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
    for (x in 0..7) for (y in 0..7) image.setRGB(x, y, color)
    val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    return ImageContent(bytes, bytes.copyOf(), 8, 8)
}

internal fun fixtures(vararg files: NativeAttachment) = AnthropicAttachments({ record, content ->
    for (bytes in listOf(content.image, content.thumbnail)) {
        val decoded = requireNotNull(ImageIO.read(bytes.inputStream()))
        require(decoded.width == record.width && decoded.height == record.height)
    }
}) { _, id -> files.single { it.record.id == id } }

class AnthropicBlockRequestTest {
    private val scope = ReplayScope(ImageLimits.newId(), 1, "wrkspc_A", "claude-test", ImageLimits.newId())
    private val image = syntheticImage(0xff0000)
    private val record = image.record()
    private val jpeg = Jpeg(record)
    private val missing = AnthropicAttachments { _, _ -> throw AssertionError("Unexpected attachment read") }

    @Test fun limitsBeforeRead() {
        val six = List(ImageLimits.MAX_BATCH) { NativeAttachment(scope, image.record(), image) }
        val blocks = six.map { Jpeg(it.record) }
        AnthropicBlockRequest(scope, blocks, 1, fixtures(*six.toTypedArray()))
        val big = blocks.take(4).map { Jpeg(it.record.copy(imageBytes = ImageLimits.MAX_IMAGE_BYTES)) }
        for (bad in listOf(emptyList(), blocks + jpeg, big, listOf(jpeg, jpeg),
            listOf(Jpeg(record.copy(imageBytes = ImageLimits.MAX_IMAGE_BYTES + 1))),
            listOf(Jpeg(record.copy(width = ImageLimits.MAX_EDGE + 1))),
            List(65) { Text("a") }, List(4) { Text("🌙".repeat(8192)) },
            List(4) { Text("a" + "\u0001".repeat(16_383)) }, listOf(Text("\ud800")), listOf(Text(" ")))) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicBlockRequest(scope, bad, 1, missing) }
        }
    }

    @Test fun rejectEvenMatchingDigestForMalformedJpegAndRejectChangedContent() {
        val broken = ImageContent(byteArrayOf(-1, -40, 0, -1, -39), image.thumbnail, 8, 8)
        val bad = NativeAttachment(scope, broken.record(), broken)
        val altered = syntheticImage(0)
        for (file in listOf(bad, NativeAttachment(scope, record, altered),
            NativeAttachment(scope, record, ImageContent(image.image, altered.thumbnail, 8, 8)),
            NativeAttachment(scope, record, ImageContent(image.image, image.thumbnail, 9, 8)))) {
            assertThrows(IllegalArgumentException::class.java) {
                AnthropicBlockRequest(scope, listOf(Jpeg(file.record)), 1, fixtures(file))
            }
        }
    }

    @Test fun validatorCannotSubstituteBytesAfterHashCheck() {
        val changing = AnthropicAttachments({ _, content -> content.image.fill(0) }) { _, _ ->
            NativeAttachment(scope, record, image)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AnthropicBlockRequest(scope, listOf(jpeg), 1, changing)
        }
    }

    @Test fun aggregateIncludesEscapesUtf8AndBase64Padding() {
        val text = Text("🌙\"")
        val sizes = listOf(1, 2, 3, 4)
        val parts = sizes.map { Jpeg(image.record().copy(imageBytes = it)) }
        val base = AnthropicBlockRequest(scope, listOf(text), 1, missing).body.encodeToByteArray().size
        val extra = """,{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":""}}""".length
        assertEquals(base + extra * 4 + 4 + 4 + 4 + 8,
            AnthropicBlockRequest.checkUser(scope, parts + text, 1))
        val full = parts.take(3).map { Jpeg(it.record.copy(imageBytes = ImageLimits.MAX_IMAGE_BYTES)) }
        val overhead = base + extra * 4
        val pad = (4 - overhead % 4) % 4
        val lastBytes = (1024 * 1024 - overhead - pad) / 4 * 3
        fun sized(n: Int) = full + Jpeg(parts.last().record.copy(imageBytes = n)) + Text(text.text + "x".repeat(pad))
        assertEquals(4 * 1024 * 1024, AnthropicBlockRequest.checkUser(scope, sized(lastBytes), 1))
        assertThrows(IllegalArgumentException::class.java) {
            AnthropicBlockRequest(scope, sized(lastBytes + 1), 1, missing)
        }
    }
}

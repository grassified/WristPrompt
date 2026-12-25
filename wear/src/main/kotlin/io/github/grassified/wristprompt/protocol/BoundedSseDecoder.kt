package io.github.grassified.wristprompt.protocol

internal const val MAX_LINE_BYTES = 32 * 1024
internal const val MAX_FRAME_BYTES = 64 * 1024
internal const val MAX_STREAM_BYTES = 4 * 1024 * 1024
internal const val MAX_DATA_EVENTS = 8_192

/** Owns only framing. Input buffers are borrowed for the duration of [feed]. */
internal class BoundedSseDecoder {
    private val line = ByteArray(MAX_LINE_BYTES)
    private val data = StringBuilder()
    private var lineSize = 0
    private var frameSize = 0
    private var streamSize = 0
    private var events = 0
    private var event: String? = null
    private var hasData = false
    private var firstLine = true
    private enum class CrState { NONE, PENDING_LINE, DISPATCHED_FRAME }

    private var afterCr = CrState.NONE

    fun feed(bytes: ByteArray, from: Int, endIndex: Int, checkActive: () -> Unit, onData: (String?, String) -> Unit) {
        for (index in from until endIndex) {
            if (streamSize % 1024 == 0) checkActive()
            if (++streamSize > MAX_STREAM_BYTES) decodeFailure(DecodeProblem.STREAM_LIMIT)
            val byte = bytes[index]
            if (afterCr == CrState.PENDING_LINE) {
                if (byte == LF) countFrameByte()
                finishLine(checkActive, onData)
            }
            if (afterCr != CrState.NONE) {
                afterCr = CrState.NONE
                if (byte == LF) continue
            }
            countFrameByte()
            when (byte) {
                CR -> {
                    // At the limit, wait to learn whether the optional LF would overflow this frame.
                    afterCr = if (lineSize == 0 && frameSize < MAX_FRAME_BYTES) {
                        finishLine(checkActive, onData)
                        CrState.DISPATCHED_FRAME
                    } else {
                        CrState.PENDING_LINE
                    }
                }
                LF -> finishLine(checkActive, onData)
                else -> {
                    if (lineSize == line.size) decodeFailure(DecodeProblem.LINE_LIMIT)
                    line[lineSize++] = byte
                }
            }
        }
    }

    fun end(checkActive: () -> Unit, onData: (String?, String) -> Unit) {
        if (afterCr == CrState.PENDING_LINE) finishLine(checkActive, onData)
        if (frameSize != 0) decodeFailure(DecodeProblem.INTERRUPTED)
    }

    private fun countFrameByte() {
        if (++frameSize > MAX_FRAME_BYTES) decodeFailure(DecodeProblem.FRAME_LIMIT)
    }

    private fun finishLine(checkActive: () -> Unit, onData: (String?, String) -> Unit) {
        val decoded = try {
            line.decodeToString(endIndex = lineSize, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            decodeFailure(DecodeProblem.INVALID_UTF8)
        }
        lineSize = 0
        val text = if (firstLine) decoded.removePrefix("\uFEFF") else decoded
        firstLine = false
        if (text.isEmpty()) {
            if (hasData) {
                if (++events > MAX_DATA_EVENTS) decodeFailure(DecodeProblem.EVENT_LIMIT)
                checkActive()
                onData(event, data.toString())
            }
            frameSize = 0
            event = null
            hasData = false
            data.clear()
        } else if (!text.startsWith(':')) {
            when (text.substringBefore(':')) {
                "event" -> event = text.substringAfter(':', "").removePrefix(" ")
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(text.substringAfter(':', "").removePrefix(" "))
                    hasData = true
                }
            }
        }
    }

    private companion object {
        const val LF: Byte = 10
        const val CR: Byte = 13
    }
}

internal enum class DecodeProblem {
    LINE_LIMIT, FRAME_LIMIT, STREAM_LIMIT, EVENT_LIMIT, INVALID_UTF8, INTERRUPTED,
    JSON_DEPTH_LIMIT, JSON_VALUE_LIMIT, JSON_STRING_LIMIT, MALFORMED,
}

internal class DecodeFailure(val problem: DecodeProblem) : Exception()
internal fun decodeFailure(problem: DecodeProblem): Nothing = throw DecodeFailure(problem)
internal fun malformedStream(): Nothing = decodeFailure(DecodeProblem.MALFORMED)

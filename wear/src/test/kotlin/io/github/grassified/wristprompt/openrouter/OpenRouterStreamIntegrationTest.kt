package io.github.grassified.wristprompt.openrouter

import io.github.grassified.wristprompt.protocol.MAX_DATA_EVENTS
import io.github.grassified.wristprompt.protocol.MAX_FRAME_BYTES
import io.github.grassified.wristprompt.protocol.MAX_JSON_DEPTH
import io.github.grassified.wristprompt.protocol.MAX_LINE_BYTES
import io.github.grassified.wristprompt.protocol.MAX_STREAM_BYTES
import io.github.grassified.wristprompt.protocol.MAX_STRING_CHARS
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.random.Random

class OpenRouterStreamIntegrationTest {
    @Test fun completeTextWithCommentsAndTerminalDelta() {
        val wire = ": OPENROUTER PROCESSING\n\n" +
            chunk(delta = """{"role":"assistant","content":null}""", finish = null) +
            chunk(delta = """{"content":"Hi","tool_calls":[],"reasoning":null}""") +
            ": still processing\n\n" + chunk(delta = """{"content":" there"}""", finish = "stop") + DONE
        completed(wire, "Hi there")
    }

    @Test fun everySingleSplitAndByteAtATimeDecodeUnicodeAndCrLf() {
        val wire = ("\uFEFF: OPENROUTER PROCESSING\n\n" +
            chunk(delta = """{"content":"İyi 😊"}""") +
            chunk(delta = """{"content":" 日本語 \uD83D\uDC4B"}""") +
            stop() + accounting() + DONE).replace("\n", "\r\n").encodeToByteArray()
        for (split in 0..wire.size) {
            val stream = stream()
            assertTrue(stream.feed(wire, 0, split))
            assertTrue(stream.feed(wire, split))
            assertEquals("İyi 😊 日本語 👋", (stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Completed).text)
        }

        val stream = stream()
        for (index in wire.indices) assertTrue(stream.feed(wire, index, 1))
        assertEquals("İyi 😊 日本語 👋", (stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Completed).text)
    }

    @Test fun randomizedFragmentsAcrossManyDeltasPreserveOrder() {
        val words = (1..100).map { "word$it " }
        val wire = (words.joinToString("") { chunk(delta = """{"content":"$it"}""") } + stop() + DONE)
            .encodeToByteArray()
        val random = Random(20261201)
        val stream = stream()
        var offset = 0
        while (offset < wire.size) {
            val size = minOf(random.nextInt(1, 39), wire.size - offset)
            assertTrue(stream.feed(wire, offset, size))
            offset += size
        }
        assertEquals(words.joinToString(""), (stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Completed).text)
    }

    @Test fun multilineDataAndLoneCrFollowSseFraming() {
        val wire = chunk().replace(",\"choices\":", ",\ndata: \"choices\":") + stop() + DONE
        completed(wire, "ok")
        completed(wire.replace('\n', '\r'), "ok")
    }

    @Test fun loneCrDispatchesImmediatelyAndPreservesPreviewOnInterruption() {
        val wire = chunk().replace('\n', '\r').encodeToByteArray()
        for (end in listOf(OpenRouterStreamEnd.NETWORK_INTERRUPTION, OpenRouterStreamEnd.CANCELLED)) {
            val owner = Job()
            val stream = stream(owner)
            assertTrue(stream.feed(wire, 0, wire.lastIndex))
            assertEquals("", stream.previewText())
            assertTrue(stream.feed(wire, wire.lastIndex, 1))
            assertEquals("ok", stream.previewText())
            if (end == OpenRouterStreamEnd.CANCELLED) owner.cancel()
            val result = stream.finish(OpenRouterStreamEnd.NETWORK_INTERRUPTION) as OpenRouterStreamResult.Incomplete
            assertEquals(OpenRouterStreamProblem.valueOf(end.name), result.problem)
            assertEquals("ok", result.partialText)
        }
    }

    @Test fun fragmentedFinalCrLfCountsTowardTheCorrectFrame() {
        val dataLine = chunk().trimEnd('\n') + "\r\n"
        val firstComment = ":".padEnd(MAX_LINE_BYTES, 'x') + "\r\n"

        fun frame(size: Int): ByteArray {
            val secondCommentSize = size - dataLine.length - firstComment.length - 3
            val secondComment = ":".padEnd(secondCommentSize, 'x') + "\r\n"
            return (firstComment + secondComment + dataLine + "\r").encodeToByteArray()
        }

        val suffix = (stop() + DONE).encodeToByteArray()
        val belowLimit = stream()
        assertTrue(belowLimit.feed(frame(MAX_FRAME_BYTES - 1)))
        assertEquals("ok", belowLimit.previewText())
        assertTrue(belowLimit.feed("\n".encodeToByteArray()))
        assertTrue(belowLimit.feed(suffix))
        assertEquals("ok", (belowLimit.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Completed).text)

        val exactLoneCr = stream()
        assertTrue(exactLoneCr.feed(frame(MAX_FRAME_BYTES)))
        assertEquals("", exactLoneCr.previewText())
        assertTrue(exactLoneCr.feed(suffix))
        assertEquals("ok", (exactLoneCr.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Completed).text)

        val overflow = stream()
        assertTrue(overflow.feed(frame(MAX_FRAME_BYTES)))
        assertFalse(overflow.feed("\n".encodeToByteArray()))
        val result = overflow.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Incomplete
        assertEquals(OpenRouterStreamProblem.FRAME_LIMIT, result.problem)
        assertEquals("", result.partialText)
    }

    @Test fun documentedSeparateAndCombinedUsageShapes() {
        val usage = """{"total_tokens":8,"prompt_tokens":5,"completion_tokens":3,"cost":0.0001}"""
        completed(chunk() + stop(native = "end_turn") + accounting(usage, native = "end_turn") + DONE, "ok")
        completed(chunk() + chunk(delta = "{}", finish = "stop", usage = usage) + DONE, "ok")
        completed(chunk(usage = "null") + stop() + accounting("""{"total_tokens":8}""") + DONE, "ok")
    }

    @Test fun optionalMetadataCannotSetRetryOrActAsOutput() {
        val wire = "id: synthetic\nretry: 1\nevent: message\n" +
            chunk(extra = ""","openrouter_metadata":{"usage":"fake","state":"stop"}""") +
            stop() + DONE + ": closing\n\n"
        completed(wire, "ok")
        incomplete("event: response.completed\n" + chunk() + stop() + DONE, OpenRouterStreamProblem.MALFORMED, "")
    }

    @Test fun duplicateTerminalAndAccountingFramesFailClosed() {
        incomplete(chunk() + stop() + stop() + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + accounting() + accounting() + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + accounting() + stop() + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + DONE + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
    }

    @Test fun rejectsAccountingThatCarriesContentOrContradictsStop() {
        val usage = """{"total_tokens":8}"""
        incomplete(chunk() + stop() + chunk(finish = "stop", usage = usage) + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + chunk(delta = "{}", finish = "length", usage = usage) + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop(native = "end_turn") + accounting(usage, native = "other") + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop(native = "end_turn") + accounting(usage) + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + accounting("""{"total_tokens":"8"}""") + DONE, OpenRouterStreamProblem.MALFORMED)
        incomplete(chunk() + stop() + accounting("""{"cost":0.001}""") + DONE, OpenRouterStreamProblem.MALFORMED)
        incomplete(chunk() + stop() + accounting("""{"total_tokens":8,"server_tool_use_details":{"tool_calls_executed":1}}""") + DONE,
            OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
    }

    @Test fun prematureEofWithoutACompleteTerminalSequence() {
        for (suffix in listOf("", stop(), stop() + "data: [DONE]", stop() + "data: [DONE]\n", "data: {\"incomplete\":")) {
            incomplete(chunk() + suffix, OpenRouterStreamProblem.INTERRUPTED)
        }
        incomplete(chunk() + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(stop() + DONE, OpenRouterStreamProblem.EMPTY_OUTPUT, "")
        incomplete(chunk(delta = """{"content":"  "}""") + stop() + DONE, OpenRouterStreamProblem.EMPTY_OUTPUT, "  ")
    }

    @Test fun midstreamErrorsOverrideTextAndTheStopFrame() {
        val error = """{"code":429,"message":"private provider error","metadata":{"error_type":"rate_limit_exceeded"}}"""
        val structured = chunk(delta = """{"content":""}""", finish = "error", extra = ""","error":$error""")
        incomplete(chunk() + structured + DONE, OpenRouterStreamProblem.PROVIDER_ERROR)
        incomplete(chunk() + stop() + structured + DONE, OpenRouterStreamProblem.PROVIDER_ERROR)
        incomplete("event: error\ndata: {\"error\":$error}\n\n", OpenRouterStreamProblem.PROVIDER_ERROR, "")
        incomplete(chunk() + chunk(finish = "error") + DONE, OpenRouterStreamProblem.PROVIDER_ERROR)
        incomplete(chunk() + chunk(extra = ""","error":{"message":"missing code"}""") + stop() + DONE,
            OpenRouterStreamProblem.MALFORMED)
        val failed = result(chunk() + structured)
        assertFalse(failed.toString().contains("private provider error"))
    }

    @Test fun choiceErrorsStayNonReplayableAndNeverAppendTheirDelta() {
        val error = """{"code":502,"message":"private provider error"}"""
        fun choiceError(value: String) = envelope(
            """[{"index":0,"delta":{"content":"ignore"},"finish_reason":"stop","error":$value}]""",
        )
        for (prefix in listOf(chunk(), chunk() + stop(), chunk() + stop() + accounting())) {
            incomplete(prefix + choiceError(error) + DONE, OpenRouterStreamProblem.PROVIDER_ERROR)
        }
        incomplete(chunk() + stop() + chunk(delta = "{}", finish = "error") + DONE,
            OpenRouterStreamProblem.PROVIDER_ERROR)
        for (malformed in listOf(
            "null", "true", "[]", "{}", """{"code":"502","message":"private"}""",
            """{"code":2147483648,"message":"private"}""", """{"code":502,"message":null}""",
            """{"code":502,"message":"private","metadata":[]}""",
        )) {
            incomplete(chunk() + choiceError(malformed) + DONE, OpenRouterStreamProblem.MALFORMED)
            incomplete(chunk() + chunk(extra = ""","error":$malformed""") + stop() + DONE,
                OpenRouterStreamProblem.MALFORMED)
        }
    }

    @Test fun allDocumentedServerToolCountersRejectActivityAndMalformedValues() {
        fun withDetails(details: String) =
            chunk() + stop() + accounting("""{"total_tokens":8,"server_tool_use_details":$details}""") + DONE

        for (key in listOf("tool_calls_requested", "tool_calls_executed", "web_search_requests")) {
            incomplete(withDetails("""{"$key":1}"""), OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
            completed(withDetails("""{"$key":0}"""), "ok")
            completed(withDetails("""{"$key":null}"""), "ok")
            for (malformed in listOf("-1", "1.5", "\"0\"", "true", "{}", "9223372036854775808")) {
                incomplete(withDetails("""{"$key":$malformed}"""), OpenRouterStreamProblem.MALFORMED)
            }
        }
        completed(withDetails("{}"), "ok")
        completed(withDetails("null"), "ok")
        incomplete(withDetails("[]"), OpenRouterStreamProblem.MALFORMED)
        incomplete(chunk() + stop() + accounting(
            """{"total_tokens":8,"deferred_tools_details":{"turns":2,"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}""",
        ) + DONE, OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
    }

    @Test fun transportOutcomesCannotPromoteBufferedTextOrDoneToSuccess() {
        for (end in listOf(OpenRouterStreamEnd.CANCELLED, OpenRouterStreamEnd.NETWORK_INTERRUPTION, OpenRouterStreamEnd.HTTP_ERROR)) {
            val expected = OpenRouterStreamProblem.valueOf(end.name)
            for (suffix in listOf("", stop(), stop() + DONE)) {
                val result = result(chunk() + suffix, end) as OpenRouterStreamResult.Incomplete
                assertEquals(expected, result.problem)
                assertEquals("ok", result.partialText)
            }
        }
        assertEquals(OpenRouterStreamProblem.HTTP_ERROR,
            (result("", OpenRouterStreamEnd.HTTP_ERROR) as OpenRouterStreamResult.Incomplete).problem)
    }

    @Test fun cancellationDuringFragmentedDeltaUsesOwningJobAndKeepsOnlyPriorText() {
        val owner = Job()
        val stream = stream(owner)
        val next = chunk(delta = """{"content":"😊"}""").encodeToByteArray()
        val splitInsideUnicode = next.indexOf(0xf0.toByte()) + 2
        assertTrue(stream.feed(chunk().encodeToByteArray()))
        assertTrue(stream.feed(next, 0, splitInsideUnicode))
        owner.cancel()
        assertThrows(CancellationException::class.java) { stream.feed(next, splitInsideUnicode) }
        assertEquals("ok", stream.previewText())
        val result = stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Incomplete
        assertEquals(OpenRouterStreamProblem.CANCELLED, result.problem)
        assertEquals("ok", result.partialText)
    }

    @Test fun cancellationAfterDoneButBeforeFinalizationWins() {
        val owner = Job()
        val stream = stream(owner)
        assertTrue(stream.feed((chunk() + stop() + DONE).encodeToByteArray()))
        owner.cancel()
        val result = stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Incomplete
        assertEquals(OpenRouterStreamProblem.CANCELLED, result.problem)
        assertEquals("ok", result.partialText)
        assertThrows(IllegalStateException::class.java) { stream.finish(OpenRouterStreamEnd.EOF) }
    }

    @Test fun invalidUtf8RejectsFullFrameEvenInComments() {
        for (bytes in listOf(byteArrayOf(0xc0.toByte(), 0xaf.toByte()), byteArrayOf(0xf0.toByte(), 0x9f.toByte()))) {
            for (prefix in listOf("data: ", ": ")) {
                val stream = stream()
                assertTrue(stream.feed(chunk().encodeToByteArray() + prefix.encodeToByteArray() + bytes))
                assertFalse(stream.feed("\n\n".encodeToByteArray()))
                val result = stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Incomplete
                assertEquals(OpenRouterStreamProblem.INVALID_UTF8, result.problem)
                assertEquals("ok", result.partialText)
            }
        }
    }

    @Test fun malformedAndAmbiguousJsonCannotComplete() {
        val malformed = listOf(
            "{]", "[]", "{}", """{"extra":NaN}""", """{"extra":01}""", """{"extra":1.}""",
            """{"extra":"\uD800"}""", """{"extra":"\uZZ00"}""", """{"extra":"\q"}""",
            """{"extra":[0,]}""", """{"extra":false} trailing""",
            """{"extra":{"name":1,"na\u006de":2}}""",
        )
        for ((index, payload) in malformed.withIndex()) {
            val result = result(chunk() + frame(payload) + stop() + DONE) as OpenRouterStreamResult.Incomplete
            assertEquals("Malformed fixture $index", OpenRouterStreamProblem.MALFORMED, result.problem)
            assertEquals("ok", result.partialText)
        }
        incomplete(chunk() + "data: {\"extra\":\"raw\ndata: newline\"}\n\n" + stop() + DONE, OpenRouterStreamProblem.MALFORMED)
        val ambiguous = stop().replace("\"finish_reason\":", "\"finish_reason\":\"length\",\"finish_reas\\u006fn\":")
        incomplete(chunk() + ambiguous + DONE, OpenRouterStreamProblem.MALFORMED)
    }

    @Test fun jsonDepthValueAndDecodedStringLimits() {
        val tooDeep = "{\"usage\":" + "[".repeat(MAX_JSON_DEPTH) + "0" + "]".repeat(MAX_JSON_DEPTH) + "}"
        incomplete(chunk() + frame(tooDeep), OpenRouterStreamProblem.JSON_DEPTH_LIMIT)
        incomplete(chunk() + frame("""{"usage":[${"0,".repeat(4_096)}0]}"""), OpenRouterStreamProblem.JSON_VALUE_LIMIT)
        incomplete(chunk() + chunk(delta = """{"content":"${"a".repeat(MAX_STRING_CHARS + 1)}"}"""),
            OpenRouterStreamProblem.JSON_STRING_LIMIT)
        val text = "a".repeat(MAX_STRING_CHARS - 1)
        completed(chunk(delta = """{"content":"${text}\u0062"}""") + stop() + DONE, text + "b")
    }

    @Test fun lineAndMultilineFrameAreIndependentlyBounded() {
        incomplete(chunk() + ":".padEnd(MAX_LINE_BYTES + 1, 'x') + "\n\n", OpenRouterStreamProblem.LINE_LIMIT)
        val line = ":".padEnd(MAX_LINE_BYTES - 2, 'x') + "\r\n"
        incomplete(chunk() + line + line + "\r\n", OpenRouterStreamProblem.FRAME_LIMIT)
        completed(chunk() + ":".padEnd(MAX_LINE_BYTES, 'x') + "\n\n" + stop() + DONE, "ok")
    }

    @Test fun accumulatedOutputLimitIsAtomicPerDelta() {
        val part = "a".repeat(MAX_STRING_CHARS)
        val max = part.repeat(OPENROUTER_MAX_OUTPUT_CHARS / part.length)
        val body = chunk(delta = """{"content":"$part"}""").repeat(OPENROUTER_MAX_OUTPUT_CHARS / part.length)
        completed(body + stop() + DONE, max)
        incomplete(body + chunk() + stop() + DONE, OpenRouterStreamProblem.OUTPUT_LIMIT, max)
    }

    @Test fun eventCountAndTotalWireLimitsIncludeLongRunningStreams() {
        val role = chunk(delta = """{"role":"assistant"}""")
        incomplete(chunk() + role.repeat(MAX_DATA_EVENTS) + stop() + DONE, OpenRouterStreamProblem.EVENT_LIMIT)
        val stream = stream()
        assertTrue(stream.feed(chunk().encodeToByteArray()))
        val keepalive = (":".padEnd(8190, 'x') + "\n\n").encodeToByteArray()
        val fullChunks = MAX_STREAM_BYTES / keepalive.size
        repeat(fullChunks - 1) { assertTrue(stream.feed(keepalive)) }
        assertFalse(stream.feed(keepalive))
        val failure = stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Incomplete
        assertEquals(OpenRouterStreamProblem.STREAM_LIMIT, failure.problem)
    }

    @Test fun rejectsExtraChoicesAndInvalidIndexes() {
        for (choice in listOf("[]", """[{"index":0},{"index":1}]""", """[{"index":"0","delta":{}}]""",
            """[{"index":1,"delta":{}}]""", """[{"delta":{}}]""")) {
            val expected = if (choice.contains("\"0\"")) OpenRouterStreamProblem.MALFORMED else OpenRouterStreamProblem.UNSUPPORTED_CHOICE
            incomplete(chunk() + envelope(choice) + stop() + DONE, expected)
        }
        incomplete(chunk() + stop() + envelope("[]", ""","usage":{"total_tokens":8}""") + DONE,
            OpenRouterStreamProblem.UNSUPPORTED_CHOICE)
    }

    @Test fun truncationFilteringAndUnknownFinishCannotCommit() {
        for ((reason, problem) in mapOf(
            "length" to OpenRouterStreamProblem.LENGTH,
            "content_filter" to OpenRouterStreamProblem.CONTENT_FILTER,
            "tool_calls" to OpenRouterStreamProblem.UNSUPPORTED_OUTPUT,
            "function_call" to OpenRouterStreamProblem.UNSUPPORTED_OUTPUT,
            "new_finish" to OpenRouterStreamProblem.INVALID_FINISH,
        )) {
            incomplete(chunk() + chunk(delta = """{"content":"do not append"}""", finish = reason) + DONE, problem)
        }
    }

    @Test fun unsupportedModalitiesAndToolPayloadsCannotBecomeText() {
        val unsupported = listOf(
            """"tool_calls":[{"id":"synthetic"}]""", """"function_call":{}""", """"audio":{}""",
            """"images":[{"image_url":"example"}]""", """"reasoning":"private trace"""",
            """"reasoning_content":"private trace"""", """"reasoning_details":[{}]""",
            """"refusal":"a refusal"""", """"unknown_output":true""", """"annotations":[{}]""", """"role":"tool"""",
        )
        for (field in unsupported) {
            incomplete(chunk() + chunk(delta = """{"content":"ignore",$field}""") + stop() + DONE,
                OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
        }
        incomplete(chunk() + chunk(delta = """{"content":[{"type":"text","text":"ignore"}]}""") + stop() + DONE,
            OpenRouterStreamProblem.MALFORMED)
        incomplete(chunk() + chunk(extra = ""","images":[{}]""") + stop() + DONE, OpenRouterStreamProblem.UNSUPPORTED_OUTPUT)
    }

    @Test fun exactModelAndResponseIdMustRemainConsistent() {
        for (changed in listOf(chunk(id = "gen-other"), chunk(id = ""), chunk(model = "other/testing"),
            chunk(provider = "Different upstream"))) {
            incomplete(chunk(provider = "Synthetic upstream") + changed + stop() + DONE, OpenRouterStreamProblem.INVALID_IDENTITY)
        }
        incomplete(chunk(model = "other/testing") + stop() + DONE, OpenRouterStreamProblem.INVALID_IDENTITY, "")
        incomplete(chunk() + stop() + accounting().replace("gen-fixture", "gen-wrong") + DONE,
            OpenRouterStreamProblem.INVALID_IDENTITY)
        incomplete(chunk() + stop().replace("\"model\":\"$MODEL\",", "") + DONE,
            OpenRouterStreamProblem.INVALID_IDENTITY)
    }

    @Test fun dataAfterAnyInvalidTransitionCannotRecover() {
        incomplete(chunk() + stop() + chunk() + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + accounting() + chunk() + DONE, OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + DONE + chunk(), OpenRouterStreamProblem.INVALID_TRANSITION)
        incomplete(chunk() + stop() + DONE + "data: {", OpenRouterStreamProblem.INTERRUPTED)
        val stream = stream()
        assertFalse(stream.feed((chunk() + DONE).encodeToByteArray()))
        assertFalse(stream.feed((stop() + DONE).encodeToByteArray()))
        assertEquals(OpenRouterStreamProblem.INVALID_TRANSITION,
            (stream.finish(OpenRouterStreamEnd.EOF) as OpenRouterStreamResult.Incomplete).problem)
    }

    @Test fun protocolCanBeExercisedWithoutTransportOrCredentials() {
        val stream = stream()
        assertTrue(stream.feed(chunk().encodeToByteArray()))
        assertEquals("ok", stream.previewText())
        assertTrue(stream.feed((stop() + DONE).encodeToByteArray()))
        val result = stream.finish(OpenRouterStreamEnd.EOF)
        assertTrue(result is OpenRouterStreamResult.Completed)
        assertFalse(result.toString().contains("ok"))
        assertThrows(IllegalStateException::class.java) { stream.feed(DONE.encodeToByteArray()) }
    }

    private fun completed(wire: String, expected: String) {
        val result = result(wire)
        assertTrue((result as? OpenRouterStreamResult.Incomplete)?.problem?.name, result is OpenRouterStreamResult.Completed)
        assertEquals(expected, (result as OpenRouterStreamResult.Completed).text)
    }

    private fun incomplete(wire: String, problem: OpenRouterStreamProblem, partial: String = "ok") {
        val result = result(wire)
        assertTrue("Expected $problem", result is OpenRouterStreamResult.Incomplete)
        result as OpenRouterStreamResult.Incomplete
        assertEquals(problem, result.problem)
        assertEquals(partial, result.partialText)
    }

    private fun result(wire: String, end: OpenRouterStreamEnd = OpenRouterStreamEnd.EOF): OpenRouterStreamResult =
        stream().run {
            feed(wire.encodeToByteArray())
            finish(end)
        }

    private fun stream(owner: Job = Job()) = OpenRouterStreamAdapter(MODEL, owner)
    private fun stop(native: String? = null) = chunk(delta = "{}", finish = "stop", native = native)
    private fun accounting(usage: String = """{"total_tokens":8}""", native: String? = null) =
        chunk(delta = """{"content":"","role":"assistant"}""", finish = "stop", native = native, usage = usage)

    private fun chunk(
        delta: String = """{"content":"ok"}""",
        finish: String? = null,
        native: String? = null,
        usage: String? = null,
        id: String = "gen-fixture",
        model: String = MODEL,
        provider: String? = null,
        extra: String = "",
    ): String {
        val reason = finish?.let { "\"$it\"" } ?: "null"
        val nativeField = native?.let { ""","native_finish_reason":"$it"""" }.orEmpty()
        val usageField = usage?.let { ""","usage":$it""" }.orEmpty()
        val providerField = provider?.let { ""","provider":"$it"""" }.orEmpty()
        val choice = """[{"index":0,"delta":$delta,"finish_reason":$reason$nativeField}]"""
        return envelope(choice, "$providerField$usageField$extra", id, model)
    }

    private fun envelope(choices: String, extra: String = "", id: String = "gen-fixture", model: String = MODEL) =
        frame("""{"id":"$id","object":"chat.completion.chunk","created":12345,"model":"$model","choices":$choices$extra}""")

    private fun frame(payload: String) = "data: $payload\n\n"

    private companion object {
        const val MODEL = "test/exact-model"
        const val DONE = "data: [DONE]\n\n"
    }
}

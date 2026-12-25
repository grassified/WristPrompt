package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicProblem.*
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicProtocolTest {
    private val model = AnthropicModel("claude-fixture-1")
    private val start = event("message_start",
        ""","message":{"type":"message","role":"assistant","id":"msg_test","model":"claude-fixture-1","content":[],"stop_reason":null}""")
    private val open = event("content_block_start", ""","index":0,"content_block":{"type":"text","text":""}""")
    private fun delta(value: String) =
        event("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"$value"}""")
    private val close = event("content_block_stop", ""","index":0""")
    private val block = open + delta("private🌙") + close
    private val reason = event("message_delta", ""","delta":{"stop_reason":"end_turn","stop_sequence":null}""")
    private val stop = event("message_stop")
    private val complete = start + block + reason + stop

    private fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"

    private fun read(wire: String): AnthropicResult {
        val stream = AnthropicStream(model, Job())
        stream.feed(wire.encodeToByteArray())
        return stream.finish()
    }

    private fun failed(wire: String) = (read(wire) as AnthropicResult.Incomplete).problem

    @Test fun nativeRequestAndRedaction() {
        val history = listOf(AnthropicExchange("first", "private"))
        val request = AnthropicMessages(model, "next", 100, history, "style")
        val expected = """{"model":"claude-fixture-1","max_tokens":100,"stream":true,"system":"style",
            "messages":[{"role":"user","content":"first"},{"role":"assistant","content":"private"},
            {"role":"user","content":"next"}]}"""
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(request.body))
        assertFalse("private" in "$request $history")
    }

    @Test fun rejectsAmbiguousIdentityAndInvalidOrOversizedInput() {
        for (id in listOf("", " claude-x", "anthropic/claude-x", "claude-x\n", "claude-" + "x".repeat(130))) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicModel(id) }
        }
        for (text in listOf(" ", "\uD800", "x".repeat(16385))) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicMessages(model, text, 1) }
        }
        for (tokens in listOf(0, 4097)) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicMessages(model, "ok", tokens) }
        }
        for (history in listOf(List(33) { AnthropicExchange("a", "b") },
            listOf(AnthropicExchange("月".repeat(16384), "月".repeat(16384))),
            listOf(AnthropicExchange("\u0000".repeat(16384), "\u0000".repeat(16384))))) {
            assertThrows(IllegalArgumentException::class.java) { AnthropicMessages(model, "ok", 1, history) }
        }
    }

    @Test fun fragmentedUtf8MultilineCrLfPingAndMultipleBlocks() {
        val second = block.replace("index\":0", "index\":1")
        val wire = (": hello\n\n" + start + event("ping") + block + second +
            event("message_delta", ""","delta":{}""") + reason + stop)
            .replace(",\"index\"", ",\ndata: \"index\"").replace("\n", "\r\n")
        val stream = AnthropicStream(model, Job())
        for (byte in wire.encodeToByteArray()) assertTrue(stream.feed(byteArrayOf(byte)))
        val result = stream.finish() as AnthropicResult.Completed
        assertEquals("private🌙private🌙", result.text)
        assertFalse("private" in result.toString())
    }

    @Test fun allTruncationsAndTrailingDataFailClosed() {
        for (i in complete.indices) assertEquals(INTERRUPTED, failed(complete.take(i)))
        assertEquals(EMPTY, failed(start + reason + stop))
        assertEquals(MODEL_MISMATCH, failed(complete.replace("fixture", "other")))
        for (wire in listOf(complete + stop, complete + event("ping"), start + block + stop,
            start + start, start + open + reason + stop, start + block + reason + reason + stop,
            complete.replaceFirst("index\":0", "index\":1"), complete.replaceFirst("event: message_start", "event: ping"),
            complete.replace("end_turn\"", "end_turn\",\"stop_reason\":\"end_turn\""),
            complete.replace("message_stop\"", "message_stop\",\"error\":{}"), "data: [DONE]\n\n")) {
            assertEquals(MALFORMED, failed(wire))
        }
    }

    @Test fun contradictoryStopSequenceCannotCommitInAnyMessageDelta() {
        for (value in listOf("\"matched\"", "\"\"", "false", "42", "{}", "[]")) {
            val sequenceOnly = event("message_delta", ""","delta":{"stop_sequence":$value}""")
            assertEquals(MALFORMED, failed(complete.replace("\"stop_sequence\":null", "\"stop_sequence\":$value")))
            assertEquals(MALFORMED, failed(start + block + sequenceOnly + reason + stop))
            assertEquals(MALFORMED, failed(start + block + reason + sequenceOnly + stop))
            assertEquals(MALFORMED, failed(complete.replace("\"stop_reason\":null", "\"stop_reason\":null,\"stop_sequence\":$value")))
        }
    }

    @Test fun nullableOrAbsentSequenceAndAdditiveMetadataRemainCompatible() {
        val initial = start.replace("\"stop_reason\":null", "\"stop_reason\":null,\"stop_sequence\":null")
        val usage = event("message_delta", ""","delta":{"stop_sequence":null},"usage":{"output_tokens":8}""")
        val terminal = event("message_delta", ""","delta":{"stop_reason":"end_turn","future":true}""")
        val result = read(initial + block + terminal + usage + stop) as AnthropicResult.Completed
        assertEquals("private🌙", result.text)
    }

    @Test fun nonTextAndNonSuccessStopsNeverCommit() {
        for ((value, problem) in mapOf("max_tokens" to TRUNCATED, "refusal" to REFUSED,
            "tool_use" to UNSUPPORTED, "stop_sequence" to UNSUPPORTED, "future" to UNSUPPORTED)) {
            assertEquals(problem, failed(complete.replace("end_turn", value)))
        }
        assertEquals(UNSUPPORTED, failed(complete.replace("text_delta", "thinking_delta")))
        assertEquals(UNSUPPORTED, failed(complete.replace("\"text\",", "\"tool_use\",")))
        assertEquals(INTERRUPTED, failed(complete.replace("content_block_stop\",", "content_block_stop\",\"incomplete\":true,")))
    }

    @Test fun typedErrorsAfterPartialOutput() {
        for ((status, type) in mapOf(401 to "authentication_error", 402 to "billing_error",
            403 to "permission_error", 429 to "rate_limit_error", 529 to "overloaded_error")) {
            val error = event("error", ""","error":{"type":"$type","message":"sensitive"}""")
            val result = read(start + block + error + reason + stop) as AnthropicResult.Incomplete
            assertEquals(AnthropicProblem.http(status), result.problem)
            assertEquals("private🌙", result.partialText)
            assertFalse("sensitive" in result.toString() || "private" in result.toString())
        }
        assertEquals(CHECK_BILLING, AnthropicProblem.http(402))
        assertEquals(CHECK_KEY, AnthropicProblem.http(401))
        assertEquals(CHECK_LIMITS_OR_WAIT, AnthropicProblem.http(429))
    }

    @Test fun cancelledOrBrokenTransportOverridesApparentSuccess() {
        val job = Job()
        val stream = AnthropicStream(model, job)
        assertTrue(stream.feed(complete.encodeToByteArray()))
        job.cancel()
        assertFalse(stream.feed(byteArrayOf()))
        assertEquals(CANCELLED, (stream.finish() as AnthropicResult.Incomplete).problem)
        val broken = AnthropicStream(model, Job())
        broken.feed(complete.encodeToByteArray())
        assertEquals(CHECK_CONNECTION, (broken.finish(true) as AnthropicResult.Incomplete).problem)
    }

    @Test fun parserAndOutputLimitsAreSticky() {
        val stream = AnthropicStream(model, Job())
        assertFalse(stream.feed(byteArrayOf(-1, 10)))
        assertFalse(stream.feed(complete.encodeToByteArray()))
        assertEquals(MALFORMED, (stream.finish() as AnthropicResult.Incomplete).problem)
        assertEquals(LIMIT, failed(":".repeat(32769)))
        assertEquals(LIMIT, failed(event("ping", ",\"x\":" + "[".repeat(30))))
        assertEquals(LIMIT, failed(start + open + delta("a".repeat(8193))))
        assertEquals(LIMIT, failed(start + open + delta("a".repeat(8192)).repeat(8) + delta("x")))
    }
}

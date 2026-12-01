package io.github.grassified.wristprompt.openrouter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal const val OPENROUTER_MAX_STRING_CHARS = 8_192
internal const val OPENROUTER_MAX_JSON_DEPTH = 24
private const val MAX_JSON_VALUES = 4_096

internal fun decodeOpenRouterStreamObject(source: String): JsonObject {
    // JsonObject would otherwise collapse duplicate names, including a second finish_reason.
    CheckedJson(source).validate()
    return parseStreamJson { Json.parseToJsonElement(source) as? JsonObject } ?: malformedStream()
}

private inline fun <T> parseStreamJson(parse: () -> T): T = try {
    parse()
} catch (_: IllegalArgumentException) {
    malformedStream()
}

private class CheckedJson(private val source: String) {
    private var next = 0
    private var values = 0

    fun validate() {
        value(0)
        spaces()
        if (next != source.length) malformedStream()
    }

    private fun value(depth: Int) {
        if (++values > MAX_JSON_VALUES) streamFailure(OpenRouterStreamProblem.JSON_VALUE_LIMIT)
        spaces()
        when (peek()) {
            '{' -> container(depth + 1, '}', objectValue = true)
            '[' -> container(depth + 1, ']', objectValue = false)
            '"' -> string()
            else -> primitive()
        }
    }

    private fun container(depth: Int, end: Char, objectValue: Boolean) {
        if (depth > OPENROUTER_MAX_JSON_DEPTH) streamFailure(OpenRouterStreamProblem.JSON_DEPTH_LIMIT)
        next++
        spaces()
        if (take(end)) return
        val names = if (objectValue) HashSet<String>() else null
        do {
            if (names != null) {
                spaces()
                if (peek() != '"' || !names.add(string())) malformedStream()
                spaces()
                if (!take(':')) malformedStream()
            }
            value(depth)
            spaces()
        } while (take(','))
        if (!take(end)) malformedStream()
    }

    private fun string(): String {
        val start = next++
        var escaped = false
        while (next < source.length) {
            val char = source[next++]
            if (char == '"') {
                val decoded = if (escaped) {
                    parseStreamJson { Json.decodeFromString<String>(source.substring(start, next)) }
                } else source.substring(start + 1, next - 1)
                if (decoded.length > OPENROUTER_MAX_STRING_CHARS) {
                    streamFailure(OpenRouterStreamProblem.JSON_STRING_LIMIT)
                }
                if (escaped && !Charsets.UTF_8.newEncoder().canEncode(decoded)) malformedStream()
                return decoded
            }
            if (char < ' ') malformedStream()
            if (char == '\\') {
                // The Kotlin decoder validates the escape alphabet and hexadecimal digits.
                escaped = true
                if (next == source.length || source[next] < ' ') malformedStream()
                next++
            }
        }
        malformedStream()
    }

    private fun primitive() {
        val start = next
        while (next < source.length && peek() !in PRIMITIVE_END) next++
        val token = source.substring(start, next)
        if (token != "null" && token != "true" && token != "false" && !NUMBER.matches(token)) malformedStream()
    }

    private fun spaces() {
        while (peek() in WHITESPACE) next++
    }

    private fun peek(): Char? = source.getOrNull(next)

    private fun take(char: Char): Boolean {
        if (peek() != char) return false
        next++
        return true
    }

    private companion object {
        val WHITESPACE = setOf(' ', '\t', '\r', '\n')
        val PRIMITIVE_END = WHITESPACE + setOf(',', '}', ']')
        val NUMBER = Regex("-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?")
    }
}

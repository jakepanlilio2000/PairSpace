// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * A tiny, strict JSON codec for the pure JVM layer.
 *
 * The app deliberately does not use `org.json` outside the Android layer: the JVM unit-test
 * runtime returns default (null) values for framework classes, so a pure engine that imported
 * `org.json` could not be tested at all. This codec is the local Isomorphism used by the
 * `.pairspace` backup manifest and the relay envelope: same subset in both directions
 * (objects, arrays, strings, numbers, booleans, null), insertion-ordered objects, no leniency.
 *
 * Values are represented as:
 * - `Map<String, Any?>` (insertion ordered) for objects,
 * - `List<Any?>` for arrays,
 * - `String`, `Long` (integral), `Double`, `Boolean`, `null`.
 *
 * [parse] throws [IllegalArgumentException] for malformed input; callers wrap it in `runCatching`.
 */
object Json {

    /** Serialises [value] deterministically: map iteration order is preserved. */
    fun encode(value: Any?): String = StringBuilder().also { append(it, value) }.toString()

    private fun append(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> appendString(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int -> out.append(value)
            is Long -> out.append(value)
            is Short -> out.append(value)
            is Byte -> out.append(value)
            is Float -> appendNumber(out, value.toDouble())
            is Double -> appendNumber(out, value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (key !is String) throw IllegalArgumentException("JSON object keys must be strings")
                    if (!first) out.append(',')
                    first = false
                    appendString(out, key)
                    out.append(':')
                    append(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    append(out, item)
                }
                out.append(']')
            }
            else -> appendString(out, value.toString())
        }
    }

    private fun appendNumber(out: StringBuilder, value: Double) {
        if (value.isNaN() || value.isInfinite()) throw IllegalArgumentException("JSON cannot carry non-finite numbers")
        if (value == value.toLong().toDouble()) out.append(value.toLong()) else out.append(value)
    }

    private fun appendString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') {
                    out.append("\\u")
                    out.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    /** Parses one JSON value; rejects trailing content and every non-standard extension. */
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWhitespace()
        require(parser.atEnd()) { "trailing content at ${parser.position}" }
        return value
    }

    /** Convenience: parse and require an object root. */
    fun parseObject(text: String): Map<String, Any?> {
        val value = parse(text)
        require(value is Map<*, *>) { "expected a JSON object" }
        @Suppress("UNCHECKED_CAST")
        return value as Map<String, Any?>
    }

    private class Parser(private val text: String) {
        var position = 0
            private set

        fun atEnd(): Boolean = position >= text.length

        fun skipWhitespace() {
            while (position < text.length && text[position].isWhitespace()) position++
        }

        fun value(): Any? {
            skipWhitespace()
            require(!atEnd()) { "unexpected end of JSON" }
            return when (val ch = text[position]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (ch == '-' || ch in '0'..'9') num() else error("unexpected character '$ch'")
            }
        }

        private fun obj(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                position++
                return map
            }
            while (true) {
                skipWhitespace()
                require(peek() == '"') { "object key must be a string" }
                val key = str()
                skipWhitespace()
                expect(':')
                map[key] = value()
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    '}' -> {
                        position++
                        return map
                    }
                    else -> error("expected ',' or '}'")
                }
            }
        }

        private fun arr(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                position++
                return list
            }
            while (true) {
                list.add(value())
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    ']' -> {
                        position++
                        return list
                    }
                    else -> error("expected ',' or ']'")
                }
            }
        }

        private fun str(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                require(!atEnd()) { "unterminated string" }
                val ch = text[position++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(!atEnd()) { "unterminated escape" }
                        when (val esc = text[position++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                require(position + 4 <= text.length) { "short unicode escape" }
                                val hex = text.substring(position, position + 4)
                                require(hex.all { it in "0123456789abcdefABCDEF" }) { "bad unicode escape" }
                                out.append(hex.toInt(16).toChar())
                                position += 4
                            }
                            else -> error("bad escape '\\$esc'")
                        }
                    }
                    else -> {
                        require(ch >= ' ') { "raw control character in string" }
                        out.append(ch)
                    }
                }
            }
        }

        private fun num(): Any {
            val start = position
            if (peek() == '-') position++
            require(position < text.length && text[position] in '0'..'9') { "bad number" }
            if (text[position] == '0') {
                position++
            } else {
                while (position < text.length && text[position] in '0'..'9') position++
            }
            var integral = true
            if (position < text.length && text[position] == '.') {
                integral = false
                position++
                require(position < text.length && text[position] in '0'..'9') { "bad fraction" }
                while (position < text.length && text[position] in '0'..'9') position++
            }
            if (position < text.length && (text[position] == 'e' || text[position] == 'E')) {
                integral = false
                position++
                if (position < text.length && (text[position] == '+' || text[position] == '-')) position++
                require(position < text.length && text[position] in '0'..'9') { "bad exponent" }
                while (position < text.length && text[position] in '0'..'9') position++
            }
            val raw = text.substring(start, position)
            return if (integral) (raw.toLongOrNull() ?: raw.toDouble()) else raw.toDouble()
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, position)) { "expected '$word'" }
            position += word.length
            return value
        }

        private fun peek(): Char {
            require(!atEnd()) { "unexpected end of JSON" }
            return text[position]
        }

        private fun expect(ch: Char) {
            require(!atEnd() && text[position] == ch) { "expected '$ch'" }
            position++
        }

        private fun error(message: String): Nothing =
            throw IllegalArgumentException("$message at $position")
    }
}

package com.tjz.padguard.util

/**
 * 纯 Kotlin / JVM 零依赖轻量级 RFC 8259 JSON 解析与序列化工具：
 * 解决 Android 单元测试（android.jar）中 org.json.JSONObject / JSONArray 为未实现 Stub 的问题，
 * 使核心加密信封、持久化防重放账本与 OTA 清单校验在无真机 JVM 环境下 100% 原生运行。
 */
object MiniJson {

    fun quote(value: String): String = buildString(value.length + 8) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    fun encodeStringArray(items: Iterable<String>): String = buildString {
        append('[')
        var first = true
        for (item in items) {
            if (!first) append(',')
            first = false
            append(quote(item))
        }
        append(']')
    }

    fun parseObject(raw: String): Map<String, Any?>? {
        val parser = Parser(raw)
        val value = runCatching { parser.parseRoot() }.getOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
    }

    fun parseArray(raw: String): List<Any?>? {
        val parser = Parser(raw)
        val value = runCatching { parser.parseRoot() }.getOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        return value as? List<Any?>
    }

    fun optString(map: Map<String, Any?>, key: String, fallback: String = ""): String {
        val v = map[key] ?: return fallback
        return when (v) {
            is String -> v
            is Number, is Boolean -> v.toString()
            else -> fallback
        }
    }

    fun optLong(map: Map<String, Any?>, key: String, fallback: Long = 0L): Long {
        val v = map[key] ?: return fallback
        return when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: fallback
            else -> fallback
        }
    }

    fun optInt(map: Map<String, Any?>, key: String, fallback: Int = 0): Int {
        val v = map[key] ?: return fallback
        return when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: fallback
            else -> fallback
        }
    }

    private class Parser(private val src: String) {
        private var pos: Int = 0
        private val len: Int = src.length

        fun parseRoot(): Any? {
            skipWs()
            val v = parseValue()
            skipWs()
            if (pos != len) throw IllegalArgumentException("Trailing characters at $pos")
            return v
        }

        private fun skipWs() {
            while (pos < len) {
                val c = src[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
            }
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= len) throw IllegalArgumentException("Unexpected EOF")
            return when (src[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                'n' -> {
                    expectLiteral("null")
                    null
                }
                '-', in '0'..'9' -> parseNum()
                else -> throw IllegalArgumentException("Unexpected char '${src[pos]}' at $pos")
            }
        }

        private fun expectLiteral(lit: String) {
            if (!src.startsWith(lit, pos)) throw IllegalArgumentException("Expected $lit at $pos")
            pos += lit.length
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val out = LinkedHashMap<String, Any?>()
            if (pos < len && src[pos] == '}') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                if (pos >= len || src[pos] != '"') throw IllegalArgumentException("Expected string key at $pos")
                val key = parseStr()
                skipWs()
                if (pos >= len || src[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                pos++
                val value = parseValue()
                out[key] = value
                skipWs()
                if (pos >= len) throw IllegalArgumentException("Unclosed object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            skipWs()
            val out = ArrayList<Any?>()
            if (pos < len && src[pos] == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(parseValue())
                skipWs()
                if (pos >= len) throw IllegalArgumentException("Unclosed array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseStr(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < len) {
                val c = src[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (pos >= len) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = src[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > len) throw IllegalArgumentException("Incomplete unicode escape")
                            val hex = src.substring(pos, pos + 4)
                            pos += 4
                            sb.append(hex.toInt(16).toChar())
                        }
                        else -> throw IllegalArgumentException("Invalid escape \\$esc")
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNum(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            if (pos >= len || !src[pos].isDigit()) throw IllegalArgumentException("Invalid number at $start")
            while (pos < len && src[pos].isDigit()) pos++
            var isFloat = false
            if (pos < len && src[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= len || !src[pos].isDigit()) throw IllegalArgumentException("Invalid fraction at $pos")
                while (pos < len && src[pos].isDigit()) pos++
            }
            if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= len || !src[pos].isDigit()) throw IllegalArgumentException("Invalid exponent at $pos")
                while (pos < len && src[pos].isDigit()) pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }
    }
}

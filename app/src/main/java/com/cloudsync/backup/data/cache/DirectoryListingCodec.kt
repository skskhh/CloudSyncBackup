package com.cloudsync.backup.data.cache

import com.cloudsync.backup.data.model.FileItem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Zero-dependency compact JSON codec (with transparent Gzip + Base64 compression for large
 * directories) for persisting [FileItem] lists in SQLite.
 * Pure Kotlin + standard JDK (`java.util.Base64` is available on Android API 26+ and JVM tests).
 *
 * Format:
 * - Small lists: raw JSON array of 5-element tuples `[name, path, isDir(0/1), size, modifiedAt]`.
 * - Large lists (>= [DEFAULT_GZIP_THRESHOLD_BYTES]): `"gz:" + Base64(gzip(utf8Json))`,
 *   typically shrinking 5,000-20,000 item listings by 75%-85% to stay safely under Android
 *   SQLite's 2 MB `CursorWindow` single-row limit with zero schema changes.
 */
object DirectoryListingCodec {

    const val GZIP_PREFIX = "gz:"
    const val DEFAULT_GZIP_THRESHOLD_BYTES = 4 * 1024

    fun encode(items: List<FileItem>): String {
        val sb = StringBuilder(items.size * 64 + 2)
        sb.append('[')
        items.forEachIndexed { idx, item ->
            if (idx > 0) sb.append(',')
            sb.append('[')
            appendJsonString(sb, item.name)
            sb.append(',')
            appendJsonString(sb, item.path)
            sb.append(',')
            sb.append(if (item.isDirectory) '1' else '0')
            sb.append(',')
            sb.append(item.size)
            sb.append(',')
            sb.append(item.modifiedAt)
            sb.append(']')
        }
        sb.append(']')
        return sb.toString()
    }

    fun decode(json: String, isRemote: Boolean = true): List<FileItem>? {
        return try {
            Parser(json).parseList(isRemote)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Encodes [items] for SQLite storage, applying Gzip + Base64 compression when the serialized
     * UTF-8 JSON reaches [gzipThresholdBytes] and compression actually reduces byte length.
     */
    fun encodeForStorage(
        items: List<FileItem>,
        gzipThresholdBytes: Int = DEFAULT_GZIP_THRESHOLD_BYTES
    ): String {
        val rawJson = encode(items)
        val rawBytes = rawJson.toByteArray(Charsets.UTF_8)
        if (rawBytes.size < gzipThresholdBytes) {
            return rawJson
        }
        val compressed = gzip(rawBytes)
        val candidate = GZIP_PREFIX + Base64.getEncoder().encodeToString(compressed)
        return if (candidate.length < rawBytes.size) candidate else rawJson
    }

    /**
     * Decodes a payload written by [encodeForStorage] (both `"gz:"`-prefixed compressed rows and
     * legacy plain-JSON rows). Returns null if the payload is corrupted.
     */
    fun decodeFromStorage(payload: String, isRemote: Boolean = true): List<FileItem>? {
        return try {
            val json = if (payload.startsWith(GZIP_PREFIX)) {
                val compressed = Base64.getDecoder().decode(payload.substring(GZIP_PREFIX.length))
                gunzip(compressed).toString(Charsets.UTF_8)
            } else {
                payload
            }
            Parser(json).parseList(isRemote)
        } catch (_: Exception) {
            null
        }
    }

    private fun gzip(input: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(input.size / 4 + 64)
        GZIPOutputStream(baos).use { it.write(input) }
        return baos.toByteArray()
    }

    private fun gunzip(input: ByteArray): ByteArray {
        return GZIPInputStream(ByteArrayInputStream(input)).use { it.readBytes() }
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun parseList(isRemote: Boolean): List<FileItem> {
            skipWs()
            expect('[')
            skipWs()
            val out = ArrayList<FileItem>()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                out.add(parseEntry(isRemote))
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseEntry(isRemote: Boolean): FileItem {
            expect('[')
            skipWs()
            val name = parseString()
            skipWs(); expect(','); skipWs()
            val path = parseString()
            skipWs(); expect(','); skipWs()
            val isDir = parseLong() != 0L
            skipWs(); expect(','); skipWs()
            val size = parseLong()
            skipWs(); expect(','); skipWs()
            val modifiedAt = parseLong()
            skipWs(); expect(']')
            return FileItem(
                name = name,
                path = path,
                isDirectory = isDir,
                size = size,
                modifiedAt = modifiedAt,
                isRemote = isRemote
            )
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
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
                                if (pos + 4 > src.length) throw IllegalArgumentException("Short unicode escape")
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Bad escape: \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseLong(): Long {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            val digitsStart = pos
            while (pos < src.length && src[pos] in '0'..'9') pos++
            if (pos == digitsStart) throw IllegalArgumentException("Expected number at $start")
            return src.substring(start, pos).toLong()
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun peek(): Char {
            if (pos >= src.length) throw IllegalArgumentException("Unexpected EOF")
            return src[pos]
        }

        private fun expect(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos++
        }
    }
}

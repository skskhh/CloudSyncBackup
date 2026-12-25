package com.cloudsync.backup.data.archive

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Uses the JDK's built-in `java.util.zip.ZipFile` with automatic UTF-8 -> GBK -> ISO-8859-1
 * filename charset fallback so archives created on Chinese Windows never fail with `MALFORMED`.
 */
class ZipArchiveReader(file: File) : ArchiveReader {
    private val zip: ZipFile
    private val rawNameByNormalized: Map<String, ZipEntry>

    init {
        val candidateCharsets = listOfNotNull(
            Charsets.UTF_8,
            runCatching { Charset.forName("GBK") }.getOrNull(),
            Charsets.ISO_8859_1
        )
        var openedZip: ZipFile? = null
        var builtMap: Map<String, ZipEntry>? = null
        var lastErr: Throwable? = null

        for (cs in candidateCharsets) {
            val zf = try {
                ZipFile(file, cs)
            } catch (t: Throwable) {
                lastErr = t
                continue
            }
            try {
                val map = LinkedHashMap<String, ZipEntry>()
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    val norm = ArchiveReader.normalizeEntryPath(e.name, e.isDirectory)
                    if (norm.isNotEmpty()) {
                        map.putIfAbsent(norm, e)
                    }
                }
                openedZip = zf
                builtMap = map
                break
            } catch (iae: IllegalArgumentException) {
                // Typically `MALFORMED` when non-UTF-8 (e.g. GBK) entry names are read as UTF-8.
                lastErr = iae
                runCatching { zf.close() }
            } catch (t: Throwable) {
                runCatching { zf.close() }
                throw t
            }
        }

        if (openedZip == null || builtMap == null) {
            throw java.io.IOException("无法解析 ZIP 压缩包目录结构：${lastErr?.message ?: "未知编码"}", lastErr)
        }
        zip = openedZip
        rawNameByNormalized = builtMap
    }

    override fun listEntries(): List<ArchiveEntryMeta> =
        rawNameByNormalized.map { (norm, e) ->
            ArchiveEntryMeta(norm, e.isDirectory, e.size)
        }

    override fun openEntryStream(path: String): InputStream {
        val entry = rawNameByNormalized[path]
            ?: zip.getEntry(path)
            ?: throw java.io.FileNotFoundException("压缩包内找不到：$path")
        return zip.getInputStream(entry)
    }

    override fun close() = zip.close()
}

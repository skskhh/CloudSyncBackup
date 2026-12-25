package com.cloudsync.backup.data.archive

import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe 7z reader: caches metadata once and opens an isolated [SevenZFile] cursor when
 * the primary cursor is busy, preventing concurrent stream corruption during rapid preview/extract.
 */
class SevenZArchiveReader(private val file: File) : ArchiveReader {
    private val sevenZFile = SevenZFile.builder().setFile(file).get()
    private val primaryCursorBusy = AtomicBoolean(false)

    private val cachedEntries: List<ArchiveEntryMeta> by lazy {
        synchronized(this) {
            sevenZFile.entries.mapNotNull {
                val norm = ArchiveReader.normalizeEntryPath(it.name, it.isDirectory)
                if (norm.isEmpty()) null else ArchiveEntryMeta(norm, it.isDirectory, it.size)
            }
        }
    }

    override fun listEntries(): List<ArchiveEntryMeta> = cachedEntries

    override fun openEntryStream(path: String): InputStream {
        if (primaryCursorBusy.compareAndSet(false, true)) {
            return try {
                val rawStream = synchronized(this) {
                    val entry = sevenZFile.entries.firstOrNull {
                        ArchiveReader.normalizeEntryPath(it.name, it.isDirectory) == path
                    } ?: throw FileNotFoundException("压缩包内找不到：$path")
                    sevenZFile.getInputStream(entry)
                }
                object : FilterInputStream(rawStream) {
                    private val released = AtomicBoolean(false)
                    override fun close() {
                        if (released.compareAndSet(false, true)) {
                            try {
                                super.close()
                            } finally {
                                primaryCursorBusy.set(false)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                primaryCursorBusy.set(false)
                throw t
            }
        }

        // Primary cursor is currently streaming another entry; open an isolated handle.
        val extra = SevenZFile.builder().setFile(file).get()
        return try {
            val entry = extra.entries.firstOrNull {
                ArchiveReader.normalizeEntryPath(it.name, it.isDirectory) == path
            } ?: throw FileNotFoundException("压缩包内找不到：$path")
            val raw = extra.getInputStream(entry)
            object : FilterInputStream(raw) {
                private val closed = AtomicBoolean(false)
                override fun close() {
                    if (closed.compareAndSet(false, true)) {
                        try {
                            super.close()
                        } finally {
                            runCatching { extra.close() }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { extra.close() }
            throw t
        }
    }

    @Synchronized
    override fun close() = sevenZFile.close()
}

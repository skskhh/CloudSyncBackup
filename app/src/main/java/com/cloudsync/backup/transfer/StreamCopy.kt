package com.cloudsync.backup.transfer

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream

/**
 * Manual buffered stream copy used when both ends expose real [InputStream]/[OutputStream]
 * that already map to disk or network sockets (local files, SFTP ChannelSftp streams).
 *
 * Deliberately reimplemented instead of Kotlin's `InputStream.copyTo()` / `Files.copy()`:
 * those helpers move the whole stream with no progress hook and no cancellation points.
 *
 * **Progress contract:** [onBytesWritten] is invoked with the cumulative number of bytes that
 * have been `write()`-and-`flush()`-ed to [output] — i.e. after the destination stream accepted
 * them. It is **not** based on bytes merely read from [input] into the local buffer. That
 * distinction matters when the source is local disk (near-instant) and the destination is a
 * remote upload: read-based progress would rocket to 100% while the network is still sending.
 *
 * **Memory contract:** only a fixed [BUFFER_SIZE] buffer lives on the heap. A 5GB file is never
 * fully materialised in RAM here.
 *
 * **Cancellation:** checks [ensureActive] before every read/write. For blocking network I/O that
 * ignores coroutine cancel, the caller must also register the underlying streams with
 * [ActiveIoRegistry] so [PasteTransferManager.cancel] can close them and unblock this loop.
 */
object StreamCopy {
    /** 64KB — fewer syscalls than 8KB without being a large memory commitment. */
    const val BUFFER_SIZE = 64 * 1024

    /**
     * @param onBytesWritten cumulative bytes successfully written+flushed to [output]
     * @return total bytes copied
     */
    suspend fun copy(
        input: InputStream,
        output: OutputStream,
        onBytesWritten: (bytesWrittenSoFar: Long) -> Unit = {}
    ): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            currentCoroutineContext().ensureActive()
            output.write(buffer, 0, read)
            // Flush so progress reflects data that left our process toward the OS/socket,
            // not data merely sitting in a userspace OutputStream buffer.
            output.flush()
            total += read
            onBytesWritten(total)
        }
        return total
    }
}

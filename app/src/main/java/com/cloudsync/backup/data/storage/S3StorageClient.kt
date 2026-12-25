package com.cloudsync.backup.data.storage

import com.cloudsync.backup.App
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.transfer.ActiveIoRegistry
import com.cloudsync.backup.transfer.CancellableIo
import com.cloudsync.backup.transfer.IoScope
import io.minio.BucketExistsArgs
import io.minio.ComposeObjectArgs
import io.minio.ComposeSource
import io.minio.CopyObjectArgs
import io.minio.CopySource
import io.minio.GetObjectArgs
import io.minio.GetPresignedObjectUrlArgs
import io.minio.ListObjectsArgs
import io.minio.MakeBucketArgs
import io.minio.MinioClient
import io.minio.PutObjectArgs
import io.minio.RemoveBucketArgs
import io.minio.RemoveObjectArgs
import io.minio.StatObjectArgs
import io.minio.http.Method
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * S3-compatible client (MinIO / AWS S3 / OSS / R2).
 * Honors [RemoteConnectionEntity.s3PathStyle], reuses [HttpClients.shared], and supports
 * recursive prefix rename/move/exists for virtual S3 directories.
 */
class S3StorageClient(private val conn: RemoteConnectionEntity) : StorageClient {
    override val isRemote = true
    override val isServerSideCopyAtomic = true
    override val isServerSideMoveAtomic = true
    override val isWriteAtomicOnOverwrite = true
    override val supportsBackgroundListingCache = true

    private val allBucketsMode: Boolean get() = conn.s3Bucket.isBlank()

    override fun canWriteFilesIn(dirPath: String): Boolean =
        !(allBucketsMode && dirPath.trim('/').isEmpty())

    private class UploadProgressTracker(
        val bucket: String,
        val objKey: String,
        val expectedLength: Long,
        val cancelled: AtomicBoolean,
        val onBytesWritten: (Long) -> Unit
    ) {
        private val partBytes = ConcurrentHashMap<String, Long>()
        val activeCalls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())

        fun matches(normalizedRequestPath: String): Boolean =
            normalizedRequestPath == objKey ||
                normalizedRequestPath == "$bucket/$objKey" ||
                normalizedRequestPath.endsWith("/$bucket/$objKey")

        fun updatePartProgress(partKey: String, bytesInPart: Long) {
            partBytes[partKey] = bytesInPart
            var sum = 0L
            for (v in partBytes.values) sum += v
            val reported = if (expectedLength > 0L) sum.coerceAtMost(expectedLength) else sum
            onBytesWritten(reported)
        }
    }

    private val activeTrackers = CopyOnWriteArrayList<UploadProgressTracker>()

    private val httpClientForS3 by lazy {
        HttpClients.shared.newBuilder()
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                val body = req.body
                if (!req.method.equals("PUT", ignoreCase = true) ||
                    body == null ||
                    req.header("x-amz-copy-source") != null ||
                    activeTrackers.isEmpty()
                ) {
                    return@addNetworkInterceptor chain.proceed(req)
                }
                val contentLen = runCatching { body.contentLength() }.getOrDefault(-1L)
                if (contentLen == 0L) {
                    return@addNetworkInterceptor chain.proceed(req)
                }
                val normPath = req.url.pathSegments.filter { it.isNotEmpty() }.joinToString("/")
                val tracker = activeTrackers.firstOrNull { it.matches(normPath) }
                    ?: return@addNetworkInterceptor chain.proceed(req)

                val partKey = req.url.queryParameter("partNumber") ?: "single"
                val call = chain.call()
                tracker.activeCalls.add(call)
                try {
                    if (tracker.cancelled.get()) {
                        throw IOException("upload cancelled")
                    }
                    val progressBody = object : RequestBody() {
                        override fun contentType(): MediaType? = body.contentType()
                        override fun contentLength(): Long = contentLen
                        override fun isOneShot(): Boolean = body.isOneShot()
                        override fun writeTo(sink: BufferedSink) {
                            var partSent = 0L
                            val countingSink = object : ForwardingSink(sink) {
                                override fun write(source: Buffer, byteCount: Long) {
                                    if (tracker.cancelled.get()) {
                                        throw IOException("upload cancelled")
                                    }
                                    super.write(source, byteCount)
                                    partSent += byteCount
                                    tracker.updatePartProgress(partKey, partSent)
                                }
                            }
                            val buffered = countingSink.buffer()
                            body.writeTo(buffered)
                            buffered.flush()
                        }
                    }
                    chain.proceed(req.newBuilder().method(req.method, progressBody).build())
                } finally {
                    tracker.activeCalls.remove(call)
                }
            }
            .build()
    }

    private val client: MinioClient by lazy {
        MinioClient.builder()
            .endpoint(conn.s3Endpoint.trim())
            .credentials(conn.s3AccessKey, conn.s3SecretKey)
            .httpClient(httpClientForS3)
            .build()
            .apply {
                if (conn.s3PathStyle) {
                    disableVirtualStyleEndpoint()
                } else {
                    enableVirtualStyleEndpoint()
                }
            }
    }

    private val activeUploadStreams = Collections.newSetFromMap(ConcurrentHashMap<InputStream, Boolean>())

    companion object {
        private const val PART_SIZE = 8L * 1024 * 1024
        private const val MAX_SINGLE_COPY_BYTES = 5L * 1024 * 1024 * 1024
        private const val COMPOSE_SLICE_BYTES = 512L * 1024 * 1024
        /**
         * Unlimited by default ([Int.MAX_VALUE]) so large self-hosted MinIO/S3 directories
         * (e.g. 5,000+ objects) finish listing in the background after the user backs out and
         * warm the SQLite directory cache for instant re-entry. Connection edits/deletes still
         * cancel in-flight listings immediately via [isActive].
         */
        const val BACKGROUND_LISTING_MAX_ITEMS = Int.MAX_VALUE

        /**
         * Collects paginated entries while honoring coroutine cancellation and an optional
         * background item cap. When [maxBackgroundItems] is [Int.MAX_VALUE] (default), detached
         * background listings run to completion.
         */
        internal fun <T, R> collectEntriesWithPaginationGuard(
            source: Iterable<T>,
            isActive: () -> Boolean,
            isForegroundWatched: () -> Boolean,
            maxBackgroundItems: Int = BACKGROUND_LISTING_MAX_ITEMS,
            transform: (T) -> R?
        ): List<R> {
            val items = mutableListOf<R>()
            var scanned = 0
            val enforceBgCap = maxBackgroundItems != Int.MAX_VALUE && maxBackgroundItems >= 0
            for (raw in source) {
                if (!isActive()) {
                    throw CancellationException("S3 listing cancelled")
                }
                if (enforceBgCap && !isForegroundWatched() && scanned >= maxBackgroundItems) {
                    throw BackgroundPaginationLimitException(scanned, maxBackgroundItems)
                }
                scanned++
                val mapped = transform(raw)
                if (mapped != null) {
                    items.add(mapped)
                }
            }
            if (!isActive()) {
                throw CancellationException("S3 listing cancelled")
            }
            return items
        }

        fun inferRegionFromEndpoint(rawEndpoint: String): String {
            val host = rawEndpoint.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
                .substringBefore(':')
                .lowercase()
            if (host.endsWith(".r2.cloudflarestorage.com")) return "auto"
            Regex("""oss-([a-z0-9-]+)\.aliyuncs\.com""").find(host)?.groupValues?.getOrNull(1)?.let { return it }
            Regex("""cos\.([a-z0-9-]+)\.myqcloud\.com""").find(host)?.groupValues?.getOrNull(1)?.let { return it }
            Regex("""s3\.([a-z0-9-]+)\.backblazeb2\.com""").find(host)?.groupValues?.getOrNull(1)?.let { return it }
            Regex("""s3[.-]([a-z0-9-]+)\.amazonaws\.com""").find(host)?.groupValues?.getOrNull(1)?.let { candidate ->
                if (candidate != "dualstack" && candidate != "accelerate") return candidate
            }
            return "us-east-1"
        }
    }

    private fun requireObjectTarget(bucket: String, keyPath: String) {
        if (bucket.isBlank() || toKey(keyPath).isBlank()) {
            throw IOException("请先进入一个存储桶（Bucket）后再上传或操作文件")
        }
    }

    private fun copySingleObject(srcBucket: String, srcKey: String, dstBucket: String, dstKey: String) {
        val stat = client.statObject(StatObjectArgs.builder().bucket(srcBucket).`object`(srcKey).build())
        val totalSize = stat.size()
        if (totalSize <= MAX_SINGLE_COPY_BYTES) {
            client.copyObject(
                CopyObjectArgs.builder().bucket(dstBucket).`object`(dstKey)
                    .source(CopySource.builder().bucket(srcBucket).`object`(srcKey).build()).build()
            )
            return
        }
        val sources = ArrayList<ComposeSource>()
        var offset = 0L
        while (offset < totalSize) {
            val length = minOf(COMPOSE_SLICE_BYTES, totalSize - offset)
            sources.add(
                ComposeSource.builder()
                    .bucket(srcBucket)
                    .`object`(srcKey)
                    .offset(offset)
                    .length(length)
                    .build()
            )
            offset += length
        }
        client.composeObject(
            ComposeObjectArgs.builder()
                .bucket(dstBucket)
                .`object`(dstKey)
                .sources(sources)
                .build()
        )
    }

    private fun splitPath(path: String): Pair<String, String> {
        if (!allBucketsMode) return conn.s3Bucket to path
        val trimmed = path.trim('/')
        if (trimmed.isEmpty()) return "" to ""
        val idx = trimmed.indexOf('/')
        return if (idx == -1) trimmed to "" else trimmed.substring(0, idx) to trimmed.substring(idx + 1)
    }

    private fun toPrefix(keyPath: String): String {
        val trimmed = keyPath.trim('/')
        return if (trimmed.isEmpty()) "" else "$trimmed/"
    }

    private fun toKey(keyPath: String): String = keyPath.trim('/')

    override suspend fun testConnection() = withContext(Dispatchers.IO) {
        if (allBucketsMode) {
            client.listBuckets()
        } else {
            val ok = client.bucketExists(BucketExistsArgs.builder().bucket(conn.s3Bucket).build())
            if (!ok) throw IOException("存储桶不存在：${conn.s3Bucket}")
        }
        Unit
    }

    override suspend fun list(path: String): List<FileItem> =
        listForBrowser(path) { true }

    override suspend fun listForBrowser(
        path: String,
        isForegroundWatched: () -> Boolean
    ): List<FileItem> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (allBucketsMode && path.trim('/').isEmpty()) {
            return@withContext client.listBuckets().map { b ->
                FileItem(
                    name = b.name(),
                    path = "/${b.name()}",
                    isDirectory = true,
                    size = 0L,
                    modifiedAt = try {
                        b.creationDate()?.toInstant()?.toEpochMilli() ?: 0L
                    } catch (_: Exception) {
                        0L
                    },
                    isRemote = true
                )
            }.sortedBy { it.name.lowercase() }
        }
        val (bucket, keyPath) = splitPath(path)
        val prefix = toPrefix(keyPath)
        val results = client.listObjects(
            ListObjectsArgs.builder()
                .bucket(bucket)
                .prefix(prefix)
                .delimiter("/")
                .build()
        )
        val job = currentCoroutineContext()[Job]
        val items = collectEntriesWithPaginationGuard(
            source = results,
            isActive = { job?.isActive != false && !Thread.currentThread().isInterrupted },
            isForegroundWatched = isForegroundWatched,
            maxBackgroundItems = BACKGROUND_LISTING_MAX_ITEMS
        ) { r ->
            val item = r.get()
            val key = item.objectName()
            if (key == prefix) return@collectEntriesWithPaginationGuard null
            val name = key.removePrefix(prefix).trimEnd('/')
            if (name.isEmpty()) return@collectEntriesWithPaginationGuard null
            FileItem(
                name = name,
                path = joinPath(path, name),
                isDirectory = item.isDir,
                size = if (item.isDir) 0L else item.size(),
                modifiedAt = try {
                    item.lastModified()?.toInstant()?.toEpochMilli() ?: 0L
                } catch (_: Exception) {
                    0L
                },
                isRemote = true
            )
        }
        items.sortedWith(compareByDescending<FileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override suspend fun mkdir(path: String) = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        if (bucket.isBlank()) return@withContext
        if (allBucketsMode && keyPath.trim('/').isEmpty()) {
            val exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build())
            }
            return@withContext
        }
        val prefix = toPrefix(keyPath)
        if (prefix.isEmpty()) return@withContext
        client.putObject(
            PutObjectArgs.builder().bucket(bucket).`object`(prefix)
                .stream(ByteArrayInputStream(ByteArray(0)), 0, -1).build()
        )
        Unit
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        if (allBucketsMode && keyPath.trim('/').isEmpty()) {
            val results = client.listObjects(ListObjectsArgs.builder().bucket(bucket).recursive(true).build())
            for (r in results) {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(r.get().objectName()).build())
            }
            client.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build())
            return@withContext
        }
        if (isDirectory) {
            val prefix = toPrefix(keyPath)
            val results = client.listObjects(
                ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true).build()
            )
            for (r in results) {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(r.get().objectName()).build())
            }
        } else {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(toKey(keyPath)).build())
        }
        Unit
    }

    override suspend fun rename(path: String, newName: String): String = withContext(Dispatchers.IO) {
        val validName = StorageClient.validateSingleEntryName(newName)
        val (bucket, keyPath) = splitPath(path)
        val trimmedKeyPath = toKey(keyPath)
        if (allBucketsMode && trimmedKeyPath.isBlank()) {
            throw IllegalStateException("不支持重命名存储桶")
        }
        val parent = trimmedKeyPath.substringBeforeLast('/', "")
        val newKeyPath = if (parent.isBlank()) validName else "$parent/$validName"
        val dstKey = toKey(newKeyPath)
        if (dstKey == trimmedKeyPath) return@withContext path

        val parentBrowserPath = path.trimEnd('/').substringBeforeLast('/', if (allBucketsMode) "/$bucket" else "/")
        val dstBrowserPath = joinPath(parentBrowserPath.ifBlank { "/" }, validName)
        if (exists(dstBrowserPath)) {
            throw IOException("目标名称已存在：$validName")
        }

        // Check whether target is a single file object or a directory prefix.
        val isSingleObject = try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).`object`(trimmedKeyPath).build())
            true
        } catch (_: Exception) {
            false
        }

        if (isSingleObject) {
            copySingleObject(bucket, trimmedKeyPath, bucket, dstKey)
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(trimmedKeyPath).build())
        } else {
            // Directory prefix rename: copy every object under `<src>/` to `<dst>/` and delete old keys.
            val srcPrefix = toPrefix(trimmedKeyPath)
            val dstPrefix = toPrefix(dstKey)
            val results = client.listObjects(
                ListObjectsArgs.builder().bucket(bucket).prefix(srcPrefix).recursive(true).build()
            )
            var movedAny = false
            for (r in results) {
                currentCoroutineContext().ensureActive()
                val oldObjKey = r.get().objectName()
                val newObjKey = dstPrefix + oldObjKey.removePrefix(srcPrefix)
                copySingleObject(bucket, oldObjKey, bucket, newObjKey)
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(oldObjKey).build())
                movedAny = true
            }
            if (!movedAny) {
                throw IOException("源对象或目录不存在：$path")
            }
        }

        dstBrowserPath
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        if (bucket.isBlank()) return@withContext true
        try {
            if (allBucketsMode && keyPath.trim('/').isEmpty()) {
                return@withContext client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())
            }
            val exactKey = toKey(keyPath)
            if (exactKey.isEmpty()) {
                return@withContext client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())
            }
            try {
                client.statObject(StatObjectArgs.builder().bucket(bucket).`object`(exactKey).build())
                return@withContext true
            } catch (_: Exception) {
            }
            // Also recognize virtual S3 folders (prefixes containing at least one object or 0-byte marker).
            val prefix = toPrefix(exactKey)
            val iter = client.listObjects(
                ListObjectsArgs.builder().bucket(bucket).prefix(prefix).maxKeys(1).build()
            ).iterator()
            iter.hasNext() && runCatching { iter.next().get() }.isSuccess
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun readText(path: String): String = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        requireObjectTarget(bucket, keyPath)
        client.getObject(GetObjectArgs.builder().bucket(bucket).`object`(toKey(keyPath)).build())
            .use { it.readBytes().toString(Charsets.UTF_8) }
    }

    override suspend fun writeText(path: String, content: String) = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        requireObjectTarget(bucket, keyPath)
        val bytes = content.toByteArray(Charsets.UTF_8)
        client.putObject(
            PutObjectArgs.builder().bucket(bucket).`object`(toKey(keyPath))
                .stream(ByteArrayInputStream(bytes), bytes.size.toLong(), -1)
                .contentType("text/plain").build()
        )
        Unit
    }

    override suspend fun openInputStream(path: String): InputStream = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        requireObjectTarget(bucket, keyPath)
        client.getObject(GetObjectArgs.builder().bucket(bucket).`object`(toKey(keyPath)).build())
    }

    override suspend fun openOutputStream(path: String): OutputStream {
        val ioScope = ActiveIoRegistry.currentScope()
        return withContext(Dispatchers.IO) {
            val tmp = File.createTempFile("s3_put_", ".part", runCatching { App.instance.cacheDir }.getOrNull())
            object : FileOutputStream(tmp) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                        FileInputStream(tmp).use { fis ->
                            putStreaming(path, fis, tmp.length(), -1L, ioScope) { }
                        }
                    } finally {
                        tmp.delete()
                    }
                }
            }
        }
    }

    override suspend fun writeStream(
        path: String,
        input: InputStream,
        contentLength: Long,
        sourceModifiedAt: Long,
        onBytesWritten: (Long) -> Unit
    ) {
        val ioScope = ActiveIoRegistry.currentScope()
        withContext(Dispatchers.IO) {
            putStreaming(path, input, contentLength, sourceModifiedAt, ioScope, onBytesWritten)
        }
    }

    private fun putStreaming(
        path: String,
        input: InputStream,
        contentLength: Long,
        sourceModifiedAt: Long,
        ioScope: IoScope,
        onBytesWritten: (Long) -> Unit
    ) {
        val (bucket, keyPath) = splitPath(path)
        requireObjectTarget(bucket, keyPath)
        val objKey = toKey(keyPath)
        val cancelled = AtomicBoolean(false)
        // Only check cancellation on InputStream reads; real upload byte progress is emitted
        // by the OkHttp network interceptor as chunks actually leave toward the socket
        // (preventing MinIO's 8MB part pre-buffering from shooting the progress bar to 100%).
        val cancellableInput = object : FilterInputStream(input) {
            override fun read(): Int {
                if (cancelled.get()) throw IOException("upload cancelled")
                return super.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (cancelled.get()) throw IOException("upload cancelled")
                return super.read(b, off, len)
            }
        }

        val tracker = UploadProgressTracker(
            bucket = bucket,
            objKey = objKey,
            expectedLength = contentLength,
            cancelled = cancelled,
            onBytesWritten = onBytesWritten
        )
        activeTrackers.add(tracker)
        activeUploadStreams.add(cancellableInput)
        val handle = CancellableIo {
            cancelled.set(true)
            tracker.activeCalls.toList().forEach { runCatching { it.cancel() } }
            runCatching { cancellableInput.close() }
        }
        ActiveIoRegistry.withIo(handle, ioScope) {
            try {
                val objectSize = if (contentLength >= 0) contentLength else -1L
                val effectivePartSize = if (objectSize > PART_SIZE * 9000L) {
                    // Scale partSize up for >70GB files so we never exceed S3's 10,000-part limit.
                    ((objectSize + 8999L) / 9000L).coerceAtLeast(PART_SIZE)
                } else {
                    PART_SIZE
                }
                val builder = PutObjectArgs.builder()
                    .bucket(bucket)
                    .`object`(objKey)
                    .stream(cancellableInput, objectSize, effectivePartSize)
                    .contentType("application/octet-stream")
                if (sourceModifiedAt > 0L) {
                    builder.userMetadata(mapOf("original-mtime" to sourceModifiedAt.toString()))
                }
                client.putObject(builder.build())
            } finally {
                activeTrackers.remove(tracker)
                activeUploadStreams.remove(cancellableInput)
            }
        }
    }

    override suspend fun stat(path: String): FileItem? = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        if (bucket.isBlank()) return@withContext null
        val exactKey = toKey(keyPath)
        if (exactKey.isBlank()) {
            val bucketExists = runCatching {
                client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())
            }.getOrDefault(false)
            return@withContext if (bucketExists) {
                FileItem(
                    name = bucket,
                    path = path,
                    isDirectory = true,
                    size = 0L,
                    modifiedAt = 0L,
                    isRemote = true
                )
            } else null
        }
        try {
            val s = client.statObject(StatObjectArgs.builder().bucket(bucket).`object`(exactKey).build())
            // Report S3's canonical lastModified to match list() so SyncRecordEntity & cache invalidation
            // compare identical timestamps across stat() and list().
            return@withContext FileItem(
                name = path.trimEnd('/').substringAfterLast('/'),
                path = path,
                isDirectory = false,
                size = s.size(),
                modifiedAt = s.lastModified()?.toInstant()?.toEpochMilli() ?: 0L,
                isRemote = true
            )
        } catch (_: Exception) {
        }
        // Recognize virtual S3 directory prefixes (0-byte folder marker or non-empty prefix).
        try {
            val prefix = toPrefix(exactKey)
            val iter = client.listObjects(
                ListObjectsArgs.builder().bucket(bucket).prefix(prefix).maxKeys(1).build()
            ).iterator()
            if (iter.hasNext() && runCatching { iter.next().get() }.isSuccess) {
                return@withContext FileItem(
                    name = path.trimEnd('/').substringAfterLast('/'),
                    path = path,
                    isDirectory = true,
                    size = 0L,
                    modifiedAt = 0L,
                    isRemote = true
                )
            }
        } catch (_: Exception) {
        }
        null
    }

    override suspend fun copy(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val (srcBucket, srcKeyPath) = splitPath(srcPath)
        val (dstBucket, dstKeyPath) = splitPath(destPath)
        if (srcBucket == dstBucket && toKey(srcKeyPath) == toKey(dstKeyPath)) return@withContext
        if (isDirectory) {
            if (srcBucket.isBlank() || dstBucket.isBlank()) {
                throw IOException("请先进入一个存储桶（Bucket）后再执行复制")
            }
            val prefix = toPrefix(srcKeyPath)
            val destPrefix = toPrefix(dstKeyPath)
            val results = client.listObjects(
                ListObjectsArgs.builder().bucket(srcBucket).prefix(prefix).recursive(true).build()
            )
            for (r in results) {
                currentCoroutineContext().ensureActive()
                val srcKey = r.get().objectName()
                val dstKey = destPrefix + srcKey.removePrefix(prefix)
                copySingleObject(srcBucket, srcKey, dstBucket, dstKey)
            }
        } else {
            requireObjectTarget(srcBucket, srcKeyPath)
            requireObjectTarget(dstBucket, dstKeyPath)
            copySingleObject(srcBucket, toKey(srcKeyPath), dstBucket, toKey(dstKeyPath))
        }
        Unit
    }

    override suspend fun move(
        srcPath: String, destPath: String, isDirectory: Boolean,
        onBytesWritten: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val (srcBucket, srcKeyPath) = splitPath(srcPath)
        val (dstBucket, dstKeyPath) = splitPath(destPath)
        // Guard against self-move deleting the object!
        if (srcBucket == dstBucket && toKey(srcKeyPath) == toKey(dstKeyPath)) return@withContext
        copy(srcPath, destPath, isDirectory, onBytesWritten)
        delete(srcPath, isDirectory)
    }

    override suspend fun getStreamableUrl(path: String): String? = withContext(Dispatchers.IO) {
        val (bucket, keyPath) = splitPath(path)
        val objKey = toKey(keyPath)
        if (bucket.isBlank() || objKey.isBlank()) return@withContext null
        try {
            client.getPresignedObjectUrl(
                GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .`object`(objKey)
                    .expiry(2, TimeUnit.HOURS)
                    .build()
            )
        } catch (_: Exception) {
            // Fallback offline SigV4 presigning when GetBucketLocation is blocked/unsupported
            // (e.g. Cloudflare R2, Alist S3, or bucket-scoped IAM keys).
            try {
                client.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                        .method(Method.GET)
                        .bucket(bucket)
                        .`object`(objKey)
                        .region(inferRegionFromEndpoint(conn.s3Endpoint))
                        .expiry(2, TimeUnit.HOURS)
                        .build()
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    override fun close() {
        val trackers = activeTrackers.toList()
        activeTrackers.clear()
        trackers.forEach { tracker ->
            tracker.cancelled.set(true)
            tracker.activeCalls.toList().forEach { runCatching { it.cancel() } }
        }
        val snapshot = activeUploadStreams.toList()
        activeUploadStreams.clear()
        snapshot.forEach { runCatching { it.close() } }
    }
}

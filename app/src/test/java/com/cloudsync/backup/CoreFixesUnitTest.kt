package com.cloudsync.backup

import com.cloudsync.backup.backup.BackupEngine
import com.cloudsync.backup.data.archive.ArchiveFormat
import com.cloudsync.backup.data.archive.ArchiveReader
import com.cloudsync.backup.data.archive.ArchiveSecurity
import com.cloudsync.backup.data.cache.DirectoryListingCodec
import com.cloudsync.backup.data.cache.MediaStreamCache
import com.cloudsync.backup.data.cache.RoomDirectoryCacheStore
import com.cloudsync.backup.data.db.PinnedFolderEntity
import com.cloudsync.backup.data.db.SyncRecordDao
import com.cloudsync.backup.data.db.SyncRecordEntity
import com.cloudsync.backup.data.model.BackupDirection
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.BackgroundPaginationLimitException
import com.cloudsync.backup.data.storage.LocalStorageClient
import com.cloudsync.backup.data.storage.S3StorageClient
import com.cloudsync.backup.data.storage.SftpHostTrustStore
import com.cloudsync.backup.data.storage.SftpStorageClient
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.transfer.PasteState
import com.cloudsync.backup.transfer.SpeedTracker
import com.cloudsync.backup.ui.browser.ArchiveOperationsHelper
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import com.cloudsync.backup.ui.browser.DirectoryListingLoader
import com.cloudsync.backup.ui.browser.FileBrowserViewModel
import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CoreFixesUnitTest {

    @Test
    fun zipSlipTraversalIsBlocked() {
        val tempRoot = Files.createTempDirectory("zip_slip_test").toFile()
        try {
            val safe = ArchiveSecurity.resolveSafeTarget(tempRoot, "photos/2026/img.jpg")
            assertTrue(safe.canonicalPath.startsWith(tempRoot.canonicalPath + File.separator))

            assertThrows(IOException::class.java) {
                ArchiveSecurity.resolveSafeTarget(tempRoot, "../../etc/passwd")
            }
            assertThrows(IOException::class.java) {
                ArchiveSecurity.resolveSafeTarget(tempRoot, "sub/../../../outside.txt")
            }
            assertThrows(IOException::class.java) {
                ArchiveSecurity.resolveSafeTarget(tempRoot, "..\\..\\outside_win.txt")
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun sanitizeFileNameStripsSeparators() {
        assertEquals(".._.._evil.apk", ArchiveSecurity.sanitizeFileName("../../evil.apk"))
        assertEquals("unnamed", ArchiveSecurity.sanitizeFileName(".."))
        assertEquals("unnamed", ArchiveSecurity.sanitizeFileName("   "))
    }

    @Test
    fun archiveFormatStripsCompoundExtensions() {
        assertEquals("photos", ArchiveFormat.TAR_GZ.stripExtension("photos.tar.gz"))
        assertEquals("photos", ArchiveFormat.TAR_GZ.stripExtension("photos.tgz"))
        assertEquals("backup", ArchiveFormat.TAR_BZ2.stripExtension("backup.tar.bz2"))
        assertEquals("archive", ArchiveFormat.SEVEN_Z.stripExtension("archive.7z"))
        assertEquals(ArchiveFormat.GZIP, ArchiveFormat.detect("server.log.gz"))
        assertEquals(ArchiveFormat.BZIP2, ArchiveFormat.detect("dump.sql.bz2"))
        assertEquals("server.log", ArchiveFormat.GZIP.stripExtension("server.log.gz"))
    }

    @Test
    fun singleEntryNameValidationBlocksTraversal() {
        assertEquals("report.txt", StorageClient.validateSingleEntryName("  report.txt  "))
        assertThrows(IOException::class.java) { StorageClient.validateSingleEntryName("../evil") }
        assertThrows(IOException::class.java) { StorageClient.validateSingleEntryName("sub/file.txt") }
        assertThrows(IOException::class.java) { StorageClient.validateSingleEntryName("sub\\file.txt") }
        assertThrows(IOException::class.java) { StorageClient.validateSingleEntryName("..") }
        assertThrows(IOException::class.java) { StorageClient.validateSingleEntryName("   ") }
    }

    @Test
    fun archivePathNormalizationHandlesLeadingDotsSlashesAndBackslashes() {
        assertEquals("folder/a.txt", ArchiveReader.normalizeEntryPath("./folder\\a.txt", false))
        assertEquals("folder/sub/", ArchiveReader.normalizeEntryPath("/folder/sub", true))
        assertEquals("", ArchiveReader.normalizeEntryPath("./", true))
    }

    @Test
    fun standaloneGzipAndTarGzExtractCleanly() = runBlocking {
        val tempDir = Files.createTempDirectory("archive_fix_test").toFile()
        try {
            val gzFile = File(tempDir, "hello.txt.gz")
            GZIPOutputStream(FileOutputStream(gzFile)).use { it.write("hello-gzip".toByteArray()) }
            val gzExtractedRoot = ArchiveOperationsHelper.extractArchive(gzFile, ArchiveFormat.GZIP)
            assertEquals("hello-gzip", File(gzExtractedRoot, "hello.txt").readText())

            val tgzFile = File(tempDir, "bundle.tar.gz")
            TarArchiveOutputStream(GzipCompressorOutputStream(FileOutputStream(tgzFile))).use { tarOut ->
                val e1 = TarArchiveEntry("./sub/one.txt")
                val b1 = "content-1".toByteArray()
                e1.size = b1.size.toLong()
                tarOut.putArchiveEntry(e1)
                tarOut.write(b1)
                tarOut.closeArchiveEntry()

                val e2 = TarArchiveEntry("/sub/two.txt")
                val b2 = "content-2".toByteArray()
                e2.size = b2.size.toLong()
                tarOut.putArchiveEntry(e2)
                tarOut.write(b2)
                tarOut.closeArchiveEntry()
            }
            val tgzRoot = ArchiveOperationsHelper.extractArchive(tgzFile, ArchiveFormat.TAR_GZ)
            assertEquals("content-1", File(tgzRoot, "sub/one.txt").readText())
            assertEquals("content-2", File(tgzRoot, "sub/two.txt").readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mirrorBackupNeverWipesDestinationWhenSourceMissingAndSyncsSameSizeModifiedFiles() = runBlocking {
        val tempDir = Files.createTempDirectory("backup_engine_test").toFile()
        try {
            val srcDir = File(tempDir, "src").apply { mkdirs() }
            val dstDir = File(tempDir, "dst").apply { mkdirs() }
            File(srcDir, "empty_sub").mkdirs()

            File(srcDir, "config.ini").apply {
                writeText("AAAA")
                setLastModified(200_000L)
            }
            val dstFile = File(dstDir, "config.ini").apply {
                writeText("BBBB") // Exact same 4-byte size, different content & older timestamp!
                setLastModified(100_000L)
            }

            val dao = InMemorySyncRecordDao()
            val client = LocalStorageClient()

            // 1. Initial sync must overwrite same-size file with older timestamp AND replicate empty dir.
            val firstRun = BackupEngine.run(
                taskId = 1L,
                direction = BackupDirection.SYNC_LOCAL_TO_REMOTE,
                local = client,
                localPath = srcDir.absolutePath,
                remote = client,
                remotePath = dstDir.absolutePath,
                syncRecordDao = dao
            )
            assertTrue(firstRun.success)
            assertEquals(1, firstRun.filesTransferred)
            assertEquals("AAAA", dstFile.readText())
            assertTrue(File(dstDir, "empty_sub").isDirectory)

            // 2. Delete source root directory completely: mirror sync MUST fail safely and NEVER delete dstFile!
            srcDir.deleteRecursively()
            assertThrows(FileNotFoundException::class.java) {
                runBlocking { client.list(srcDir.absolutePath) }
            }
            val missingSrcRun = BackupEngine.run(
                taskId = 1L,
                direction = BackupDirection.SYNC_LOCAL_TO_REMOTE,
                local = client,
                localPath = srcDir.absolutePath,
                remote = client,
                remotePath = dstDir.absolutePath,
                syncRecordDao = dao
            )
            assertFalse(missingSrcRun.success)
            assertTrue("Destination backup must remain intact!", dstFile.exists())
            assertEquals("AAAA", dstFile.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private class InMemorySyncRecordDao : SyncRecordDao {
        private val map = LinkedHashMap<Pair<Long, String>, SyncRecordEntity>()
        override suspend fun getAllForTask(taskId: Long): List<SyncRecordEntity> =
            map.values.filter { it.taskId == taskId }
        override suspend fun upsert(entity: SyncRecordEntity) {
            map[entity.taskId to entity.relPath] = entity
        }
        override suspend fun delete(taskId: Long, relPath: String) {
            map.remove(taskId to relPath)
        }
        override suspend fun deleteAllForTask(taskId: Long) {
            map.keys.removeIf { it.first == taskId }
        }
        override suspend fun deleteByPaths(taskId: Long, relPaths: List<String>) {
            relPaths.forEach { map.remove(taskId to it) }
        }
    }

    @Test
    fun sshHostKeyAlgorithmAndFingerprintParsing() {
        val algoBytes = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
        val rawKey = ByteArray(32) { it.toByte() }
        val buf = ByteBuffer.allocate(4 + algoBytes.size + 4 + rawKey.size)
        buf.putInt(algoBytes.size)
        buf.put(algoBytes)
        buf.putInt(rawKey.size)
        buf.put(rawKey)
        val blob = buf.array()

        assertEquals("ssh-ed25519", SftpHostTrustStore.parseKeyAlgorithm(blob))
        val fp = SftpHostTrustStore.computeSha256Fingerprint(blob)
        assertTrue(fp.startsWith("SHA256:"))
        assertEquals(50, fp.length) // "SHA256:" (7) + 43 base64 chars for 32-byte SHA-256
    }

    @Test
    fun directoryListingCacheInvalidatesCutSourceAndDescendantsWithoutTouchingUnrelatedDirs() {
        val sample = listOf(FileItem("a.mp4", "/sdcard/src/a.mp4", false, 100L, 1L, false))
        DirectoryListingCache.put(false, -1L, "/sdcard/src", sample)
        DirectoryListingCache.put(false, -1L, "/sdcard/src/sub", sample)
        DirectoryListingCache.put(false, -1L, "/sdcard/dst", sample)
        DirectoryListingCache.put(false, -1L, "/sdcard/untouched", sample)

        // Simulate moving /sdcard/src/sub and /sdcard/src/a.mp4 into /sdcard/dst
        DirectoryListingCache.invalidateParentOf(false, -1L, "/sdcard/src/a.mp4")
        DirectoryListingCache.invalidatePathAndDescendants(false, -1L, "/sdcard/src/sub")
        DirectoryListingCache.invalidatePathAndDescendants(false, -1L, "/sdcard/dst")

        assertNull(DirectoryListingCache.get(false, -1L, "/sdcard/src"))
        assertNull(DirectoryListingCache.get(false, -1L, "/sdcard/src/sub"))
        assertNull(DirectoryListingCache.get(false, -1L, "/sdcard/dst"))
        assertNotNull(DirectoryListingCache.get(false, -1L, "/sdcard/untouched"))
    }

    @Test
    fun localAtomicDirectoryMovePreservesNestedHierarchy() = runBlocking {
        val tempDir = Files.createTempDirectory("atomic_dir_move_test").toFile()
        try {
            val client = LocalStorageClient()
            assertTrue(client.supportsAtomicDirectoryMove)
            val srcFolder = File(tempDir, "from/Album").apply { mkdirs() }
            File(srcFolder, "2026/sub").mkdirs()
            File(srcFolder, "2026/sub/photo.jpg").writeText("jpeg-bytes")
            val dstFolder = File(tempDir, "to/Album")

            client.move(srcFolder.absolutePath, dstFolder.absolutePath, isDirectory = true)

            assertFalse(srcFolder.exists())
            assertTrue(File(dstFolder, "2026/sub/photo.jpg").exists())
            assertEquals("jpeg-bytes", File(dstFolder, "2026/sub/photo.jpg").readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun gbkChineseZipReadsAndExtractsWithoutMalformed() = runBlocking {
        val tempDir = Files.createTempDirectory("gbk_zip_test").toFile()
        try {
            val gbk = Charset.forName("GBK")
            val zipFile = File(tempDir, "windows_gbk.zip")
            ZipOutputStream(FileOutputStream(zipFile), gbk).use { zos ->
                val entry = ZipEntry("测试目录/中文文档.txt")
                zos.putNextEntry(entry)
                zos.write("你好世界-GBK".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            ArchiveReader.open(zipFile, ArchiveFormat.ZIP).use { reader ->
                val entries = reader.listEntries()
                assertEquals(1, entries.size)
                assertEquals("测试目录/中文文档.txt", entries[0].path)
            }

            val extractedRoot = ArchiveOperationsHelper.extractArchive(zipFile, ArchiveFormat.ZIP)
            val extractedFile = File(extractedRoot, "测试目录/中文文档.txt")
            assertTrue(extractedFile.exists())
            assertEquals("你好世界-GBK", extractedFile.readText(Charsets.UTF_8))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun customZipNamingAndNonOverwritingExtractDir() = runBlocking {
        val tempDir = Files.createTempDirectory("zip_naming_test").toFile()
        try {
            val srcFile = File(tempDir, "report.txt").apply { writeText("v1-content") }
            val item = FileItem("report.txt", srcFile.absolutePath, false, srcFile.length(), srcFile.lastModified(), false)

            val firstZip = ArchiveOperationsHelper.compressToZip(listOf(item), tempDir.absolutePath, "我的归档")
            assertEquals("我的归档.zip", firstZip.name)
            assertTrue(firstZip.exists())

            val secondZip = ArchiveOperationsHelper.compressToZip(listOf(item), tempDir.absolutePath, "我的归档.zip")
            assertEquals("我的归档 (2).zip", secondZip.name)
            assertTrue(secondZip.exists())

            // Pre-create target directory with existing file to ensure default extraction creates "我的归档 (2)"
            val existingDir = File(tempDir, "我的归档").apply { mkdirs() }
            val existingMarker = File(existingDir, "report.txt").apply { writeText("do-not-overwrite") }

            val extracted = ArchiveOperationsHelper.extractArchive(firstZip, ArchiveFormat.ZIP)
            assertEquals("我的归档 (2)", extracted.name)
            assertEquals("do-not-overwrite", existingMarker.readText())
            assertEquals("v1-content", File(extracted, "report.txt").readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun s3EndpointRegionInferenceCoversMajorProviders() {
        assertEquals("auto", S3StorageClient.inferRegionFromEndpoint("https://abc123.r2.cloudflarestorage.com"))
        assertEquals("cn-hangzhou", S3StorageClient.inferRegionFromEndpoint("https://oss-cn-hangzhou.aliyuncs.com"))
        assertEquals("ap-shanghai", S3StorageClient.inferRegionFromEndpoint("https://cos.ap-shanghai.myqcloud.com"))
        assertEquals("us-west-004", S3StorageClient.inferRegionFromEndpoint("https://s3.us-west-004.backblazeb2.com"))
        assertEquals("ap-northeast-1", S3StorageClient.inferRegionFromEndpoint("https://s3.ap-northeast-1.amazonaws.com"))
        assertEquals("us-east-1", S3StorageClient.inferRegionFromEndpoint("https://minio.example.com:9000"))
    }

    @Test
    fun backupEngineSkipsStagingFilesCleansStaleStagingAndUsesAtomicOverwrite() = runBlocking {
        val tempDir = Files.createTempDirectory("backup_staging_test").toFile()
        try {
            val srcDir = File(tempDir, "src").apply { mkdirs() }
            val dstDir = File(tempDir, "dst").apply { mkdirs() }

            val now = System.currentTimeMillis()
            File(srcDir, "real.txt").apply {
                writeText("new-data")
                setLastModified(now)
            }
            File(srcDir, "${BackupEngine.STAGING_PREFIX}src_half.tmp").apply {
                writeText("half-baked")
                setLastModified(now)
            }

            File(dstDir, "real.txt").apply {
                writeText("old")
                setLastModified(now - 60_000L)
            }
            val stalePart = File(dstDir, "${BackupEngine.STAGING_PREFIX}orphan_old.tmp").apply {
                writeText("orphan")
                setLastModified(now - 2 * 3600_000L) // >1h stale
            }
            val freshPart = File(dstDir, "${BackupEngine.STAGING_PREFIX}in_progress.tmp").apply {
                writeText("active")
                setLastModified(now - 60_000L) // <1h fresh
            }

            val writtenPaths = mutableListOf<String>()
            var moveCalls = 0
            val delegate = LocalStorageClient()
            val atomicDstClient = object : StorageClient by delegate {
                override val isWriteAtomicOnOverwrite: Boolean = true
                override suspend fun writeStream(
                    path: String,
                    input: InputStream,
                    contentLength: Long,
                    sourceModifiedAt: Long,
                    onBytesWritten: (Long) -> Unit
                ) {
                    writtenPaths.add(path)
                    delegate.writeStream(path, input, contentLength, sourceModifiedAt, onBytesWritten)
                }

                override suspend fun move(
                    srcPath: String,
                    destPath: String,
                    isDirectory: Boolean,
                    onBytesWritten: (Long) -> Unit
                ) {
                    moveCalls++
                    delegate.move(srcPath, destPath, isDirectory, onBytesWritten)
                }
            }

            val result = BackupEngine.run(
                taskId = 7L,
                direction = BackupDirection.COPY_LOCAL_TO_REMOTE,
                local = delegate,
                localPath = srcDir.absolutePath,
                remote = atomicDstClient,
                remotePath = dstDir.absolutePath,
                syncRecordDao = InMemorySyncRecordDao()
            )

            assertTrue(result.success)
            assertEquals(1, result.filesTransferred)
            assertEquals("new-data", File(dstDir, "real.txt").readText())
            assertFalse("Staging file on source must never be synced", File(dstDir, "${BackupEngine.STAGING_PREFIX}src_half.tmp").exists())
            assertFalse("Stale staging file on destination must be cleaned up", stalePart.exists())
            assertTrue("Fresh staging file (<1h) must not be prematurely deleted", freshPart.exists())
            assertEquals("Atomic overwrite client must not use staging move", 0, moveCalls)
            assertTrue(
                "Atomic overwrite client must write directly to final path",
                writtenPaths.all { !it.contains(BackupEngine.STAGING_PREFIX) }
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pasteProgressPercentUsesTrueByteRatioAndZeroByteFileCompletion() {
        val oneGb = 1024L * 1024L * 1024L
        // Single 1GB file at 0 bytes MUST start at 0%, never 50%.
        assertEquals(
            0,
            PasteState.Running("复制", "movie.mp4", 1, 1, 0L, oneGb, completedFiles = 0).percent
        )
        assertEquals(
            50,
            PasteState.Running("复制", "movie.mp4", 1, 1, oneGb / 2, oneGb, completedFiles = 0).percent
        )
        assertEquals(
            100,
            PasteState.Running("复制", "movie.mp4", 1, 1, oneGb, oneGb, completedFiles = 1).percent
        )
        // Atomic server op caps at 99% while still in flight.
        assertEquals(
            99,
            PasteState.Running("移动", "movie.mp4", 1, 1, oneGb, oneGb, isAtomicServerOp = true, completedFiles = 1).percent
        )
        // Zero-byte batch must reach 100% cleanly via completedFiles instead of stalling at 50%.
        assertEquals(
            0,
            PasteState.Running("复制", "a.txt", 1, 4, 0L, 0L, completedFiles = 0).percent
        )
        assertEquals(
            50,
            PasteState.Running("复制", "b.txt", 2, 4, 0L, 0L, completedFiles = 2).percent
        )
        assertEquals(
            100,
            PasteState.Running("复制", "d.txt", 4, 4, 0L, 0L, completedFiles = 4).percent
        )
    }

    @Test
    fun speedTrackerRetainsLastSpeedBetweenFilesAndResetsAfterConflictPause() {
        val tracker = SpeedTracker(windowMs = 4000L)
        assertEquals(0L, tracker.currentSpeed())
        tracker.sample(1000L, 0L)
        val speed = tracker.sample(2000L, 2_000_000L)
        assertEquals(2_000_000L, speed)
        // Between files currentSpeed() keeps the last computed speed (no flicker to 0).
        assertEquals(2_000_000L, tracker.currentSpeed())
        // Reset (e.g. after conflict dialog wait) clears both window and cached speed.
        tracker.reset()
        assertEquals(0L, tracker.currentSpeed())
    }

    @Test
    fun pinnedFolderNormalizationAndViewModelDirectLaunchWorkAsExpected() {
        assertEquals("/media/movies", PinnedFolderEntity.normalizePath("/media/movies/"))
        assertEquals("/DCIM/Camera", PinnedFolderEntity.normalizePath("\\DCIM\\Camera\\"))
        assertEquals("/", PinnedFolderEntity.normalizePath("///"))
        assertEquals("电影", PinnedFolderEntity.defaultTitle("/bucket/常用/电影/"))
        assertEquals("根目录", PinnedFolderEntity.defaultTitle("/"))

        val vm = FileBrowserViewModel()
        vm.initIfNeeded(
            initialIsRemote = true,
            initialConnectionId = 42L,
            initialRootPath = "/media/",
            initialPickerMode = false,
            initialTargetPath = "/media/movies/2026",
            initialPinnedId = 9L
        )
        assertEquals("/media/", vm.rootPath)
        assertEquals("/media/movies/2026", vm.currentPath)
        assertEquals(9L, vm.launchPinnedId)
        assertEquals("/media/movies/2026", vm.pinnedEntryPath)
        assertTrue(vm.isAtPinnedEntry())
        assertFalse(vm.shouldNavigateUpOnBack())
        assertFalse(vm.shouldPersistBrowsingSession())

        // Entering a deeper subfolder keeps pinnedEntryPath so back returns to entry, then Home,
        // and still does not overwrite normal browsing session state.
        vm.currentPath = "/media/movies/2026/action"
        assertFalse(vm.isAtPinnedEntry())
        assertTrue(vm.shouldNavigateUpOnBack())
        assertFalse(vm.shouldPersistBrowsingSession())
        vm.clearPinnedEntryIfOutside("/media/movies/2026")
        vm.currentPath = "/media/movies/2026"
        assertTrue(vm.isAtPinnedEntry())
        assertFalse(vm.shouldNavigateUpOnBack())
        assertFalse(vm.shouldPersistBrowsingSession())

        // Explicitly navigating above pinnedEntryPath (e.g. via Up button or breadcrumb) clears boundary.
        vm.clearPinnedEntryIfOutside("/media/movies")
        vm.currentPath = "/media/movies"
        assertNull(vm.pinnedEntryPath)
        assertFalse(vm.isAtPinnedEntry())
        assertTrue(vm.shouldNavigateUpOnBack())
        assertTrue(vm.shouldPersistBrowsingSession())

        // Non-pinned launch must never set pinnedEntryPath and should persist normal browsing session.
        val vmRegular = FileBrowserViewModel()
        vmRegular.initIfNeeded(
            initialIsRemote = true,
            initialConnectionId = 42L,
            initialRootPath = "/media",
            initialPickerMode = false,
            initialTargetPath = "/media/movies",
            initialPinnedId = -1L
        )
        assertNull(vmRegular.pinnedEntryPath)
        assertFalse(vmRegular.isAtPinnedEntry())
        assertTrue(vmRegular.shouldNavigateUpOnBack())
        assertTrue(vmRegular.shouldPersistBrowsingSession())

        // Picker mode must not overwrite normal browsing session state either.
        val vmPicker = FileBrowserViewModel()
        vmPicker.initIfNeeded(
            initialIsRemote = false,
            initialConnectionId = -1L,
            initialRootPath = "/storage/emulated/0",
            initialPickerMode = true,
            initialTargetPath = "/storage/emulated/0/DCIM",
            initialPinnedId = -1L
        )
        assertFalse(vmPicker.shouldPersistBrowsingSession())

        // Outside rootPath must fall back cleanly to rootPath instead of escaping root boundary.
        val vmOutside = FileBrowserViewModel()
        vmOutside.initIfNeeded(
            initialIsRemote = true,
            initialConnectionId = 42L,
            initialRootPath = "/media",
            initialPickerMode = false,
            initialTargetPath = "/other/secret",
            initialPinnedId = 10L
        )
        assertEquals("/media", vmOutside.currentPath)

        // Entry from Home "本机存储" or "远程存储" list (initialTargetPath = null) must always land
        // on rootPath even if BrowsingSessionState remembers a deeper folder for source switching.
        com.cloudsync.backup.ui.browser.BrowsingSessionState.save(false, -1L, "/storage/emulated/0/Download")
        com.cloudsync.backup.ui.browser.BrowsingSessionState.save(true, 42L, "/media/movies/2026")
        val vmLocalFromHome = FileBrowserViewModel()
        vmLocalFromHome.initIfNeeded(
            initialIsRemote = false,
            initialConnectionId = -1L,
            initialRootPath = "/storage/emulated/0",
            initialPickerMode = false
        )
        assertEquals("/storage/emulated/0", vmLocalFromHome.currentPath)
        val vmRemoteFromList = FileBrowserViewModel()
        vmRemoteFromList.initIfNeeded(
            initialIsRemote = true,
            initialConnectionId = 42L,
            initialRootPath = "/media",
            initialPickerMode = false
        )
        assertEquals("/media", vmRemoteFromList.currentPath)
        com.cloudsync.backup.ui.browser.BrowsingSessionState.clearRemote(42L)

        // Sort preference scopes must stay isolated per entry point:
        // local storage, each remote connection, and each pinned Home folder.
        assertEquals("local", vmLocalFromHome.sortScopeKey())
        assertEquals("remote_42", vmRemoteFromList.sortScopeKey())
        val vmRemoteOther = FileBrowserViewModel()
        vmRemoteOther.initIfNeeded(
            initialIsRemote = true,
            initialConnectionId = 99L,
            initialRootPath = "/",
            initialPickerMode = false
        )
        assertEquals("remote_99", vmRemoteOther.sortScopeKey())

        val vmPinnedLocal = FileBrowserViewModel()
        vmPinnedLocal.initIfNeeded(
            initialIsRemote = false,
            initialConnectionId = -1L,
            initialRootPath = "/storage/emulated/0",
            initialPickerMode = false,
            initialTargetPath = "/storage/emulated/0/Download",
            initialPinnedId = 15L
        )
        assertEquals("pinned_local_/storage/emulated/0/Download", vmPinnedLocal.sortScopeKey())
        // Subfolders inside the pinned shortcut keep the pinned entry's sort scope.
        vmPinnedLocal.currentPath = "/storage/emulated/0/Download/Sub"
        assertEquals("pinned_local_/storage/emulated/0/Download", vmPinnedLocal.sortScopeKey())
        // Explicitly leaving the pinned folder scope reverts to the normal local storage sort scope.
        vmPinnedLocal.clearPinnedEntryIfOutside("/storage/emulated/0")
        vmPinnedLocal.currentPath = "/storage/emulated/0"
        assertEquals("local", vmPinnedLocal.sortScopeKey())

        val vmPinnedRemote = FileBrowserViewModel()
        vmPinnedRemote.initIfNeeded(
            initialIsRemote = true,
            initialConnectionId = 42L,
            initialRootPath = "/media",
            initialPickerMode = false,
            initialTargetPath = "/media/movies/",
            initialPinnedId = 16L
        )
        assertEquals("pinned_remote_42_/media/movies", vmPinnedRemote.sortScopeKey())
        assertFalse(vmPinnedRemote.sortScopeKey() == vmRemoteFromList.sortScopeKey())
    }

    @Test
    fun directoryListingCodecRoundTripsSpecialCharsAndHandlesCorruption() {
        val items = listOf(
            FileItem("电影 \"2026\"\\精选\n版", "/bucket/电影 \"2026\"\\精选\n版", true, 0L, 1734000000000L, true),
            FileItem("报告_100%_终稿.pdf", "/bucket/报告_100%_终稿.pdf", false, 9876543210L, 1734000012345L, true),
            FileItem("", "/bucket/empty", false, 0L, 0L, true)
        )
        val encoded = DirectoryListingCodec.encode(items)
        val decoded = DirectoryListingCodec.decode(encoded, isRemote = true)
        assertEquals(items, decoded)
        assertEquals(emptyList<FileItem>(), DirectoryListingCodec.decode("[]", isRemote = true))
        assertNull(DirectoryListingCodec.decode("{corrupted", isRemote = true))
        assertEquals("/bucket/a\\_b\\%c\\\\d", RoomDirectoryCacheStore.escapeLike("/bucket/a_b%c\\d"))
    }

    @Test
    fun directoryListingCachePersistsAcrossColdRestartAndClearsOnInvalidationOrDelete() = runBlocking {
        val fakeDisk = mutableMapOf<Pair<Long, String>, List<FileItem>>()
        val fakeStore = object : DirectoryListingCache.PersistentStore {
            override suspend fun load(connectionId: Long, normPath: String): List<FileItem>? =
                fakeDisk[connectionId to normPath]

            override suspend fun save(connectionId: Long, normPath: String, items: List<FileItem>) {
                fakeDisk[connectionId to normPath] = items
            }

            override suspend fun deleteSingle(connectionId: Long, normPath: String) {
                fakeDisk.remove(connectionId to normPath)
            }

            override suspend fun deletePathAndDescendants(connectionId: Long, normPath: String) {
                val prefix = if (normPath == "/") "/" else "$normPath/"
                fakeDisk.keys.removeIf { (cid, path) ->
                    cid == connectionId && (path == normPath || path.startsWith(prefix))
                }
            }

            override suspend fun deleteRemote(connectionId: Long) {
                fakeDisk.keys.removeIf { (cid, _) -> cid == connectionId }
            }
        }

        DirectoryListingCache.attachPersistentStore(fakeStore)
        try {
            val connA = 101L
            val connB = 202L
            val rootItems = listOf(FileItem("movies", "/movies", true, 0L, 100L, true))
            val movieItems = listOf(FileItem("dune.mkv", "/movies/dune.mkv", false, 4096L, 200L, true))
            val otherConnItems = listOf(FileItem("keep.txt", "/keep.txt", false, 10L, 300L, true))

            DirectoryListingCache.put(true, connA, "/", rootItems)
            DirectoryListingCache.put(true, connA, "/movies/", movieItems)
            DirectoryListingCache.put(true, connB, "/", otherConnItems)
            DirectoryListingCache.awaitPendingDiskOps()

            // Simulate app process kill (L1 cleared) and cold restart hitting L2 disk cache.
            DirectoryListingCache.clearMemoryOnly()
            assertNull(DirectoryListingCache.get(true, connA, "/movies"))
            val coldLoaded = DirectoryListingCache.getOrLoadFromDisk(true, connA, "/movies")
            assertEquals(movieItems, coldLoaded)
            // L2 hit must also backfill L1 memory cache.
            assertEquals(movieItems, DirectoryListingCache.get(true, connA, "/movies/"))

            // Invalidating parent / descendant must clear both L1 and L2.
            DirectoryListingCache.invalidatePathAndDescendants(true, connA, "/movies")
            DirectoryListingCache.awaitPendingDiskOps()
            DirectoryListingCache.clearMemoryOnly()
            assertNull(DirectoryListingCache.getOrLoadFromDisk(true, connA, "/movies"))
            assertEquals(rootItems, DirectoryListingCache.getOrLoadFromDisk(true, connA, "/"))

            // Clearing/deleting connection A must wipe connA on disk without touching connB.
            DirectoryListingCache.clearRemoteAndAwaitDisk(connA)
            assertNull(DirectoryListingCache.getOrLoadFromDisk(true, connA, "/"))
            assertEquals(otherConnItems, DirectoryListingCache.getOrLoadFromDisk(true, connB, "/"))
        } finally {
            DirectoryListingCache.attachPersistentStore(null)
            DirectoryListingCache.clearMemoryOnly()
        }
    }

    private fun newInMemoryPersistentStore(): Pair<MutableMap<Pair<Long, String>, List<FileItem>>, DirectoryListingCache.PersistentStore> {
        val map = mutableMapOf<Pair<Long, String>, List<FileItem>>()
        val store = object : DirectoryListingCache.PersistentStore {
            override suspend fun load(connectionId: Long, normPath: String): List<FileItem>? =
                map[connectionId to normPath]

            override suspend fun save(connectionId: Long, normPath: String, items: List<FileItem>) {
                map[connectionId to normPath] = items
            }

            override suspend fun deleteSingle(connectionId: Long, normPath: String) {
                map.remove(connectionId to normPath)
            }

            override suspend fun deletePathAndDescendants(connectionId: Long, normPath: String) {
                val prefix = if (normPath == "/") "/" else "$normPath/"
                map.keys.removeIf { (cid, path) ->
                    cid == connectionId && (path == normPath || path.startsWith(prefix))
                }
            }

            override suspend fun deleteRemote(connectionId: Long) {
                map.keys.removeIf { (cid, _) -> cid == connectionId }
            }
        }
        return map to store
    }

    private class StubListingClient(
        override val supportsBackgroundListingCache: Boolean,
        private val onList: suspend (path: String, isForegroundWatched: () -> Boolean) -> List<FileItem>
    ) : StorageClient {
        override val isRemote = true
        override suspend fun testConnection() = Unit
        override suspend fun list(path: String): List<FileItem> = onList(path) { true }
        override suspend fun listForBrowser(path: String, isForegroundWatched: () -> Boolean): List<FileItem> =
            onList(path, isForegroundWatched)
        override suspend fun mkdir(path: String) = Unit
        override suspend fun delete(path: String, isDirectory: Boolean) = Unit
        override suspend fun rename(path: String, newName: String): String = newName
        override suspend fun exists(path: String): Boolean = true
        override suspend fun readText(path: String): String = ""
        override suspend fun writeText(path: String, content: String) = Unit
        override suspend fun openInputStream(path: String): InputStream = throw UnsupportedOperationException()
        override suspend fun openOutputStream(path: String): OutputStream = throw UnsupportedOperationException()
        override suspend fun stat(path: String): FileItem? = null
        override suspend fun getStreamableUrl(path: String): String? = null
        override fun close() = Unit
    }

    @Test
    fun directoryListingLoaderDeduplicatesSingleFlightAndCachesAfterUiBackout() = runBlocking {
        val (fakeDisk, fakeStore) = newInMemoryPersistentStore()
        DirectoryListingCache.attachPersistentStore(fakeStore)
        val connId = 301L
        try {
            val expected = listOf(FileItem("clip.mp4", "/videos/clip.mp4", false, 2048L, 1000L, true))
            val calls = AtomicInteger(0)
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            val client = StubListingClient(supportsBackgroundListingCache = true) { _, _ ->
                calls.incrementAndGet()
                started.complete(Unit)
                gate.await()
                expected
            }

            // Two foreground callers hitting the same path concurrently must share 1 single-flight call.
            val d1 = async { DirectoryListingLoader.fetch(true, connId, "/videos", client) }
            started.await()
            val d2 = async { DirectoryListingLoader.fetch(true, connId, "/videos/", client) }
            gate.complete(Unit)
            assertEquals(expected, d1.await())
            assertEquals(expected, d2.await())
            assertEquals(1, calls.get())

            // Backing out mid-fetch must still finish silently and warm L1 + SQLite L2 cache.
            DirectoryListingCache.clearRemoteAndAwaitDisk(connId)
            val bgStarted = CompletableDeferred<Unit>()
            val bgGate = CompletableDeferred<Unit>()
            val watchedAtRelease = AtomicBoolean(true)
            val bgClient = StubListingClient(supportsBackgroundListingCache = true) { _, isWatched ->
                bgStarted.complete(Unit)
                bgGate.await()
                watchedAtRelease.set(isWatched())
                expected
            }

            val uiJob = launch {
                DirectoryListingLoader.fetch(true, connId, "/videos", bgClient)
            }
            bgStarted.await()
            uiJob.cancel()
            uiJob.join()

            bgGate.complete(Unit)
            DirectoryListingLoader.awaitAllInFlight()
            DirectoryListingCache.awaitPendingDiskOps()

            assertFalse("UI watcher count should drop to 0 after backout", watchedAtRelease.get())
            assertEquals(expected, DirectoryListingCache.get(true, connId, "/videos"))
            assertEquals(expected, fakeDisk[connId to "/videos"])
        } finally {
            DirectoryListingLoader.cancelForConnection(connId)
            DirectoryListingCache.attachPersistentStore(null)
            DirectoryListingCache.clearMemoryOnly()
        }
    }

    @Test
    fun directoryListingLoaderDiscardsStaleSnapshotAfterInvalidation() = runBlocking {
        val (fakeDisk, fakeStore) = newInMemoryPersistentStore()
        DirectoryListingCache.attachPersistentStore(fakeStore)
        val connId = 302L
        try {
            val staleItems = listOf(FileItem("deleted.txt", "/docs/deleted.txt", false, 50L, 100L, true))
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val freshSavedCalls = AtomicInteger(0)

            val client = StubListingClient(supportsBackgroundListingCache = true) { _, _ ->
                started.complete(Unit)
                gate.await()
                staleItems
            }

            val uiJob = launch {
                DirectoryListingLoader.fetch(
                    isRemote = true,
                    connectionId = connId,
                    path = "/docs",
                    client = client,
                    onFreshSaved = { freshSavedCalls.incrementAndGet() }
                )
            }
            started.await()
            uiJob.cancel()
            uiJob.join()

            // Simulate user deleting/renaming /docs while the old background fetch is still in flight.
            DirectoryListingCache.invalidatePathAndDescendants(true, connId, "/docs")
            DirectoryListingCache.awaitPendingDiskOps()

            gate.complete(Unit)
            DirectoryListingLoader.awaitAllInFlight()
            DirectoryListingCache.awaitPendingDiskOps()

            assertNull("Stale snapshot must not be written back into L1", DirectoryListingCache.get(true, connId, "/docs"))
            assertNull("Stale snapshot must not be written back into L2", fakeDisk[connId to "/docs"])
            assertEquals(0, freshSavedCalls.get())
        } finally {
            DirectoryListingLoader.cancelForConnection(connId)
            DirectoryListingCache.attachPersistentStore(null)
            DirectoryListingCache.clearMemoryOnly()
        }
    }

    @Test
    fun s3DetachedLargeDirectoryCompletesAndCachesWithoutPaginationCapWhileHonoringCancellation(): Unit = runBlocking {
        val (fakeDisk, fakeStore) = newInMemoryPersistentStore()
        DirectoryListingCache.attachPersistentStore(fakeStore)
        val connId = 303L
        try {
            assertEquals(Int.MAX_VALUE, S3StorageClient.BACKGROUND_LISTING_MAX_ITEMS)
            val rawNumbers = (1..6000).toList()

            // Default (unlimited) background pagination must complete all 6,000 items even after UI backs out.
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val hugeS3Client = StubListingClient(supportsBackgroundListingCache = true) { _, isWatched ->
                started.complete(Unit)
                gate.await()
                S3StorageClient.collectEntriesWithPaginationGuard(
                    source = rawNumbers,
                    isActive = { true },
                    isForegroundWatched = isWatched
                ) { n -> FileItem("file_$n.bin", "/big/file_$n.bin", false, n.toLong(), 1734000000000L + n, true) }
            }

            val uiJob = launch {
                DirectoryListingLoader.fetch(true, connId, "/big", hugeS3Client)
            }
            started.await()
            uiJob.cancel()
            uiJob.join()

            gate.complete(Unit)
            DirectoryListingLoader.awaitAllInFlight()
            DirectoryListingCache.awaitPendingDiskOps()

            assertEquals(6000, DirectoryListingCache.get(true, connId, "/big")?.size)
            assertEquals(6000, fakeDisk[connId to "/big"]?.size)

            // Coroutine cancellation (e.g. connection deleted/cleared) must still abort pagination immediately.
            var scannedBeforeCancel = 0
            assertThrows(CancellationException::class.java) {
                S3StorageClient.collectEntriesWithPaginationGuard(
                    source = rawNumbers,
                    isActive = { scannedBeforeCancel < 5 },
                    isForegroundWatched = { false }
                ) { n ->
                    scannedBeforeCancel++
                    FileItem("f$n.bin", "/big/f$n.bin", false, 1L, 1L, true)
                }
            }
            assertEquals(5, scannedBeforeCancel)

            // Explicit cap (if ever requested) still throws BackgroundPaginationLimitException without partial results.
            assertThrows(BackgroundPaginationLimitException::class.java) {
                S3StorageClient.collectEntriesWithPaginationGuard(
                    source = rawNumbers,
                    isActive = { true },
                    isForegroundWatched = { false },
                    maxBackgroundItems = 10
                ) { n -> FileItem("f$n.bin", "/big/f$n.bin", false, 1L, 1L, true) }
            }
        } finally {
            DirectoryListingLoader.cancelForConnection(connId)
            DirectoryListingCache.attachPersistentStore(null)
            DirectoryListingCache.clearMemoryOnly()
        }
    }

    @Test
    fun directoryListingCodecGzipCompressesLargeDirectoriesSafelyUnderSqliteLimit() {
        // Small directory (< 4 KB) stays plain JSON without gzip prefix.
        val smallItems = listOf(
            FileItem("readme.md", "/docs/readme.md", false, 128L, 1734000000000L, true)
        )
        val smallStored = DirectoryListingCodec.encodeForStorage(smallItems)
        assertFalse(smallStored.startsWith(DirectoryListingCodec.GZIP_PREFIX))
        assertEquals(smallItems, DirectoryListingCodec.decodeFromStorage(smallStored, isRemote = true))

        // Large 6,000-item directory compresses with "gz:" prefix well below SQLite's 1.5 MB safety cap.
        val largeItems = (1..6000).map { i ->
            FileItem(
                name = "DSC_20261214_${String.format("%05d", i)}_备份照片.jpg",
                path = "/minio-bucket/家庭相册/2026年备份/DSC_20261214_${String.format("%05d", i)}_备份照片.jpg",
                isDirectory = false,
                size = 3_500_000L + i,
                modifiedAt = 1734000000000L + i * 1000L,
                isRemote = true
            )
        }
        val rawBytes = DirectoryListingCodec.encode(largeItems).toByteArray(Charsets.UTF_8).size
        val stored = DirectoryListingCodec.encodeForStorage(largeItems)
        val storedBytes = stored.toByteArray(Charsets.UTF_8).size

        assertTrue("Large listing should use gz: compression", stored.startsWith(DirectoryListingCodec.GZIP_PREFIX))
        assertTrue(
            "Compressed payload ($storedBytes B) should shrink raw JSON ($rawBytes B) by at least 70%",
            storedBytes * 10 < rawBytes * 3
        )
        assertTrue(
            "Compressed 6,000-item payload ($storedBytes B) must stay well under SQLite 1.5 MB cap",
            storedBytes < RoomDirectoryCacheStore.MAX_SQLITE_PAYLOAD_BYTES
        )
        assertEquals(largeItems, DirectoryListingCodec.decodeFromStorage(stored, isRemote = true))

        // Legacy plain JSON rows still decode transparently, and corrupted gz rows return null.
        val legacyPlain = DirectoryListingCodec.encode(smallItems)
        assertEquals(smallItems, DirectoryListingCodec.decodeFromStorage(legacyPlain, isRemote = true))
        assertNull(DirectoryListingCodec.decodeFromStorage("gz:!!!not-valid-base64!!!", isRemote = true))
        assertNull(DirectoryListingCodec.decodeFromStorage("gz:YWJjZA==", isRemote = true))
    }

    @Test
    fun sftpLsEntrySelectorAbortsImmediatelyOnCancellationAndLoaderCancelsSftpForeground() = runBlocking {
        val collected = mutableListOf<FileItem>()
        val aborted = AtomicBoolean(false)
        val active = AtomicBoolean(true)

        // "." and ".." are skipped while active returns CONTINUE.
        assertEquals(
            ChannelSftp.LsEntrySelector.CONTINUE,
            SftpStorageClient.selectEntryOrAbort("/var/log", ".", true, 0L, 100, { active.get() }, aborted) {
                collected.add(it)
            }
        )
        assertEquals(
            ChannelSftp.LsEntrySelector.CONTINUE,
            SftpStorageClient.selectEntryOrAbort("/var/log", "syslog", false, 512L, 1700000000, { active.get() }, aborted) {
                collected.add(it)
            }
        )
        assertEquals(1, collected.size)
        assertEquals("/var/log/syslog", collected[0].path)
        assertFalse(aborted.get())

        // Once cancelled, selector immediately returns BREAK and flags aborted without adding more items.
        active.set(false)
        assertEquals(
            ChannelSftp.LsEntrySelector.BREAK,
            SftpStorageClient.selectEntryOrAbort("/var/log", "auth.log", false, 256L, 1700000001, { active.get() }, aborted) {
                collected.add(it)
            }
        )
        assertTrue(aborted.get())
        assertEquals(1, collected.size)

        // DirectoryListingLoader for SFTP (supportsBackgroundListingCache = false) cancels immediately on UI backout.
        val (fakeDisk, fakeStore) = newInMemoryPersistentStore()
        DirectoryListingCache.attachPersistentStore(fakeStore)
        val connId = 304L
        try {
            val started = CompletableDeferred<Unit>()
            val cancelledInsideClient = CompletableDeferred<Boolean>()
            val sftpClient = StubListingClient(supportsBackgroundListingCache = false) { _, _ ->
                started.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                    emptyList()
                } catch (ce: CancellationException) {
                    cancelledInsideClient.complete(true)
                    throw ce
                }
            }

            val uiJob = launch {
                DirectoryListingLoader.fetch(true, connId, "/var/log", sftpClient)
            }
            started.await()
            uiJob.cancel()
            uiJob.join()

            assertTrue("SFTP listing coroutine must be cancelled immediately when UI backs out", cancelledInsideClient.await())
            DirectoryListingCache.awaitPendingDiskOps()
            assertNull(DirectoryListingCache.get(true, connId, "/var/log"))
            assertNull(fakeDisk[connId to "/var/log"])
        } finally {
            DirectoryListingCache.attachPersistentStore(null)
            DirectoryListingCache.clearMemoryOnly()
        }
    }

    @Test
    fun mediaStreamCacheKeyStabilityAndPrefixMatching() {
        val k1 = MediaStreamCache.buildCacheKey(7L, "/movies/demo|cut.mp4", 2_147_483_648L, 1_730_000_000_000L)
        val k2 = MediaStreamCache.buildCacheKey(7L, "\\movies\\demo|cut.mp4/", 2_147_483_648L, 1_730_000_000_000L)
        assertEquals("Normalized paths should produce identical stable keys", k1, k2)

        val parsed = MediaStreamCache.parseCacheKey(k1)
        assertNotNull(parsed)
        assertEquals(7L, parsed!!.connectionId)
        assertEquals(2_147_483_648L, parsed.remoteSize)
        assertEquals(1_730_000_000_000L, parsed.remoteModifiedAt)
        assertEquals("/movies/demo|cut.mp4", parsed.normPath)

        val editedKey = MediaStreamCache.buildCacheKey(7L, "/movies/demo|cut.mp4", 2_147_483_648L, 1_730_000_001_000L)
        assertFalse("Remote mtime change must produce a fresh key", k1 == editedKey)

        assertTrue(MediaStreamCache.matchesPathOrDescendant("/movies/demo.mp4", "/movies/demo.mp4", isDirectory = false))
        assertFalse(MediaStreamCache.matchesPathOrDescendant("/movies/demo.mp4", "/movies", isDirectory = false))
        assertTrue(MediaStreamCache.matchesPathOrDescendant("/movies/demo.mp4", "/movies", isDirectory = true))
        assertFalse(MediaStreamCache.matchesPathOrDescendant("/movies2/demo.mp4", "/movies", isDirectory = true))
        assertTrue(MediaStreamCache.matchesPathOrDescendant("/movies/sub/a.mp4", "/", isDirectory = true))

        // Video and audio stream caches must use separate root directories & appropriate chunk sizes.
        assertFalse(
            MediaStreamCache.rootDirNameFor(com.cloudsync.backup.data.model.FileKind.VIDEO) ==
                MediaStreamCache.rootDirNameFor(com.cloudsync.backup.data.model.FileKind.AUDIO)
        )
        assertEquals(
            MediaStreamCache.VIDEO_FRAGMENT_SIZE_BYTES,
            MediaStreamCache.fragmentSizeFor(com.cloudsync.backup.data.model.FileKind.VIDEO)
        )
        assertEquals(
            MediaStreamCache.AUDIO_FRAGMENT_SIZE_BYTES,
            MediaStreamCache.fragmentSizeFor(com.cloudsync.backup.data.model.FileKind.AUDIO)
        )

        // SimpleCache places .v3.exo chunks inside numbered bucket subdirectories ("0".."9").
        // Cold-start disk scanning must traverse subdirectories so size & invalidation never miss them.
        val tempCacheDir = Files.createTempDirectory("simple_cache_layout_test").toFile()
        try {
            assertFalse(MediaStreamCache.hasPersistedChunkFiles(tempCacheDir))
            assertEquals(0L, MediaStreamCache.sumPersistedChunkBytes(tempCacheDir))

            val bucket3 = File(tempCacheDir, "3").apply { mkdirs() }
            val bucket7 = File(tempCacheDir, "7").apply { mkdirs() }
            File(tempCacheDir, "cached_content_index.exi").writeBytes(ByteArray(128))
            File(bucket3, "1.0.1700000000.v3.exo").writeBytes(ByteArray(1024))
            File(bucket7, "2.524288.1700000001.v3.exo").writeBytes(ByteArray(2048))

            assertTrue(MediaStreamCache.hasPersistedChunkFiles(tempCacheDir))
            assertEquals(3072L, MediaStreamCache.sumPersistedChunkBytes(tempCacheDir))
        } finally {
            tempCacheDir.deleteRecursively()
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun mutableLruCacheEvictorEvictsOldestAndSupportsDynamicShrink() {
        val evictor = MediaStreamCache.MutableLruCacheEvictor(initialMaxBytes = 10L)
        val removedOrder = mutableListOf<String>()
        lateinit var fakeCache: androidx.media3.datasource.cache.Cache
        fakeCache = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.datasource.cache.Cache::class.java.classLoader,
            arrayOf(androidx.media3.datasource.cache.Cache::class.java)
        ) { _, method, args ->
            if (method.name == "removeSpan" && args != null && args.isNotEmpty()) {
                val span = args[0] as androidx.media3.datasource.cache.CacheSpan
                removedOrder.add("${span.key}@${span.position}")
                evictor.onSpanRemoved(fakeCache, span)
            }
            null
        } as androidx.media3.datasource.cache.Cache

        val dummyFile = File("chunk.exo")
        val s1 = androidx.media3.datasource.cache.CacheSpan("k1", 0L, 4L, 100L, dummyFile)
        val s2 = androidx.media3.datasource.cache.CacheSpan("k2", 0L, 4L, 200L, dummyFile)
        val s3 = androidx.media3.datasource.cache.CacheSpan("k3", 0L, 4L, 300L, dummyFile)

        evictor.onSpanAdded(fakeCache, s1)
        evictor.onSpanAdded(fakeCache, s2)
        assertEquals(8L, evictor.trackedSizeBytes)
        assertTrue(removedOrder.isEmpty())

        // Adding s3 pushes total to 12 > 10, so oldest span s1 must be evicted.
        evictor.onSpanAdded(fakeCache, s3)
        assertEquals(8L, evictor.trackedSizeBytes)
        assertEquals(listOf("k1@0"), removedOrder)

        // Shrinking cap dynamically to 5 bytes evicts s2 next, keeping newest s3.
        evictor.enforceMaxBytes(fakeCache, targetMaxBytes = 5L, persistLimit = true)
        assertEquals(5L, evictor.maxBytes)
        assertEquals(4L, evictor.trackedSizeBytes)
        assertEquals(listOf("k1@0", "k2@0"), removedOrder)
    }
}

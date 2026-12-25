package com.cloudsync.backup.ui.viewer

import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.cloudsync.backup.R
import com.cloudsync.backup.data.archive.ArchiveEntryMeta
import com.cloudsync.backup.data.archive.ArchiveFormat
import com.cloudsync.backup.data.archive.ArchiveReader
import com.cloudsync.backup.data.archive.ArchiveSecurity
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.databinding.ActivityArchiveViewerBinding
import com.cloudsync.backup.transfer.StreamCopy
import com.cloudsync.backup.ui.browser.ArchiveOperationsHelper
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import com.cloudsync.backup.ui.browser.FileListAdapter
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.util.ViewerClientResolver
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ArchiveViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityArchiveViewerBinding
    private lateinit var adapter: FileListAdapter
    private var archiveReader: ArchiveReader? = null
    private var localArchiveFile: File? = null
    private var archiveName: String = "压缩包"
    private var archiveFormat: ArchiveFormat? = null
    private var archiveFileIsScratch: Boolean = false
    @Volatile
    private var activeDedicatedClient: StorageClient? = null

    private val extractedEntryTempFiles = java.util.Collections.synchronizedSet(mutableSetOf<File>())
    private var virtualPath: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityArchiveViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.recyclerEntries
        )

        val isRemote = intent.getBooleanExtra("isRemote", false)
        val connectionId = intent.getLongExtra("connectionId", -1L)
        val path = intent.getStringExtra("path") ?: ""
        archiveName = intent.getStringExtra("fileName") ?: "压缩包"
        val itemSize = intent.getLongExtra("itemSize", 0L)
        val itemModifiedAt = intent.getLongExtra("itemModifiedAt", 0L)
        virtualPath = savedInstanceState?.getString("virtualPath") ?: ""

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.title = archiveName
        binding.toolbar.setNavigationOnClickListener { goUpOrFinish() }
        onBackPressedDispatcher.addCallback { goUpOrFinish() }

        adapter = FileListAdapter(
            onClick = { item -> onEntryClick(item) },
            onLongClick = { }
        )
        binding.recyclerEntries.layoutManager = LinearLayoutManager(this)
        binding.recyclerEntries.adapter = adapter
        binding.recyclerEntries.itemAnimator = null

        val format = ArchiveFormat.detect(archiveName)
        archiveFormat = format
        if (format == null) {
            Toast.makeText(this, "暂不支持预览这种压缩格式", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        openArchive(isRemote, connectionId, path, itemSize, itemModifiedAt, format)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("virtualPath", virtualPath)
    }

    private fun openArchive(
        isRemote: Boolean,
        connectionId: Long,
        path: String,
        itemSize: Long,
        itemModifiedAt: Long,
        format: ArchiveFormat
    ) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            var dedicatedClient: StorageClient? = null
            try {
                val resolvedFile = withContext(Dispatchers.IO) {
                    if (!isRemote) {
                        File(path)
                    } else {
                        val item = FileItem(archiveName, path, false, itemSize, itemModifiedAt, true)
                        RemoteFileCacheManager.getExistingCachedFile(this@ArchiveViewerActivity, connectionId, item)
                            ?: run {
                                val c = ViewerClientResolver.createDedicated(this@ArchiveViewerActivity, true, connectionId)
                                dedicatedClient = c
                                activeDedicatedClient = c
                                var lastPct = -1
                                val result = RemoteFileCacheManager.getOrDownloadFile(
                                    context = this@ArchiveViewerActivity,
                                    connectionId = connectionId,
                                    item = item,
                                    client = c
                                ) { read, total ->
                                    val pct = if (total > 0L) ((read * 100L) / total).toInt().coerceIn(0, 100) else -1
                                    if (pct >= 0 && pct != lastPct) {
                                        lastPct = pct
                                        runOnUiThread {
                                            if (!isFinishing && !isDestroyed) binding.toolbar.subtitle = "下载中 $pct%"
                                        }
                                    }
                                }
                                archiveFileIsScratch = !result.isPersistentCache
                                result.file
                            }
                    }
                }
                binding.toolbar.subtitle = null
                localArchiveFile = resolvedFile
                archiveReader = withContext(Dispatchers.IO) { ArchiveReader.open(resolvedFile, format) }
                refreshList()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: SftpUntrustedHostException) {
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@ArchiveViewerActivity,
                    err = e,
                    connectionId = connectionId,
                    onTrusted = { openArchive(isRemote, connectionId, path, itemSize, itemModifiedAt, format) },
                    onRejected = { finish() }
                )
            } catch (e: Exception) {
                Toast.makeText(this@ArchiveViewerActivity, "打开失败：${e.message}", Toast.LENGTH_SHORT).show()
                finish()
            } finally {
                val toClose = dedicatedClient
                if (activeDedicatedClient === toClose) activeDedicatedClient = null
                if (toClose != null) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { toClose.close() } }
                }
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun goUpOrFinish() {
        if (virtualPath.isEmpty()) {
            finish()
            return
        }
        val trimmed = virtualPath.trimEnd('/')
        val lastSlash = trimmed.lastIndexOf('/')
        virtualPath = if (lastSlash >= 0) trimmed.substring(0, lastSlash + 1) else ""
        refreshList()
    }

    private fun onEntryClick(item: FileItem) {
        if (item.isDirectory) {
            virtualPath = item.path
            refreshList()
            return
        }
        when (item.kind) {
            FileKind.IMAGE, FileKind.VIDEO, FileKind.AUDIO, FileKind.TEXT, FileKind.PDF -> previewEntry(item)
            else -> confirmExtractOne(item)
        }
    }

    private fun previewEntry(item: FileItem) {
        val reader = archiveReader ?: return
        val viewerClass = when (item.kind) {
            FileKind.IMAGE -> ImageViewerActivity::class.java
            FileKind.VIDEO -> VideoPlayerActivity::class.java
            FileKind.AUDIO -> AudioPlayerActivity::class.java
            FileKind.TEXT -> TextEditorActivity::class.java
            FileKind.PDF -> PdfViewerActivity::class.java
            else -> null
        } ?: run { confirmExtractOne(item); return }

        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val tempFile = withContext(Dispatchers.IO) {
                    val safeName = ArchiveSecurity.sanitizeFileName(item.name)
                    val f = File(cacheDir, "archive_entry_${System.nanoTime()}_$safeName")
                    reader.openEntryStream(item.path).use { input ->
                        f.outputStream().use { out -> StreamCopy.copy(input, out) }
                    }
                    extractedEntryTempFiles.add(f)
                    f
                }
                val intent = Intent(this@ArchiveViewerActivity, viewerClass)
                intent.putExtra("isRemote", false)
                intent.putExtra("connectionId", -1L)
                intent.putExtra("path", tempFile.absolutePath)
                intent.putExtra("fileName", item.name)
                if (viewerClass == TextEditorActivity::class.java) {
                    intent.putExtra("readOnly", true)
                }
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this@ArchiveViewerActivity, "预览失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun refreshList() {
        val reader = archiveReader ?: return
        val entries = reader.listEntries()
        val dirs = sortedSetOf<String>()
        val files = mutableListOf<FileItem>()
        val seenFiles = HashSet<String>()
        for (entry in entries) {
            val name = ArchiveReader.normalizeEntryPath(entry.path, entry.isDirectory)
            if (name.isEmpty()) continue
            if (virtualPath.isNotEmpty() && !name.startsWith(virtualPath)) continue
            val rel = name.removePrefix(virtualPath)
            if (rel.isEmpty()) continue
            val slashIdx = rel.indexOf('/')
            if (slashIdx >= 0) {
                val dirName = rel.substring(0, slashIdx)
                if (dirName.isNotEmpty()) dirs.add(dirName)
            } else if (!entry.isDirectory && seenFiles.add(rel)) {
                files.add(
                    FileItem(
                        name = rel,
                        path = entry.path,
                        isDirectory = false,
                        size = entry.size.coerceAtLeast(0),
                        modifiedAt = 0L,
                        isRemote = true
                    )
                )
            }
        }
        val dirItems = dirs.map { name ->
            FileItem(name = name, path = "$virtualPath$name/", isDirectory = true, size = 0, modifiedAt = 0, isRemote = true)
        }
        val finalList = dirItems + files.sortedBy { it.name.lowercase() }
        adapter.submitList(finalList)
        binding.emptyState.visibility = if (finalList.isEmpty()) View.VISIBLE else View.GONE
        binding.toolbar.subtitle = if (virtualPath.isEmpty()) null else "/" + virtualPath.trimEnd('/')
    }

    private fun confirmExtractOne(item: FileItem) {
        val destRoot = extractionDestRoot() ?: return
        val safePreviewPath = runCatching {
            ArchiveSecurity.resolveSafeTarget(destRoot, item.path).absolutePath
        }.getOrElse {
            Toast.makeText(this, it.message ?: "不安全的路径", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("解压文件")
            .setMessage("将 \"${item.name}\" 解压到：\n$safePreviewPath")
            .setPositiveButton("解压") { _, _ -> extractEntries(setOf(item.path), destRoot) }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.archive_viewer_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_extract_all) confirmExtractAll()
        return true
    }

    private fun confirmExtractAll() {
        val destRoot = extractionDestRoot() ?: return
        if (destRoot.exists() && destRoot.isDirectory && (destRoot.list()?.isNotEmpty() == true)) {
            val uniqueDir = ArchiveOperationsHelper.nextUniqueExtractDir(destRoot)
            MaterialAlertDialogBuilder(this)
                .setTitle("目标文件夹已存在")
                .setMessage("目录「${destRoot.name}」已存在且非空，请选择解压方式：")
                .setPositiveButton("解压到 ${uniqueDir.name}") { _, _ ->
                    extractEntries(filterSet = null, destRoot = uniqueDir)
                }
                .setNeutralButton("合并并覆盖") { _, _ ->
                    extractEntries(filterSet = null, destRoot = destRoot)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("全部解压")
            .setMessage("将整个压缩包解压到：\n${destRoot.absolutePath}")
            .setPositiveButton("解压") { _, _ ->
                extractEntries(filterSet = null, destRoot = destRoot)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun extractionDestRoot(): File? {
        val src = localArchiveFile ?: return null
        val rawBase = archiveFormat?.stripExtension(archiveName) ?: archiveName.substringBeforeLast('.', archiveName)
        val baseName = ArchiveSecurity.sanitizeFileName(rawBase)
        val isRemote = intent.getBooleanExtra("isRemote", false)
        var candidate = if (isRemote) {
            File(Environment.getExternalStorageDirectory(), "Download/$baseName")
        } else {
            File(src.parentFile, baseName)
        }
        var suffix = 2
        while (candidate.exists() && !candidate.isDirectory) {
            candidate = File(candidate.parentFile, "${baseName}_$suffix")
            suffix++
        }
        return candidate
    }

    private fun extractEntries(filterSet: Set<String>?, destRoot: File) {
        val reader = archiveReader ?: return
        var extractJob: Job? = null
        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle("正在解压…")
            .setMessage("准备中…")
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> extractJob?.cancel() }
            .create()
        progressDialog.show()

        extractJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (!destRoot.exists() && !destRoot.mkdirs() && !destRoot.isDirectory) {
                        throw java.io.IOException("无法创建解压目标目录：${destRoot.absolutePath}")
                    }
                    var count = 0
                    reader.streamEntries(filterPaths = filterSet) { meta, stream ->
                        coroutineContext.ensureActive()
                        val target = ArchiveSecurity.resolveSafeTarget(destRoot, meta.path)
                        if (meta.isDirectory || stream == null) {
                            target.mkdirs()
                        } else {
                            count++
                            val c = count
                            val name = target.name
                            runOnUiThread {
                                if (progressDialog.isShowing) {
                                    progressDialog.setMessage("已解压 $c 项：$name")
                                }
                            }
                            target.parentFile?.mkdirs()
                            target.outputStream().use { out -> StreamCopy.copy(stream, out) }
                        }
                    }
                }
                destRoot.parentFile?.absolutePath?.let { parentPath ->
                    DirectoryListingCache.invalidatePathAndDescendants(false, -1L, parentPath)
                }
                Toast.makeText(this@ArchiveViewerActivity, "已解压到：${destRoot.absolutePath}", Toast.LENGTH_LONG).show()
            } catch (_: CancellationException) {
                destRoot.parentFile?.absolutePath?.let { parentPath ->
                    DirectoryListingCache.invalidatePathAndDescendants(false, -1L, parentPath)
                }
                Toast.makeText(this@ArchiveViewerActivity, "已取消解压", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this@ArchiveViewerActivity, "解压失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                if (progressDialog.isShowing) runCatching { progressDialog.dismiss() }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val toClose = activeDedicatedClient
        activeDedicatedClient = null
        if (toClose != null) {
            CoroutineScope(Dispatchers.IO).launch { runCatching { toClose.close() } }
        }
        try { archiveReader?.close() } catch (_: Exception) {}
        if (!isChangingConfigurations) {
            if (archiveFileIsScratch) localArchiveFile?.let { runCatching { it.delete() } }
            extractedEntryTempFiles.forEach { runCatching { it.delete() } }
            extractedEntryTempFiles.clear()
        }
    }
}

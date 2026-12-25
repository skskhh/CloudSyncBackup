package com.cloudsync.backup.ui.remote

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cloudsync.backup.backup.BackupScheduler
import com.cloudsync.backup.data.cache.CachePolicy
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.data.storage.SftpHostTrustStore
import com.cloudsync.backup.data.storage.StorageClientCache
import com.cloudsync.backup.databinding.ActivityRemoteStorageListBinding
import com.cloudsync.backup.databinding.BottomSheetCachePolicyBinding
import com.cloudsync.backup.ui.browser.BrowsingSessionState
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import com.cloudsync.backup.ui.browser.FileBrowserActivity
import com.cloudsync.backup.ui.browser.FolderSortPrefs
import com.cloudsync.backup.ui.common.PasteProgressHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.ui.home.StorageSource
import com.cloudsync.backup.ui.home.StorageSourceAdapter
import com.cloudsync.backup.util.FileUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Dedicated screen listing all configured S3 / WebDAV / SFTP remote connections,
 * accessible from the consolidated "远程存储" card on the Home screen.
 */
class RemoteStorageListActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRemoteStorageListBinding
    private lateinit var adapter: StorageSourceAdapter
    private val pasteProgressHelper by lazy { PasteProgressHelper(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteStorageListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.fabAddRemote
        )

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.title = "远程存储"
        binding.toolbar.subtitle = "S3 / MinIO · WebDAV · SFTP"
        binding.toolbar.setNavigationOnClickListener { finish() }

        adapter = StorageSourceAdapter(
            onClick = { source ->
                if (source is StorageSource.Remote) {
                    FileBrowserActivity.startRemote(this, source.entity.id, source.entity.rootPath)
                }
            },
            onMore = { source, anchor -> showSourceMenu(source, anchor) }
        )
        adapter.items = emptyList()

        binding.recyclerRemotes.layoutManager = LinearLayoutManager(this)
        binding.recyclerRemotes.adapter = adapter
        binding.recyclerRemotes.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 10 && binding.fabAddRemote.isExtended) binding.fabAddRemote.shrink()
                else if (dy < -10 && !binding.fabAddRemote.isExtended) binding.fabAddRemote.extend()
            }
        })

        binding.fabAddRemote.setOnClickListener {
            startActivity(Intent(this, AddRemoteActivity::class.java))
        }

        AppDatabase.get(this).remoteConnectionDao().observeAll().observe(this) { list ->
            adapter.items = list.map { StorageSource.Remote(it) }
            binding.emptyState.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            binding.recyclerRemotes.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            binding.toolbar.subtitle = if (list.isEmpty()) {
                "S3 / MinIO · WebDAV · SFTP"
            } else {
                "共 ${list.size} 个远程连接"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        pasteProgressHelper.checkAndShow()
    }

    private fun showSourceMenu(source: StorageSource, anchor: View) {
        if (source !is StorageSource.Remote) return
        val popup = PopupMenu(this, anchor)
        popup.menu.add("编辑连接")
        popup.menu.add("缓存策略")
        popup.menu.add("删除连接")
        popup.setOnMenuItemClickListener { item ->
            when (item.title) {
                "编辑连接" -> {
                    val i = Intent(this, AddRemoteActivity::class.java)
                    i.putExtra("connectionId", source.entity.id)
                    startActivity(i)
                }
                "缓存策略" -> showCachePolicySheet(source.entity)
                "删除连接" -> confirmDelete(source)
            }
            true
        }
        popup.show()
    }

    private fun showCachePolicySheet(connection: RemoteConnectionEntity) {
        val sheet = BottomSheetDialog(this)
        val b = BottomSheetCachePolicyBinding.inflate(layoutInflater)
        sheet.setContentView(b.root)

        b.txtSheetTitle.text = "缓存策略 · ${connection.displayName}"
        b.switchCacheEnabled.isChecked = connection.cacheEnabled
        b.switchThumbnails.isChecked = connection.cacheThumbnails
        b.editMaxSizeMb.setText(connection.cacheMaxSizeMb.toString())

        val currentKinds = connection.cachedKinds.split(",")
            .mapNotNull { runCatching { FileKind.valueOf(it.trim()) }.getOrNull() }
            .toSet()

        val kindChips = CachePolicy.CACHEABLE_KINDS.associateWith { kind ->
            Chip(this).apply {
                text = kindLabelText(kind)
                isCheckable = true
                isChecked = kind in currentKinds
            }.also { b.chipGroupKinds.addView(it) }
        }

        val presets = listOf(100, 200, 500, 1024)
        for (mb in presets) {
            Chip(this).apply {
                text = if (mb >= 1024) "1 GB" else "$mb MB"
                isCheckable = true
                isChecked = connection.cacheMaxSizeMb == mb
                setOnClickListener { b.editMaxSizeMb.setText(mb.toString()) }
            }.also { b.chipGroupSizePresets.addView(it) }
        }

        fun syncEnabledState(enabled: Boolean) {
            kindChips.values.forEach { it.isEnabled = enabled }
            b.switchThumbnails.isEnabled = enabled
            b.editMaxSizeMb.isEnabled = enabled
            for (i in 0 until b.chipGroupSizePresets.childCount) {
                b.chipGroupSizePresets.getChildAt(i).isEnabled = enabled
            }
        }
        syncEnabledState(b.switchCacheEnabled.isChecked)
        b.switchCacheEnabled.setOnCheckedChangeListener { _, checked -> syncEnabledState(checked) }

        lifecycleScope.launch {
            val bytes = RemoteFileCacheManager.currentSizeBytes(this@RemoteStorageListActivity, connection.id)
            val dirCount = RemoteFileCacheManager.cachedDirectoryCount(this@RemoteStorageListActivity, connection.id)
            val dirSuffix = if (dirCount > 0) "，含 $dirCount 个目录列表" else ""
            b.txtCacheUsage.text = "当前已占用：${FileUtils.formatSize(bytes)}（含缩略图$dirSuffix）"
        }

        b.btnClearCacheNow.setOnClickListener {
            lifecycleScope.launch {
                val bytes = RemoteFileCacheManager.currentSizeBytes(this@RemoteStorageListActivity, connection.id)
                val dirCount = RemoteFileCacheManager.cachedDirectoryCount(this@RemoteStorageListActivity, connection.id)
                if (bytes == 0L && dirCount == 0) {
                    Toast.makeText(this@RemoteStorageListActivity, "当前没有可清理的缓存", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val detail = if (dirCount > 0) {
                    "${FileUtils.formatSize(bytes)}，含 $dirCount 个目录列表"
                } else {
                    FileUtils.formatSize(bytes)
                }
                MaterialAlertDialogBuilder(this@RemoteStorageListActivity)
                    .setTitle("清理缓存")
                    .setMessage("确定清理「${connection.displayName}」的全部本地缓存（$detail）吗？")
                    .setPositiveButton("立即清理") { _, _ ->
                        lifecycleScope.launch {
                            RemoteFileCacheManager.clearForConnection(this@RemoteStorageListActivity, connection.id)
                            b.txtCacheUsage.text = "当前已占用：0 B（含缩略图）"
                            Toast.makeText(
                                this@RemoteStorageListActivity,
                                "已清理缓存（$detail）",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        b.btnSheetCancel.setOnClickListener { sheet.dismiss() }
        b.btnSheetSave.setOnClickListener {
            val selectedKinds = kindChips.filterValues { it.isChecked }.keys
            val maxSize = b.editMaxSizeMb.text?.toString()?.toIntOrNull()?.coerceAtLeast(1) ?: connection.cacheMaxSizeMb
            val updated = connection.copy(
                cacheEnabled = b.switchCacheEnabled.isChecked,
                cachedKinds = CachePolicy.toCachedKindsString(selectedKinds),
                cacheMaxSizeMb = maxSize,
                cacheWifiOnly = false,
                cacheThumbnails = b.switchThumbnails.isChecked
            )
            val cacheableBefore = if (connection.cacheEnabled) currentKinds else emptySet()
            val cacheableAfter = if (updated.cacheEnabled) selectedKinds else emptySet()
            val kindsToClear = cacheableBefore - cacheableAfter

            val thumbsBefore = connection.cacheEnabled && connection.cacheThumbnails
            val thumbsAfter = updated.cacheEnabled && updated.cacheThumbnails
            val clearThumbs = thumbsBefore && !thumbsAfter

            if (kindsToClear.isEmpty() && !clearThumbs) {
                lifecycleScope.launch {
                    AppDatabase.get(this@RemoteStorageListActivity).remoteConnectionDao().update(updated)
                    if (updated.cacheEnabled) {
                        RemoteFileCacheManager.enforceCap(this@RemoteStorageListActivity, connection.id, updated.cacheMaxSizeMb)
                    }
                    Toast.makeText(this@RemoteStorageListActivity, "缓存策略已保存", Toast.LENGTH_SHORT).show()
                    sheet.dismiss()
                }
                return@setOnClickListener
            }

            lifecycleScope.launch {
                val freedFileBytes = RemoteFileCacheManager.sizeForConnectionAndKinds(
                    this@RemoteStorageListActivity, connection.id, kindsToClear
                )
                val freedThumbBytes = if (clearThumbs) {
                    RemoteFileCacheManager.thumbnailSizeBytes(this@RemoteStorageListActivity, connection.id)
                } else 0L
                val freedLabel = FileUtils.formatSize(freedFileBytes + freedThumbBytes)
                val clearedNames = (kindsToClear.map { kindLabelText(it) } +
                    (if (clearThumbs) listOf("缩略图") else emptyList())).joinToString("、")
                MaterialAlertDialogBuilder(this@RemoteStorageListActivity)
                    .setTitle("确认清理停用项缓存")
                    .setMessage("保存后将停用 $clearedNames 的缓存，并释放 $freedLabel 本地空间。确定继续吗？")
                    .setPositiveButton("确定保存") { _, _ ->
                        lifecycleScope.launch {
                            AppDatabase.get(this@RemoteStorageListActivity).remoteConnectionDao().update(updated)
                            RemoteFileCacheManager.clearForConnectionAndKinds(
                                this@RemoteStorageListActivity, connection.id, kindsToClear
                            )
                            if (clearThumbs) {
                                RemoteFileCacheManager.clearThumbnailsForConnection(
                                    this@RemoteStorageListActivity, connection.id
                                )
                            }
                            if (updated.cacheEnabled) {
                                RemoteFileCacheManager.enforceCap(
                                    this@RemoteStorageListActivity, connection.id, updated.cacheMaxSizeMb
                                )
                            }
                            Toast.makeText(
                                this@RemoteStorageListActivity,
                                "策略已更新，已清理 $freedLabel 缓存",
                                Toast.LENGTH_SHORT
                            ).show()
                            sheet.dismiss()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        sheet.show()
    }

    private fun kindLabelText(kind: FileKind): String = when (kind) {
        FileKind.IMAGE -> "图片"
        FileKind.VIDEO -> "视频"
        FileKind.AUDIO -> "音频"
        FileKind.TEXT -> "文本"
        FileKind.PDF -> "PDF"
        FileKind.ARCHIVE -> "压缩包"
        else -> kind.name
    }

    private fun confirmDelete(source: StorageSource.Remote) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除连接")
            .setMessage("确定要删除「${source.entity.displayName}」吗？关联的备份计划将自动停用调度，且对应的首页快捷文件夹会一并移除。")
            .setPositiveButton("删除") { _, _ ->
                val appCtx = applicationContext
                lifecycleScope.launch(Dispatchers.IO) {
                    val db = AppDatabase.get(appCtx)
                    for (task in db.backupTaskDao().getByRemoteConnection(source.entity.id)) {
                        BackupScheduler.cancelTask(appCtx, task.id)
                        if (task.enabled) {
                            db.backupTaskDao().update(task.copy(enabled = false))
                        }
                    }
                    db.pinnedFolderDao().deleteByConnection(source.entity.id)
                    db.remoteConnectionDao().delete(source.entity)
                    StorageClientCache.invalidateRemote(source.entity.id)
                    DirectoryListingCache.clearRemoteAndAwaitDisk(source.entity.id)
                    BrowsingSessionState.clearRemote(source.entity.id)
                    FolderSortPrefs.clearRemote(appCtx, source.entity.id)
                    if (source.entity.type == RemoteType.SFTP && source.entity.host.isNotBlank()) {
                        val stillUsedByAnother = db.remoteConnectionDao().getAllRaw().any { other ->
                            other.id != source.entity.id &&
                                other.type == RemoteType.SFTP &&
                                other.host.trim().equals(source.entity.host.trim(), ignoreCase = true) &&
                                other.port == source.entity.port
                        }
                        if (!stillUsedByAnother) {
                            SftpHostTrustStore.clearHost(source.entity.host, source.entity.port)
                        }
                    }
                    RemoteFileCacheManager.clearForConnection(appCtx, source.entity.id)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}

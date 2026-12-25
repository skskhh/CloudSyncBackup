package com.cloudsync.backup.ui.browser

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.databinding.DialogPropertiesBinding
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.util.FileUtils
import com.cloudsync.backup.util.ViewerClientResolver
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PropertiesActivity : AppCompatActivity() {
    private var propDialog: androidx.appcompat.app.AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra("name") ?: ""
        val path = intent.getStringExtra("path") ?: ""
        val size = intent.getLongExtra("size", 0L)
        val modifiedAt = intent.getLongExtra("modifiedAt", 0L)
        val isDirectory = intent.getBooleanExtra("isDirectory", false)
        val isRemote = intent.getBooleanExtra("isRemote", false)
        val connectionId = intent.getLongExtra("connectionId", -1L)

        val binding = DialogPropertiesBinding.inflate(layoutInflater)
        binding.txtPropName.text = name
        binding.txtPropPath.text = path
        binding.txtPropDate.text = FileUtils.formatDate(modifiedAt)
        binding.txtPropType.text = "${if (isDirectory) "文件夹" else "文件"} · ${if (isRemote) "云端" else "本地"}"
        binding.txtPropSize.text = if (isDirectory) "正在计算目录大小…" else FileUtils.formatSize(size)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("文件属性")
            .setView(binding.root)
            .setPositiveButton("关闭") { _, _ -> finish() }
            .setOnDismissListener { if (!isChangingConfigurations) finish() }
            .create()
        propDialog = dialog
        dialog.show()

        if (isDirectory) {
            computeDirSize(binding, isRemote, connectionId, path)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        propDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }
        propDialog = null
    }

    private fun computeDirSize(
        binding: DialogPropertiesBinding,
        isRemote: Boolean,
        connectionId: Long,
        path: String
    ) {
        lifecycleScope.launch {
            try {
                val client = withContext(Dispatchers.IO) {
                    ViewerClientResolver.resolveShared(this@PropertiesActivity, isRemote, connectionId)
                }
                val stats = withContext(Dispatchers.IO) { folderStats(client, path) }
                binding.txtPropSize.text =
                    "${FileUtils.formatSize(stats.totalBytes)}（含 ${stats.fileCount} 个文件，${stats.folderCount} 个文件夹）"
            } catch (e: SftpUntrustedHostException) {
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@PropertiesActivity,
                    err = e,
                    connectionId = connectionId,
                    onTrusted = { computeDirSize(binding, isRemote, connectionId, path) },
                    onRejected = { binding.txtPropSize.text = "已取消主机指纹验证" }
                )
            } catch (e: Exception) {
                binding.txtPropSize.text = "计算失败（${e.message ?: "未知错误"}）"
            }
        }
    }

    private data class FolderStats(val totalBytes: Long, val fileCount: Int, val folderCount: Int)

    private suspend fun folderStats(client: StorageClient, path: String): FolderStats {
        currentCoroutineContext().ensureActive()
        var totalBytes = 0L
        var fileCount = 0
        var folderCount = 0
        for (child in client.list(path)) {
            if (child.isDirectory) {
                folderCount++
                val nested = folderStats(client, child.path)
                totalBytes += nested.totalBytes
                fileCount += nested.fileCount
                folderCount += nested.folderCount
            } else {
                fileCount++
                totalBytes += child.size
            }
        }
        return FolderStats(totalBytes, fileCount, folderCount)
    }
}

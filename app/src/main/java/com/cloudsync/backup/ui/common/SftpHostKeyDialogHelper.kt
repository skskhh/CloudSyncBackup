package com.cloudsync.backup.ui.common

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.storage.SftpHostTrustStore
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClientCache
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interactive confirmation dialog for SFTP Trust-On-First-Use (TOFU) and host-key change alerts.
 */
object SftpHostKeyDialogHelper {

    fun showTrustPrompt(
        activity: AppCompatActivity,
        err: SftpUntrustedHostException,
        connectionId: Long = -1L,
        onTrusted: (fingerprint: String) -> Unit,
        onRejected: () -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val isChanged = err.previousFingerprint != null
        val title = if (isChanged) {
            "警告：SFTP 主机指纹已变更"
        } else {
            "确认 SFTP 服务器主机指纹"
        }
        val message = if (isChanged) {
            buildString {
                append("服务器 ${err.host}:${err.port} 返回的主机公钥指纹与之前信任的记录不一致！\n\n")
                append("这可能是服务器重装或更换了密钥，也可能存在中间人攻击风险。\n\n")
                append("原信任指纹：\n${err.previousFingerprint}\n\n")
                append("当前新指纹（${err.keyType}）：\n${err.fingerprint}\n\n")
                append("确认新的服务器身份无误后再继续连接。")
            }
        } else {
            buildString {
                append("首次连接该 SFTP 服务器，请确认其主机公钥指纹：\n\n")
                append("主机：${err.host}:${err.port}\n")
                append("算法：${err.keyType}\n")
                append("指纹：${err.fingerprint}\n\n")
                append("点击「信任并继续」后将记住此指纹，后续连接自动校验。")
            }
        }
        val positiveLabel = if (isChanged) "更新信任并连接" else "信任并继续"

        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(positiveLabel) { _, _ ->
                SftpHostTrustStore.trustHost(err.host, err.port, err.fingerprint)
                if (connectionId >= 0) {
                    activity.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            AppDatabase.get(activity).remoteConnectionDao()
                                .updateSftpHostKey(connectionId, err.fingerprint)
                        }
                        StorageClientCache.invalidateRemote(connectionId)
                        onTrusted(err.fingerprint)
                    }
                } else {
                    onTrusted(err.fingerprint)
                }
            }
            .setNegativeButton("取消连接") { _, _ -> onRejected() }
            .show()
    }
}

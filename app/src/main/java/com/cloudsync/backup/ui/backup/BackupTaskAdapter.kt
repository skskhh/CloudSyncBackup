package com.cloudsync.backup.ui.backup

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.BackupTaskEntity
import com.cloudsync.backup.data.model.BackupDirection
import com.cloudsync.backup.databinding.ItemBackupTaskBinding
import java.util.Locale

class BackupTaskAdapter(
    private val onMore: (BackupTaskEntity, View) -> Unit,
    private val onRunNow: (BackupTaskEntity) -> Unit,
    private val onStopNow: (BackupTaskEntity) -> Unit,
    private val onToggleEnabled: (BackupTaskEntity, Boolean) -> Unit,
    private val remoteNameResolver: (Long) -> String
) : RecyclerView.Adapter<BackupTaskAdapter.VH>() {

    var items: List<BackupTaskEntity> = emptyList()
        set(value) { field = value; notifyDataSetChanged() }

    var runningIds: Set<Long> = emptySet()
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    inner class VH(val binding: ItemBackupTaskBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        return VH(ItemBackupTaskBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val task = items[position]
        val b = holder.binding
        val ctx = holder.itemView.context

        b.txtTaskName.text = task.name

        val isMirror = task.direction == BackupDirection.SYNC_LOCAL_TO_REMOTE ||
            task.direction == BackupDirection.SYNC_REMOTE_TO_LOCAL
        if (isMirror) {
            b.txtModeBadge.text = "镜像同步"
            b.txtModeBadge.setBackgroundResource(R.drawable.bg_badge_warning)
            b.txtModeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.warning))
        } else {
            b.txtModeBadge.text = "增量复制"
            b.txtModeBadge.setBackgroundResource(R.drawable.bg_badge_capsule)
            b.txtModeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.primary))
        }

        b.txtDirectionHint.text = when (task.direction) {
            BackupDirection.SYNC_LOCAL_TO_REMOTE -> "本地  →  云端（单向镜像，清理云端多余文件）"
            BackupDirection.SYNC_REMOTE_TO_LOCAL -> "云端  →  本地（单向镜像，清理本地多余文件）"
            BackupDirection.COPY_LOCAL_TO_REMOTE -> "本地  →  云端（仅上传新增与修改文件）"
            BackupDirection.COPY_REMOTE_TO_LOCAL -> "云端  →  本地（仅下载新增与修改文件）"
        }

        b.txtLocalEndpoint.text = "本地：${task.localPath}"
        b.txtRemoteEndpoint.text = "云端：${remoteNameResolver(task.remoteConnectionId)}:${task.remotePath}"

        val weekdayNames = mapOf(1 to "日", 2 to "一", 3 to "二", 4 to "三", 5 to "四", 6 to "五", 7 to "六")
        val daysStr = if (task.weekdays.size >= 7) {
            "每天"
        } else {
            "每周" + task.weekdays.sorted().joinToString("、") { weekdayNames[it] ?: "" }
        }
        val timeStr = String.format(Locale.getDefault(), "%02d:%02d", task.hour, task.minute)
        val netStr = if (task.wifiOnly) "仅 Wi-Fi" else "任意网络"
        b.txtTaskSchedule.text = "$daysStr $timeStr · $netStr"

        b.switchEnabled.setOnCheckedChangeListener(null)
        b.switchEnabled.isChecked = task.enabled
        b.root.alpha = if (task.enabled) 1.0f else 0.78f
        b.switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != task.enabled) {
                onToggleEnabled(task, isChecked)
            }
        }

        val isRunning = task.id in runningIds
        if (isRunning) {
            b.btnRunNow.text = "停止同步"
            b.btnRunNow.setBackgroundResource(R.drawable.bg_button_outline_danger)
            b.btnRunNow.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
            b.btnRunNow.setOnClickListener { onStopNow(task) }
        } else {
            b.btnRunNow.text = "立即同步"
            b.btnRunNow.setBackgroundResource(R.drawable.bg_pill_active)
            b.btnRunNow.setTextColor(ContextCompat.getColor(ctx, R.color.primary))
            b.btnRunNow.setOnClickListener { onRunNow(task) }
        }

        b.btnMore.setOnClickListener { onMore(task, it) }
        b.root.setOnClickListener { onMore(task, b.btnMore) }
    }

    override fun getItemCount() = items.size
}

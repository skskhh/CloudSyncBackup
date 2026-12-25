package com.cloudsync.backup.ui.backup

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.BackupLogEntity
import com.cloudsync.backup.databinding.ItemBackupLogBinding
import com.cloudsync.backup.util.FileUtils

class BackupLogAdapter : RecyclerView.Adapter<BackupLogAdapter.VH>() {
    var items: List<BackupLogEntity> = emptyList()
        set(value) { field = value; notifyDataSetChanged() }

    inner class VH(val binding: ItemBackupLogBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemBackupLogBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val log = items[position]
        val b = holder.binding
        val ctx = holder.itemView.context

        b.txtLogTitle.text = log.taskName
        b.txtLogTime.text = FileUtils.formatDate(log.ranAt)

        if (log.success) {
            b.txtLogStatus.text = "成功"
            b.txtLogStatus.setBackgroundResource(R.drawable.bg_badge_success)
            b.txtLogStatus.setTextColor(ContextCompat.getColor(ctx, R.color.success))
        } else {
            b.txtLogStatus.text = "失败"
            b.txtLogStatus.setBackgroundResource(R.drawable.bg_badge_danger)
            b.txtLogStatus.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
        }

        val suffix = if (log.success && !log.message.contains("个文件")) {
            "（共 ${log.filesTransferred} 个文件）"
        } else {
            ""
        }
        b.txtLogDetail.text = log.message + suffix
    }

    override fun getItemCount() = items.size
}

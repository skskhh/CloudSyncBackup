package com.cloudsync.backup.ui.home

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.databinding.ItemStorageSourceBinding
import com.cloudsync.backup.util.FileUtils

data class LocalCapacitySnapshot(
    val totalBytes: Long,
    val freeBytes: Long
) {
    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0L)
    val usedPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((usedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
}

sealed class StorageSource {
    data class Local(val capacity: LocalCapacitySnapshot? = null) : StorageSource()
    data class Remote(val entity: RemoteConnectionEntity) : StorageSource()
}

class StorageSourceAdapter(
    private val onClick: (StorageSource) -> Unit,
    private val onMore: (StorageSource, View) -> Unit
) : RecyclerView.Adapter<StorageSourceAdapter.VH>() {

    var items: List<StorageSource> = listOf(StorageSource.Local())
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    inner class VH(val binding: ItemStorageSourceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemStorageSourceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val ctx = b.root.context

        when (item) {
            is StorageSource.Local -> {
                b.txtName.text = "本机存储"
                b.imgIcon.setImageResource(R.drawable.ic_local_storage)
                b.imgIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.primary))
                b.imgIcon.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.primary_light))

                b.txtBadge.text = "本机"
                b.txtBadge.setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                b.txtBadge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.primary_light))
                b.txtCacheBadge.visibility = View.GONE
                b.btnMore.visibility = View.GONE

                val cap = item.capacity
                if (cap != null && cap.totalBytes > 0L) {
                    b.txtDesc.text = "内部共享存储空间 · 共 ${FileUtils.formatSize(cap.totalBytes)}"
                    b.boxCapacity.visibility = View.VISIBLE
                    b.progressStorage.progress = cap.usedPercent
                    b.txtCapacityUsed.text = "已用 ${FileUtils.formatSize(cap.usedBytes)}（${cap.usedPercent}%）"
                    b.txtCapacityFree.text = "可用 ${FileUtils.formatSize(cap.freeBytes)}"
                } else {
                    b.txtDesc.text = "设备内置共享存储空间"
                    b.boxCapacity.visibility = View.GONE
                }
            }
            is StorageSource.Remote -> {
                val entity = item.entity
                b.txtName.text = entity.displayName
                b.boxCapacity.visibility = View.GONE
                b.btnMore.visibility = View.VISIBLE

                val (badgeLabel, bgRes, fgRes, iconRes) = when (entity.type) {
                    RemoteType.SFTP -> Quad("SFTP", R.color.badge_sftp_bg, R.color.badge_sftp_fg, R.drawable.ic_sftp)
                    RemoteType.WEBDAV -> Quad("WebDAV", R.color.badge_webdav_bg, R.color.badge_webdav_fg, R.drawable.ic_webdav)
                    RemoteType.S3 -> Quad(
                        if (entity.s3Bucket.isBlank()) "S3 · 全桶" else "S3",
                        R.color.badge_s3_bg,
                        R.color.badge_s3_fg,
                        R.drawable.ic_s3
                    )
                }
                val bgColor = ContextCompat.getColor(ctx, bgRes)
                val fgColor = ContextCompat.getColor(ctx, fgRes)

                b.imgIcon.setImageResource(iconRes)
                b.imgIcon.imageTintList = ColorStateList.valueOf(fgColor)
                b.imgIcon.backgroundTintList = ColorStateList.valueOf(bgColor)

                b.txtBadge.text = badgeLabel
                b.txtBadge.setTextColor(fgColor)
                b.txtBadge.backgroundTintList = ColorStateList.valueOf(bgColor)

                if (entity.cacheEnabled) {
                    b.txtCacheBadge.visibility = View.VISIBLE
                    b.txtCacheBadge.text = "已开缓存"
                    b.txtCacheBadge.setTextColor(ContextCompat.getColor(ctx, R.color.success))
                    b.txtCacheBadge.backgroundTintList =
                        ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.success_container))
                } else {
                    b.txtCacheBadge.visibility = View.GONE
                }

                b.txtDesc.text = when (entity.type) {
                    RemoteType.SFTP -> "${entity.username.ifBlank { "user" }}@${entity.host}:${entity.port}"
                    RemoteType.WEBDAV -> entity.webdavUrl
                    RemoteType.S3 -> if (entity.s3Bucket.isBlank()) entity.s3Endpoint else "${entity.s3Endpoint} / ${entity.s3Bucket}"
                }
            }
        }
        b.root.setOnClickListener { onClick(item) }
        b.btnMore.setOnClickListener { onMore(item, it) }
    }

    override fun getItemCount() = items.size

    private data class Quad(val label: String, val bgColor: Int, val fgColor: Int, val iconRes: Int)
}

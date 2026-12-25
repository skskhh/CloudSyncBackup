package com.cloudsync.backup.ui.home

import android.content.res.ColorStateList
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.PinnedFolderEntity
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.databinding.ItemHomeRemoteEntryBinding
import com.cloudsync.backup.databinding.ItemHomeSectionHeaderBinding
import com.cloudsync.backup.databinding.ItemPinnedEmptyBinding
import com.cloudsync.backup.databinding.ItemPinnedFolderBinding
import com.cloudsync.backup.databinding.ItemStorageSourceBinding
import com.cloudsync.backup.util.FileUtils

sealed class HomeListItem {
    data class LocalStorageCard(val capacity: LocalCapacitySnapshot?) : HomeListItem()
    data class RemoteStorageEntry(val remotes: List<RemoteConnectionEntity>) : HomeListItem()
    data class SectionHeader(val title: String, val count: Int) : HomeListItem()
    data class PinnedFolder(
        val entity: PinnedFolderEntity,
        val remote: RemoteConnectionEntity?,
        val isFirst: Boolean
    ) : HomeListItem()
    object PinnedEmpty : HomeListItem()
}

class HomeStorageAdapter(
    private val onLocalClick: () -> Unit,
    private val onRemoteEntryClick: () -> Unit,
    private val onQuickAddRemoteClick: () -> Unit,
    private val onPinnedClick: (PinnedFolderEntity, RemoteConnectionEntity?) -> Unit,
    private val onPinnedMore: (PinnedFolderEntity, Boolean, View) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var items: List<HomeListItem> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    private val externalRoot: String by lazy {
        Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is HomeListItem.LocalStorageCard -> TYPE_LOCAL
        is HomeListItem.RemoteStorageEntry -> TYPE_REMOTE_ENTRY
        is HomeListItem.SectionHeader -> TYPE_SECTION_HEADER
        is HomeListItem.PinnedFolder -> TYPE_PINNED_FOLDER
        HomeListItem.PinnedEmpty -> TYPE_PINNED_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_LOCAL -> LocalVH(ItemStorageSourceBinding.inflate(inflater, parent, false))
            TYPE_REMOTE_ENTRY -> RemoteEntryVH(ItemHomeRemoteEntryBinding.inflate(inflater, parent, false))
            TYPE_SECTION_HEADER -> HeaderVH(ItemHomeSectionHeaderBinding.inflate(inflater, parent, false))
            TYPE_PINNED_FOLDER -> PinnedVH(ItemPinnedFolderBinding.inflate(inflater, parent, false))
            else -> EmptyVH(ItemPinnedEmptyBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is HomeListItem.LocalStorageCard -> bindLocal(holder as LocalVH, item)
            is HomeListItem.RemoteStorageEntry -> bindRemoteEntry(holder as RemoteEntryVH, item)
            is HomeListItem.SectionHeader -> bindHeader(holder as HeaderVH, item)
            is HomeListItem.PinnedFolder -> bindPinned(holder as PinnedVH, item)
            HomeListItem.PinnedEmpty -> Unit
        }
    }

    override fun getItemCount(): Int = items.size

    private fun bindLocal(holder: LocalVH, item: HomeListItem.LocalStorageCard) {
        val b = holder.binding
        val ctx = b.root.context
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
        b.root.setOnClickListener { onLocalClick() }
    }

    private fun bindRemoteEntry(holder: RemoteEntryVH, item: HomeListItem.RemoteStorageEntry) {
        val b = holder.binding
        val remotes = item.remotes
        if (remotes.isEmpty()) {
            b.txtRemoteCountBadge.text = "未添加"
            b.txtRemoteSummary.text = "支持 S3 / MinIO、WebDAV 与 SFTP，点击添加"
        } else {
            b.txtRemoteCountBadge.text = "${remotes.size} 个连接"
            val names = remotes.take(3).joinToString("、") { it.displayName }
            val moreSuffix = if (remotes.size > 3) " 等" else ""
            val types = remotes.map {
                when (it.type) {
                    RemoteType.S3 -> "S3"
                    RemoteType.WEBDAV -> "WebDAV"
                    RemoteType.SFTP -> "SFTP"
                }
            }.distinct().joinToString(" / ")
            b.txtRemoteSummary.text = "$names$moreSuffix · $types"
        }
        b.root.setOnClickListener { onRemoteEntryClick() }
        b.btnQuickAddRemote.setOnClickListener { onQuickAddRemoteClick() }
    }

    private fun bindHeader(holder: HeaderVH, item: HomeListItem.SectionHeader) {
        holder.binding.txtSectionTitle.text = item.title
        holder.binding.txtSectionCount.text = if (item.count > 0) "${item.count} 项" else ""
    }

    private fun bindPinned(holder: PinnedVH, item: HomeListItem.PinnedFolder) {
        val b = holder.binding
        val ctx = b.root.context
        val entity = item.entity
        b.txtPinnedTitle.text = entity.title

        val (badgeText, bgRes, fgRes) = if (!entity.isRemote) {
            Triple("本机", R.color.warning_container, R.color.warning)
        } else {
            when (item.remote?.type) {
                RemoteType.S3 -> Triple("S3", R.color.badge_s3_bg, R.color.badge_s3_fg)
                RemoteType.WEBDAV -> Triple("WebDAV", R.color.badge_webdav_bg, R.color.badge_webdav_fg)
                RemoteType.SFTP -> Triple("SFTP", R.color.badge_sftp_bg, R.color.badge_sftp_fg)
                null -> Triple("已失效", R.color.danger_container, R.color.danger)
            }
        }
        val bgColor = ContextCompat.getColor(ctx, bgRes)
        val fgColor = ContextCompat.getColor(ctx, fgRes)

        b.imgFolderIcon.imageTintList = ColorStateList.valueOf(fgColor)
        b.imgFolderIcon.backgroundTintList = ColorStateList.valueOf(bgColor)
        b.txtSourceBadge.text = badgeText
        b.txtSourceBadge.setTextColor(fgColor)
        b.txtSourceBadge.backgroundTintList = ColorStateList.valueOf(bgColor)

        b.txtPinnedPath.text = formatDisplayPath(entity, item.remote)
        b.root.setOnClickListener { onPinnedClick(entity, item.remote) }
        b.btnMore.setOnClickListener { onPinnedMore(entity, item.isFirst, it) }
    }

    private fun formatDisplayPath(entity: PinnedFolderEntity, remote: RemoteConnectionEntity?): String {
        val norm = PinnedFolderEntity.normalizePath(entity.path)
        return if (!entity.isRemote) {
            val rel = if (norm.startsWith(externalRoot)) {
                norm.removePrefix(externalRoot).ifEmpty { "/" }
            } else {
                norm
            }
            "本机 · $rel"
        } else {
            val hostLabel = remote?.displayName ?: "连接已删除"
            "$hostLabel · $norm"
        }
    }

    private class LocalVH(val binding: ItemStorageSourceBinding) : RecyclerView.ViewHolder(binding.root)
    private class RemoteEntryVH(val binding: ItemHomeRemoteEntryBinding) : RecyclerView.ViewHolder(binding.root)
    private class HeaderVH(val binding: ItemHomeSectionHeaderBinding) : RecyclerView.ViewHolder(binding.root)
    private class PinnedVH(val binding: ItemPinnedFolderBinding) : RecyclerView.ViewHolder(binding.root)
    private class EmptyVH(val binding: ItemPinnedEmptyBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val TYPE_LOCAL = 0
        private const val TYPE_REMOTE_ENTRY = 1
        private const val TYPE_SECTION_HEADER = 2
        private const val TYPE_PINNED_FOLDER = 3
        private const val TYPE_PINNED_EMPTY = 4
    }
}

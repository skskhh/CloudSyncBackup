package com.cloudsync.backup.ui.browser

import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.signature.ObjectKey
import com.cloudsync.backup.R
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.databinding.ItemFileBinding
import com.cloudsync.backup.databinding.ItemFileGridBinding
import com.cloudsync.backup.util.ApkIconLoader
import com.cloudsync.backup.util.FileUtils

/**
 * DiffUtil-backed file list & 3-column grid adapter with payload partial-rebind support for
 * multi-select toggles (avoiding full-screen `notifyDataSetChanged()` jank in large folders).
 */
class FileListAdapter(
    var connectionId: Long = -1L,
    private val onClick: (FileItem) -> Unit,
    private val onLongClick: (FileItem) -> Unit
) : ListAdapter<FileItem, FileListAdapter.VH>(DIFF_CALLBACK) {

    var isGridMode = false
    var selectionMode = false
    val selected = mutableSetOf<String>() // by FileItem.path

    fun positionOf(path: String): Int = currentList.indexOfFirst { it.path == path }

    class VH(
        val root: View,
        val imgThumb: ImageView,
        val txtName: TextView,
        val txtMeta: TextView,
        val imgCheck: ImageView,
        val isGrid: Boolean
    ) : RecyclerView.ViewHolder(root) {
        var boundShowThumb: Boolean? = null
    }

    override fun getItemViewType(position: Int): Int =
        if (isGridMode) VIEW_TYPE_GRID else VIEW_TYPE_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_GRID) {
            val b = ItemFileGridBinding.inflate(inflater, parent, false)
            VH(b.root, b.imgThumb, b.txtName, b.txtMeta, b.imgCheck, isGrid = true)
        } else {
            val b = ItemFileBinding.inflate(inflater, parent, false)
            VH(b.root, b.imgThumb, b.txtName, b.txtMeta, b.imgCheck, isGrid = false)
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            val item = getItem(position)
            var handled = true
            for (payload in payloads) {
                when (payload) {
                    PAYLOAD_SELECTION -> bindSelectionState(holder, item)
                    PAYLOAD_THUMBNAIL -> bindThumbnail(holder, item)
                    else -> handled = false
                }
            }
            if (handled) return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.txtName.text = item.name
        holder.txtMeta.text = if (holder.isGrid) {
            if (item.isDirectory) "文件夹" else FileUtils.formatSize(item.size)
        } else {
            if (item.isDirectory) {
                FileUtils.formatDate(item.modifiedAt)
            } else {
                "${FileUtils.formatSize(item.size)}  ·  ${FileUtils.formatDate(item.modifiedAt)}"
            }
        }

        bindThumbnail(holder, item)
        bindSelectionState(holder, item)

        holder.root.setOnClickListener { onClick(item) }
        holder.root.setOnLongClickListener { onLongClick(item); true }
    }

    private fun bindThumbnail(holder: VH, item: FileItem) {
        val remoteThumb = if (item.isRemote && item.kind == FileKind.IMAGE && connectionId >= 0) {
            RemoteFileCacheManager.existingThumbnail(holder.root.context, connectionId, item.path)
        } else null
        val showThumb = (!item.isRemote && (item.kind == FileKind.IMAGE || item.kind == FileKind.VIDEO)) || remoteThumb != null

        if (holder.boundShowThumb != showThumb) {
            val iconPad = if (!showThumb && holder.isGrid) {
                (6 * holder.root.resources.displayMetrics.density).toInt()
            } else 0
            holder.imgThumb.setPadding(iconPad, iconPad, iconPad, iconPad)
            holder.imgThumb.scaleType = if (showThumb) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            holder.boundShowThumb = showThumb
        }

        holder.imgThumb.tag = item.path
        val thumbSize = if (holder.isGrid) 240 else 160

        if (showThumb) {
            val thumbStamp = remoteThumb?.lastModified() ?: 0L
            Glide.with(holder.imgThumb.context)
                .load(remoteThumb ?: item.path)
                .signature(ObjectKey("${item.modifiedAt}_${item.size}_$thumbStamp"))
                .override(thumbSize, thumbSize)
                .centerCrop()
                .placeholder(FileUtils.iconFor(item))
                .into(holder.imgThumb)
        } else {
            Glide.with(holder.imgThumb.context).clear(holder.imgThumb)
            holder.imgThumb.setImageResource(FileUtils.iconFor(item))

            val ext = item.name.substringAfterLast('.', "").lowercase()
            if (!item.isRemote && ext == "apk") {
                val path = item.path
                ApkIconLoader.loadAsync(
                    context = holder.imgThumb.context,
                    path = path,
                    lastModified = item.modifiedAt,
                    currentPath = { holder.imgThumb.tag as? String }
                ) { icon -> holder.imgThumb.setImageDrawable(icon) }
            }
        }
    }

    private fun bindSelectionState(holder: VH, item: FileItem) {
        holder.imgCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
        val isSelected = selected.contains(item.path)
        holder.imgCheck.setImageResource(if (isSelected) R.drawable.ic_check_circle else R.drawable.ic_radio_off)
        if (holder.isGrid) {
            holder.root.setBackgroundResource(
                if (isSelected) R.drawable.bg_file_grid_selected else R.drawable.bg_card
            )
        } else {
            if (isSelected) {
                holder.root.setBackgroundResource(R.drawable.bg_file_row_selected)
            } else {
                val outValue = TypedValue()
                if (holder.root.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                    holder.root.setBackgroundResource(outValue.resourceId)
                } else {
                    holder.root.setBackgroundResource(0)
                }
            }
        }
    }

    fun enterSelectionMode() {
        if (!selectionMode) {
            selectionMode = true
            notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
        }
    }

    fun toggleSelect(path: String) {
        if (selected.contains(path)) selected.remove(path) else selected.add(path)
        val idx = positionOf(path)
        if (idx >= 0) {
            notifyItemChanged(idx, PAYLOAD_SELECTION)
        }
    }

    fun clearSelection() {
        selected.clear()
        selectionMode = false
        notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
    }

    fun selectAll() {
        selected.clear()
        selected.addAll(currentList.map { it.path })
        notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
    }

    fun deselectAll() {
        selected.clear()
        notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
    }

    fun refreshThumbnail(path: String) {
        val idx = positionOf(path)
        if (idx >= 0) {
            notifyItemChanged(idx, PAYLOAD_THUMBNAIL)
        }
    }

    fun refreshRemoteThumbnails() {
        currentList.forEachIndexed { idx, item ->
            if (item.isRemote && item.kind == FileKind.IMAGE) {
                notifyItemChanged(idx, PAYLOAD_THUMBNAIL)
            }
        }
    }

    companion object {
        const val VIEW_TYPE_LIST = 0
        const val VIEW_TYPE_GRID = 1
        private const val PAYLOAD_SELECTION = "payload_selection"
        private const val PAYLOAD_THUMBNAIL = "payload_thumbnail"

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<FileItem>() {
            override fun areItemsTheSame(oldItem: FileItem, newItem: FileItem) = oldItem.path == newItem.path
            override fun areContentsTheSame(oldItem: FileItem, newItem: FileItem) = oldItem == newItem
        }
    }
}

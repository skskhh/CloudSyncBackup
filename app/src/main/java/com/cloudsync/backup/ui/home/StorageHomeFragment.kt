package com.cloudsync.backup.ui.home

import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.cloudsync.backup.MainActivity
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.PinnedFolderEntity
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.databinding.FragmentStorageHomeBinding
import com.cloudsync.backup.ui.browser.BrowserDialogsHelper
import com.cloudsync.backup.ui.browser.FileBrowserActivity
import com.cloudsync.backup.ui.browser.FolderSortPrefs
import com.cloudsync.backup.ui.remote.AddRemoteActivity
import com.cloudsync.backup.ui.remote.RemoteStorageListActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class StorageHomeFragment : Fragment() {
    private var _binding: FragmentStorageHomeBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: HomeStorageAdapter
    private var latestRemotes: List<RemoteConnectionEntity> = emptyList()
    private var latestPinned: List<PinnedFolderEntity> = emptyList()
    private var localCapacity: LocalCapacitySnapshot? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentStorageHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        adapter = HomeStorageAdapter(
            onLocalClick = {
                val act = activity as? AppCompatActivity
                if (act == null || MainActivity.ensureLocalStoragePermission(act)) {
                    FileBrowserActivity.startLocal(requireContext())
                }
            },
            onRemoteEntryClick = {
                startActivity(Intent(requireContext(), RemoteStorageListActivity::class.java))
            },
            onQuickAddRemoteClick = {
                startActivity(Intent(requireContext(), AddRemoteActivity::class.java))
            },
            onPinnedClick = { entity, remote ->
                openPinnedFolder(entity, remote)
            },
            onPinnedMore = { entity, isFirst, anchor ->
                showPinnedMenu(entity, isFirst, anchor)
            }
        )
        binding.recyclerSources.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerSources.adapter = adapter
        binding.recyclerSources.itemAnimator = null

        refreshLocalCapacity()

        val db = AppDatabase.get(requireContext())
        db.remoteConnectionDao().observeAll().observe(viewLifecycleOwner) { list ->
            latestRemotes = list
            rebuildAdapterItems()
        }
        db.pinnedFolderDao().observeAll().observe(viewLifecycleOwner) { list ->
            latestPinned = list
            rebuildAdapterItems()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLocalCapacity()
    }

    private fun refreshLocalCapacity() {
        viewLifecycleOwner.lifecycleScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runCatching {
                    val stat = StatFs(Environment.getExternalStorageDirectory().path)
                    val total = stat.blockCountLong * stat.blockSizeLong
                    val free = stat.availableBlocksLong * stat.blockSizeLong
                    if (total > 0L) LocalCapacitySnapshot(total, free) else null
                }.getOrNull()
            }
            localCapacity = snap
            if (_binding != null) rebuildAdapterItems()
        }
    }

    private fun rebuildAdapterItems() {
        val remotesById = latestRemotes.associateBy { it.id }
        val result = ArrayList<HomeListItem>(4 + latestPinned.size)
        result.add(HomeListItem.LocalStorageCard(localCapacity))
        result.add(HomeListItem.RemoteStorageEntry(latestRemotes))
        result.add(HomeListItem.SectionHeader("快速访问", latestPinned.size))
        if (latestPinned.isEmpty()) {
            result.add(HomeListItem.PinnedEmpty)
        } else {
            latestPinned.forEachIndexed { idx, pinned ->
                result.add(
                    HomeListItem.PinnedFolder(
                        entity = pinned,
                        remote = if (pinned.isRemote) remotesById[pinned.connectionId] else null,
                        isFirst = idx == 0
                    )
                )
            }
        }
        adapter.items = result
    }

    private fun openPinnedFolder(entity: PinnedFolderEntity, remote: RemoteConnectionEntity?) {
        val ctx = requireContext()
        if (!entity.isRemote) {
            val act = activity as? AppCompatActivity
            if (act != null && !MainActivity.ensureLocalStoragePermission(act)) return
            val dir = File(entity.path)
            if (!dir.exists() || !dir.isDirectory) {
                promptRemoveBrokenShortcut(
                    entity,
                    "本机目录「${entity.title}」已不存在或已被移动，是否从首页快速访问移除？"
                )
                return
            }
            FileBrowserActivity.startLocal(ctx, initialPath = entity.path, pinnedId = entity.id)
        } else {
            if (remote == null) {
                promptRemoveBrokenShortcut(
                    entity,
                    "「${entity.title}」所属的远程连接已被删除，是否移除该快捷方式？"
                )
                return
            }
            FileBrowserActivity.startRemote(
                context = ctx,
                connectionId = remote.id,
                rootPath = remote.rootPath,
                initialPath = entity.path,
                pinnedId = entity.id
            )
        }
    }

    private fun promptRemoveBrokenShortcut(entity: PinnedFolderEntity, message: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("快捷方式已失效")
            .setMessage(message)
            .setPositiveButton("移除快捷方式") { _, _ ->
                val appCtx = requireContext().applicationContext
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    AppDatabase.get(appCtx).pinnedFolderDao().deleteById(entity.id)
                    FolderSortPrefs.clearScope(
                        appCtx,
                        FolderSortPrefs.scopeKey(entity.isRemote, entity.connectionId, entity.path)
                    )
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPinnedMenu(entity: PinnedFolderEntity, isFirst: Boolean, anchor: View) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add("重命名快捷方式")
        if (!isFirst) popup.menu.add("置顶")
        popup.menu.add("取消固定")
        popup.setOnMenuItemClickListener { item ->
            val appCtx = requireContext().applicationContext
            when (item.title) {
                "重命名快捷方式" -> {
                    val act = activity as? AppCompatActivity ?: return@setOnMenuItemClickListener true
                    BrowserDialogsHelper.showInputDialog(
                        activity = act,
                        title = "重命名快捷方式",
                        hint = "首页显示名称（不影响原文件夹名）",
                        initialText = entity.title,
                        positiveLabel = "保存"
                    ) { newTitle ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                            AppDatabase.get(appCtx).pinnedFolderDao().update(entity.copy(title = newTitle))
                        }
                    }
                }
                "置顶" -> {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val dao = AppDatabase.get(appCtx).pinnedFolderDao()
                        val minOrder = dao.getMinSortOrder() ?: 0
                        dao.update(entity.copy(sortOrder = minOrder - 1))
                    }
                }
                "取消固定" -> {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        AppDatabase.get(appCtx).pinnedFolderDao().deleteById(entity.id)
                        FolderSortPrefs.clearScope(
                            appCtx,
                            FolderSortPrefs.scopeKey(entity.isRemote, entity.connectionId, entity.path)
                        )
                        withContext(Dispatchers.Main) {
                            if (isAdded) {
                                Toast.makeText(requireContext(), "已从首页快速访问移除", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            true
        }
        popup.show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

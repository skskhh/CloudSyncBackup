package com.cloudsync.backup.ui.browser

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.util.TypedValue
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.cloudsync.backup.MainActivity
import com.cloudsync.backup.R
import com.cloudsync.backup.data.archive.ArchiveFormat
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.PinnedFolderEntity
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.data.storage.StorageClientCache
import com.cloudsync.backup.databinding.ActivityFileBrowserBinding
import com.cloudsync.backup.transfer.PasteState
import com.cloudsync.backup.transfer.PasteTransferManager
import com.cloudsync.backup.ui.common.PasteProgressHelper
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.ui.viewer.ArchiveViewerActivity
import com.cloudsync.backup.ui.viewer.AudioPlayerActivity
import com.cloudsync.backup.ui.viewer.ImageViewerActivity
import com.cloudsync.backup.ui.viewer.PdfViewerActivity
import com.cloudsync.backup.ui.viewer.TextEditorActivity
import com.cloudsync.backup.ui.viewer.VideoPlayerActivity
import com.cloudsync.backup.util.FileClipboard
import com.cloudsync.backup.util.ViewerClientResolver
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.divider.MaterialDividerItemDecoration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FileBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFileBrowserBinding
    private lateinit var adapter: FileListAdapter
    private lateinit var listDividerDecoration: MaterialDividerItemDecoration
    private val vm: FileBrowserViewModel by viewModels()
    private var client: StorageClient? = null
    private var loadJob: Job? = null
    private var suppressSearchWatcher = false
    private var activeModalDialog: androidx.appcompat.app.AlertDialog? = null
    private var pinnedFoldersByKey: Map<Triple<Boolean, Long, String>, PinnedFolderEntity> = emptyMap()

    private val pasteProgressHelper by lazy { PasteProgressHelper(this) }

    private val viewPrefs by lazy {
        getSharedPreferences(PREFS_VIEW_MODE, Context.MODE_PRIVATE)
    }

    private val textEditorLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && client != null) {
            loadCurrentDir()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFileBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.bottomBarContainer
        )

        val initialRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val initialConnId = intent.getLongExtra(EXTRA_CONNECTION_ID, -1L)
        val initialRoot = intent.getStringExtra(EXTRA_ROOT_PATH)
            ?: if (initialRemote) "/" else Environment.getExternalStorageDirectory().absolutePath
        val initialPicker = intent.getBooleanExtra(EXTRA_PICKER_MODE, false)
        val initialTarget = intent.getStringExtra(EXTRA_INITIAL_PATH)
        val initialPinnedId = intent.getLongExtra(EXTRA_PINNED_ID, -1L)
        vm.initIfNeeded(initialRemote, initialConnId, initialRoot, initialPicker, initialTarget, initialPinnedId)
        if (!vm.viewModeLoaded) {
            vm.isGridMode = viewPrefs.getBoolean(KEY_IS_GRID_MODE, false)
            vm.viewModeLoaded = true
        }

        if (!vm.pickerMode) {
            AppDatabase.get(this).pinnedFolderDao().observeAll().observe(this) { list ->
                pinnedFoldersByKey = list.associateBy { entity ->
                    Triple(
                        entity.isRemote,
                        if (entity.isRemote) entity.connectionId else -1L,
                        PinnedFolderEntity.normalizePath(entity.path)
                    )
                }
            }
        }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        if (vm.pickerMode) {
            binding.toolbar.setNavigationIcon(R.drawable.ic_back)
            binding.toolbar.setNavigationOnClickListener { finish() }
        } else {
            binding.toolbar.setNavigationOnClickListener {
                BrowserDialogsHelper.showStorageSwitcher(
                    activity = this,
                    activeIsRemote = vm.isRemote,
                    activeConnectionId = vm.connectionId,
                    onSwitch = ::switchStorageSource
                )
            }
        }
        binding.btnUpDirectory.setOnClickListener { navigateUp() }
        binding.btnHome.setOnClickListener { goHome() }

        adapter = FileListAdapter(
            connectionId = vm.connectionId,
            onClick = ::onFileClick,
            onLongClick = ::onFileLongClick
        )
        adapter.isGridMode = vm.isGridMode

        if (vm.selectionMode) {
            adapter.selectionMode = true
            adapter.selected.addAll(vm.selectedPaths)
            binding.selectionActionBar.visibility = View.VISIBLE
        }

        listDividerDecoration = MaterialDividerItemDecoration(this, LinearLayoutManager.VERTICAL).apply {
            dividerColor = ContextCompat.getColor(this@FileBrowserActivity, R.color.divider)
            dividerThickness = (1 * resources.displayMetrics.density).toInt()
            dividerInsetStart = (74 * resources.displayMetrics.density).toInt()
            dividerInsetEnd = (16 * resources.displayMetrics.density).toInt()
            isLastItemDecorated = false
        }

        binding.recyclerFiles.adapter = adapter
        binding.recyclerFiles.itemAnimator = null
        applyLayoutManager(preserveScroll = false)

        binding.swipeRefresh.setColorSchemeResources(R.color.primary)
        binding.swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.card_bg)
        binding.swipeRefresh.setOnRefreshListener { loadCurrentDir(isManualRefresh = true) }

        setupInlineSearchBar()

        binding.pickerConfirmBar.visibility = if (vm.pickerMode) View.VISIBLE else View.GONE
        binding.btnConfirmPick.setOnClickListener { confirmPick() }

        binding.btnClipboardCancel.setOnClickListener {
            FileClipboard.clear()
            updateClipboardBar()
        }
        binding.btnClipboardPaste.setOnClickListener { pasteClipboard() }
        updateClipboardBar()

        setupSelectionActionBar()
        setupPasteCompletionObserver()
        setupThumbnailUpdateObserver()

        loadCurrentDir()

        onBackPressedDispatcher.addCallback(this) {
            when {
                adapter.selectionMode -> exitSelectionMode()
                vm.searchBarOpen || vm.searchQuery != null -> closeSearchBar(clearQuery = true)
                vm.shouldNavigateUpOnBack() -> navigateUp()
                else -> {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        }
    }

    private fun applyLayoutManager(preserveScroll: Boolean) {
        val prevFirstPos = if (preserveScroll) {
            (binding.recyclerFiles.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
        } else 0

        binding.recyclerFiles.removeItemDecoration(listDividerDecoration)
        val density = resources.displayMetrics.density
        val padTop = (6 * density).toInt()
        val padBottom = (20 * density).toInt()
        if (vm.isGridMode) {
            val sidePad = (9 * density).toInt()
            binding.recyclerFiles.setPadding(sidePad, padTop, sidePad, padBottom)
            binding.recyclerFiles.layoutManager = GridLayoutManager(this, 3)
        } else {
            binding.recyclerFiles.setPadding(0, padTop, 0, padBottom)
            binding.recyclerFiles.layoutManager = LinearLayoutManager(this)
            binding.recyclerFiles.addItemDecoration(listDividerDecoration)
        }
        adapter.isGridMode = vm.isGridMode
        if (preserveScroll) {
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
            if (prevFirstPos > 0) {
                binding.recyclerFiles.scrollToPosition(prevFirstPos)
            }
        }
    }

    private fun toggleViewMode() {
        vm.isGridMode = !vm.isGridMode
        viewPrefs.edit().putBoolean(KEY_IS_GRID_MODE, vm.isGridMode).apply()
        applyLayoutManager(preserveScroll = true)
        invalidateOptionsMenu()
    }

    // ---------------- Inline Real-Time Search ----------------

    private fun setupInlineSearchBar() {
        if (vm.searchBarOpen || !vm.searchQuery.isNullOrEmpty()) {
            vm.searchBarOpen = true
            binding.layoutSearchBar.visibility = View.VISIBLE
            suppressSearchWatcher = true
            binding.editSearchQuery.setText(vm.searchQuery.orEmpty())
            binding.editSearchQuery.setSelection(binding.editSearchQuery.text.length)
            suppressSearchWatcher = false
        }

        binding.editSearchQuery.doAfterTextChanged { editable ->
            if (suppressSearchWatcher) return@doAfterTextChanged
            val query = editable?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (vm.searchQuery == query) return@doAfterTextChanged
            vm.searchQuery = query
            val key = Triple(vm.isRemote, vm.connectionId, vm.currentPath)
            val cached = DirectoryListingCache.get(vm.isRemote, vm.connectionId, vm.currentPath)
            if (cached != null) {
                applyListToAdapter(cached, key)
            } else {
                loadCurrentDir()
            }
        }

        binding.editSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard(binding.editSearchQuery)
                true
            } else false
        }

        binding.btnClearSearch.setOnClickListener {
            if (binding.editSearchQuery.text.isNotEmpty()) {
                binding.editSearchQuery.setText("")
                binding.editSearchQuery.requestFocus()
            } else {
                closeSearchBar(clearQuery = true)
            }
        }
    }

    private fun openSearchBar() {
        if (!vm.searchBarOpen) {
            saveScrollPosition()
            vm.searchBarOpen = true
            binding.layoutSearchBar.visibility = View.VISIBLE
        }
        binding.editSearchQuery.requestFocus()
        binding.editSearchQuery.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.editSearchQuery, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeSearchBar(clearQuery: Boolean) {
        vm.searchBarOpen = false
        binding.layoutSearchBar.visibility = View.GONE
        hideKeyboard(binding.editSearchQuery)
        if (clearQuery) {
            val hadQuery = vm.searchQuery != null || binding.editSearchQuery.text.isNotEmpty()
            suppressSearchWatcher = true
            binding.editSearchQuery.setText("")
            suppressSearchWatcher = false
            if (hadQuery) {
                vm.searchQuery = null
                forceScrollRecheck()
                val key = Triple(vm.isRemote, vm.connectionId, vm.currentPath)
                val cached = DirectoryListingCache.get(vm.isRemote, vm.connectionId, vm.currentPath)
                if (cached != null) {
                    vm.pendingScrollRestoreKey = key
                    applyListToAdapter(cached, key)
                } else {
                    loadCurrentDir()
                }
            }
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun setupPasteCompletionObserver() {
        lifecycleScope.launch {
            PasteTransferManager.state.collect { state ->
                when (state) {
                    is PasteState.Success, PasteState.Cancelled, is PasteState.Failed -> {
                        val runId = PasteTransferManager.currentRunId
                        if (runId != 0L && vm.lastObservedPasteRunId != runId) {
                            vm.lastObservedPasteRunId = runId
                            loadCurrentDir()
                            invalidateOptionsMenu()
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    private fun setupThumbnailUpdateObserver() {
        lifecycleScope.launch {
            RemoteFileCacheManager.thumbnailUpdates.collect { (connId, remotePath) ->
                if (vm.isRemote && vm.connectionId == connId) {
                    adapter.refreshThumbnail(remotePath)
                }
            }
        }
    }

    // ---------------- Directory Listing ----------------

    private fun loadCurrentDir(isManualRefresh: Boolean = false) {
        val requestPath = vm.currentPath
        val requestRemote = vm.isRemote
        val requestConnId = vm.connectionId

        val requestKey = Triple(requestRemote, requestConnId, requestPath)
        if (requestKey != vm.lastDisplayedKey) {
            vm.pendingScrollRestoreKey = requestKey
        }
        vm.lastDisplayedKey = requestKey

        val (scopeMode, scopeAsc) = FolderSortPrefs.restore(this, vm.sortScopeKey())
        vm.sortMode = scopeMode
        vm.sortAsc = scopeAsc

        var shownCache = DirectoryListingCache.get(requestRemote, requestConnId, requestPath)
        if (shownCache != null) {
            applyListToAdapter(shownCache, requestKey)
            buildBreadcrumb()
            updateToolbarTitle()
            binding.progressBar.visibility = View.GONE
        } else {
            buildBreadcrumb()
            updateToolbarTitle()
            binding.progressBar.visibility = View.VISIBLE
            binding.emptyState.visibility = View.GONE
        }

        val wasPullRefresh = isManualRefresh || binding.swipeRefresh.isRefreshing
        loadJob?.cancel()
        val pendingPinnedCheckId = vm.launchPinnedId
        lateinit var thisJob: Job
        thisJob = lifecycleScope.launch {
            try {
                // Cold-start L2 SQLite snapshot: render persisted listing immediately BEFORE network/client init.
                if (shownCache == null && requestRemote && requestConnId >= 0L) {
                    val diskCached = DirectoryListingCache.getOrLoadFromDisk(requestRemote, requestConnId, requestPath)
                    val stillCurrentForCache = requestPath == vm.currentPath &&
                        requestRemote == vm.isRemote &&
                        requestConnId == vm.connectionId
                    if (diskCached != null && stillCurrentForCache) {
                        shownCache = diskCached
                        applyListToAdapter(diskCached, requestKey)
                        buildBreadcrumb()
                        updateToolbarTitle()
                        invalidateOptionsMenu()
                        binding.progressBar.visibility = View.GONE
                    }
                }

                val activeClient = client ?: withContext(Dispatchers.IO) {
                    StorageClientCache.getOrCreate(this@FileBrowserActivity, requestRemote, requestConnId)
                }.also { resolved ->
                    if (requestRemote == vm.isRemote && requestConnId == vm.connectionId) {
                        client = resolved
                    }
                }

                val appCtx = applicationContext
                val list = DirectoryListingLoader.fetch(
                    isRemote = requestRemote,
                    connectionId = requestConnId,
                    path = requestPath,
                    client = activeClient,
                    onFreshSaved = if (requestRemote) { freshItems ->
                        RemoteFileCacheManager.invalidateStaleEntries(appCtx, requestConnId, freshItems)
                    } else null
                )
                if (pendingPinnedCheckId > 0L && requestRemote && list.isEmpty()) {
                    val stillExists = withContext(Dispatchers.IO) {
                        runCatching { activeClient.exists(requestPath) }.getOrDefault(true)
                    }
                    if (!stillExists) {
                        val stillCurrent = requestPath == vm.currentPath && requestRemote == vm.isRemote && requestConnId == vm.connectionId
                        if (stillCurrent) {
                            vm.launchPinnedId = -1L
                            DirectoryListingCache.invalidatePathAndDescendants(requestRemote, requestConnId, requestPath)
                            showBrokenPinnedShortcutDialog(
                                pinnedId = pendingPinnedCheckId,
                                path = requestPath,
                                detail = "该远程目录已不存在或已被移动。"
                            )
                        }
                        return@launch
                    }
                }
                if (pendingPinnedCheckId > 0L) {
                    vm.launchPinnedId = -1L
                }
                val stillCurrent = requestPath == vm.currentPath && requestRemote == vm.isRemote && requestConnId == vm.connectionId
                if (stillCurrent) {
                    if (shownCache == null || shownCache != list) {
                        applyListToAdapter(list, requestKey)
                    }
                    buildBreadcrumb()
                    updateToolbarTitle()
                    invalidateOptionsMenu()
                    if (vm.shouldPersistBrowsingSession()) {
                        BrowsingSessionState.save(requestRemote, requestConnId, requestPath)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: SftpUntrustedHostException) {
                val stillCurrent = requestPath == vm.currentPath && requestRemote == vm.isRemote && requestConnId == vm.connectionId
                if (stillCurrent) {
                    SftpHostKeyDialogHelper.showTrustPrompt(
                        activity = this@FileBrowserActivity,
                        err = e,
                        connectionId = requestConnId,
                        onTrusted = {
                            lifecycleScope.launch {
                                client = withContext(Dispatchers.IO) {
                                    StorageClientCache.getOrCreate(this@FileBrowserActivity, vm.isRemote, vm.connectionId)
                                }
                                loadCurrentDir()
                            }
                        },
                        onRejected = { if (shownCache == null) finish() }
                    )
                }
            } catch (e: Exception) {
                val stillCurrent = requestPath == vm.currentPath && requestRemote == vm.isRemote && requestConnId == vm.connectionId
                if (stillCurrent) {
                    if (shownCache != null) {
                        if (wasPullRefresh) {
                            Toast.makeText(
                                this@FileBrowserActivity,
                                "刷新失败，当前显示缓存列表：${e.message}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else if (pendingPinnedCheckId > 0L) {
                        vm.launchPinnedId = -1L
                        showBrokenPinnedShortcutDialog(
                            pinnedId = pendingPinnedCheckId,
                            path = requestPath,
                            detail = "可能目录已被删除、重命名或网络异常：${e.message ?: "无法访问"}"
                        )
                    } else {
                        Toast.makeText(this@FileBrowserActivity, "加载失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                if (loadJob === thisJob) {
                    binding.progressBar.visibility = View.GONE
                    binding.swipeRefresh.isRefreshing = false
                }
            }
        }
        loadJob = thisJob
    }

    private fun applyListToAdapter(rawList: List<FileItem>, forKey: Triple<Boolean, Long, String>) {
        var list = rawList
        vm.searchQuery?.let { q ->
            if (q.isNotBlank()) list = list.filter { it.name.contains(q, ignoreCase = true) }
        }
        val dirs = list.filter { it.isDirectory }
        val files = list.filter { !it.isDirectory }
        val cmp: Comparator<FileItem> = when (vm.sortMode) {
            SortMode.NONE -> compareBy { 0 }
            SortMode.NAME -> compareBy { it.name.lowercase() }
            SortMode.DATE -> compareBy { it.modifiedAt }
            SortMode.SIZE -> compareBy { it.size }
            SortMode.TYPE -> compareBy<FileItem> { it.kind.ordinal }.thenBy { it.name.lowercase() }
        }
        val sortedDirs = if (vm.sortMode == SortMode.NONE) dirs else (if (vm.sortAsc) dirs.sortedWith(cmp) else dirs.sortedWith(cmp.reversed()))
        val sortedFiles = if (vm.sortMode == SortMode.NONE) files else (if (vm.sortAsc) files.sortedWith(cmp) else files.sortedWith(cmp.reversed()))
        val finalList = sortedDirs + sortedFiles
        binding.txtEmptyMessage.text = if (!vm.searchQuery.isNullOrBlank()) {
            "未找到匹配「${vm.searchQuery}」的文件"
        } else {
            "此文件夹为空"
        }
        binding.emptyState.visibility = if (finalList.isEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(finalList) {
            if (vm.pendingScrollRestoreKey == forKey) {
                vm.pendingScrollRestoreKey = null
                restoreScrollAnchor(forKey)
            }
        }
    }

    private fun restoreScrollAnchor(key: Triple<Boolean, Long, String>) {
        val lm = binding.recyclerFiles.layoutManager as? LinearLayoutManager ?: return
        val (targetRemote, targetConnId, targetPath) = key
        val anchor = DirectoryListingCache.getScrollAnchor(targetRemote, targetConnId, targetPath)
        val targetIndex = anchor?.let { adapter.positionOf(it.anchorPath) } ?: -1
        if (targetIndex >= 0) {
            lm.scrollToPositionWithOffset(targetIndex, anchor!!.offsetPx)
        } else {
            binding.recyclerFiles.scrollToPosition(0)
        }
    }

    private fun saveScrollPosition() {
        val lm = binding.recyclerFiles.layoutManager as? LinearLayoutManager ?: return
        val index = lm.findFirstVisibleItemPosition()
        if (index == -1) return
        val anchorItem = adapter.currentList.getOrNull(index) ?: return
        val offset = lm.findViewByPosition(index)?.top ?: 0
        val (targetRemote, targetConnId, targetPath) = vm.lastDisplayedKey ?: Triple(vm.isRemote, vm.connectionId, vm.currentPath)
        DirectoryListingCache.putScrollAnchor(targetRemote, targetConnId, targetPath, anchorItem.path, offset)
    }

    private fun resetScrollForCurrentDir() {
        DirectoryListingCache.removeScrollAnchor(vm.isRemote, vm.connectionId, vm.currentPath)
        vm.lastDisplayedKey = null
    }

    private fun forceScrollRecheck() {
        vm.lastDisplayedKey = null
    }

    private fun updateToolbarTitle() {
        binding.toolbar.title = if (adapter.selectionMode) "已选择 ${adapter.selected.size} 项"
        else vm.currentPath.trimEnd('/').substringAfterLast('/').ifBlank { if (vm.isRemote) "根目录" else "本地存储" }
    }

    private fun buildBreadcrumb() {
        binding.breadcrumbContainer.removeAllViews()
        val relative = vm.currentPath.removePrefix(vm.rootPath).trim('/')
        val segments = if (relative.isBlank()) emptyList() else relative.split('/')
        var acc = vm.rootPath
        addCrumb(
            label = if (vm.isRemote) "根目录" else "本地存储",
            path = vm.rootPath,
            isCurrent = segments.isEmpty()
        )
        segments.forEachIndexed { idx, seg ->
            addCrumbChevron()
            acc = if (acc.endsWith("/")) acc + seg else "$acc/$seg"
            addCrumb(label = seg, path = acc, isCurrent = idx == segments.lastIndex)
        }
        val atRoot = vm.currentPath.trimEnd('/') == vm.rootPath.trimEnd('/')
        binding.btnUpDirectory.isEnabled = !atRoot
        binding.btnUpDirectory.alpha = if (atRoot) 0.35f else 1f
        binding.scrollBreadcrumb.post {
            binding.scrollBreadcrumb.fullScroll(View.FOCUS_RIGHT)
        }
    }

    private fun addCrumbChevron() {
        val density = resources.displayMetrics.density
        val size = (14 * density).toInt()
        val margin = (2 * density).toInt()
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            alpha = 0.65f
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginStart = margin
                marginEnd = margin
            }
        }
        binding.breadcrumbContainer.addView(iv)
    }

    private fun addCrumb(label: String, path: String, isCurrent: Boolean) {
        val density = resources.displayMetrics.density
        val padH = ((if (isCurrent) 11 else 8) * density).toInt()
        val padV = (4 * density).toInt()
        val tv = TextView(this).apply {
            text = label
            setPadding(padH, padV, padH, padV)
            textSize = 12.5f
            if (isCurrent) {
                setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.primary))
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_crumb_active)
            } else {
                setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_secondary))
                val outValue = TypedValue()
                if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)) {
                    setBackgroundResource(outValue.resourceId)
                }
            }
            setOnClickListener {
                if (path != vm.currentPath) {
                    if (vm.searchBarOpen) closeSearchBar(clearQuery = true)
                    saveScrollPosition()
                    vm.launchPinnedId = -1L
                    vm.clearPinnedEntryIfOutside(path)
                    vm.currentPath = path
                    loadCurrentDir()
                }
            }
        }
        binding.breadcrumbContainer.addView(tv)
    }

    private fun goHome() {
        if (vm.pickerMode) {
            if (vm.currentPath != vm.rootPath) {
                if (vm.searchBarOpen) closeSearchBar(clearQuery = true)
                saveScrollPosition()
                vm.launchPinnedId = -1L
                vm.pinnedEntryPath = null
                vm.currentPath = vm.rootPath
                loadCurrentDir()
            }
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_GO_HOME, true)
        }
        startActivity(intent)
        finish()
    }

    private fun navigateUp() {
        if (vm.currentPath.trimEnd('/') == vm.rootPath.trimEnd('/')) return
        if (vm.searchBarOpen) closeSearchBar(clearQuery = true)
        saveScrollPosition()
        vm.launchPinnedId = -1L
        val parent = vm.currentPath.trimEnd('/').substringBeforeLast('/', vm.rootPath)
        val nextPath = if (parent.isBlank()) "/" else parent
        vm.clearPinnedEntryIfOutside(nextPath)
        vm.currentPath = nextPath
        loadCurrentDir()
    }

    private fun switchStorageSource(newIsRemote: Boolean, newConnectionId: Long, newRootPath: String) {
        if (adapter.selectionMode) exitSelectionMode()
        if (vm.searchBarOpen) closeSearchBar(clearQuery = true)
        saveScrollPosition()
        vm.launchPinnedId = -1L
        vm.pinnedEntryPath = null
        vm.isRemote = newIsRemote
        vm.connectionId = newConnectionId
        vm.rootPath = newRootPath
        vm.currentPath = BrowsingSessionState.restore(newIsRemote, newConnectionId) ?: newRootPath
        vm.searchQuery = null
        adapter.connectionId = newConnectionId
        client = null
        invalidateOptionsMenu()
        loadCurrentDir()
    }

    // ---------------- Item Click & Viewers ----------------

    private fun onFileClick(item: FileItem) {
        if (adapter.selectionMode) {
            adapter.toggleSelect(item.path)
            syncSelectionToViewModel()
            updateToolbarTitle()
            return
        }
        if (item.isDirectory) {
            if (vm.searchBarOpen) closeSearchBar(clearQuery = true)
            saveScrollPosition()
            vm.launchPinnedId = -1L
            DirectoryListingCache.removeScrollAnchor(vm.isRemote, vm.connectionId, item.path)
            vm.currentPath = item.path
            loadCurrentDir()
        } else {
            openViewer(item)
        }
    }

    private fun onFileLongClick(item: FileItem) {
        if (!adapter.selectionMode) {
            adapter.enterSelectionMode()
            binding.selectionActionBar.visibility = View.VISIBLE
        }
        adapter.toggleSelect(item.path)
        syncSelectionToViewModel()
        updateToolbarTitle()
    }

    private fun syncSelectionToViewModel() {
        vm.selectionMode = adapter.selectionMode
        vm.selectedPaths.clear()
        vm.selectedPaths.addAll(adapter.selected)
    }

    private fun exitSelectionMode() {
        adapter.clearSelection()
        syncSelectionToViewModel()
        binding.selectionActionBar.visibility = View.GONE
        updateToolbarTitle()
    }

    private fun openViewer(item: FileItem) {
        val viewerClass = when (item.kind) {
            FileKind.IMAGE -> ImageViewerActivity::class.java
            FileKind.VIDEO -> VideoPlayerActivity::class.java
            FileKind.AUDIO -> AudioPlayerActivity::class.java
            FileKind.TEXT -> TextEditorActivity::class.java
            FileKind.PDF -> PdfViewerActivity::class.java
            FileKind.ARCHIVE -> ArchiveViewerActivity::class.java
            else -> null
        } ?: run {
            openWithSystemApp(item)
            return
        }
        val intent = Intent(this, viewerClass).apply {
            putExtra("isRemote", vm.isRemote)
            putExtra("connectionId", vm.connectionId)
            putExtra("path", item.path)
            putExtra("fileName", item.name)
            putExtra("itemSize", item.size)
            putExtra("itemModifiedAt", item.modifiedAt)
        }
        if (item.kind == FileKind.IMAGE) {
            val siblingImages = adapter.currentList.filter { it.kind == FileKind.IMAGE }
            val startIndex = siblingImages.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
            val sessionId = ImageViewerActivity.putSession(siblingImages)
            intent.putExtra(ImageViewerActivity.EXTRA_SESSION_ID, sessionId)
            intent.putExtra(ImageViewerActivity.EXTRA_START_INDEX, startIndex)
        }
        if (item.kind == FileKind.TEXT) textEditorLauncher.launch(intent) else startActivity(intent)
    }

    private fun openWithSystemApp(item: FileItem) {
        if (vm.isRemote) {
            Toast.makeText(this, "该类型暂不支持在线预览，请先下载到本地", Toast.LENGTH_SHORT).show()
            return
        }
        val ext = item.name.substringAfterLast('.', "").lowercase()
        if (ext == "apk") {
            installLocalApk(item)
            return
        }
        try {
            val file = File(item.path)
            val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "打开方式"))
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开该文件：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun installLocalApk(item: FileItem) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            MaterialAlertDialogBuilder(this)
                .setTitle("需要「安装未知应用」权限")
                .setMessage("安装本地 APK 需要先在系统设置中允许本应用「安装未知应用」，开启后返回即可继续安装。")
                .setPositiveButton("去开启") { _, _ ->
                    try {
                        val settingsIntent = Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(settingsIntent)
                    } catch (_: Exception) {
                        runCatching {
                            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        try {
            val file = File(item.path)
            val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "无法调起软件包安装程序：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- Toolbar Menu ----------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.browser_toolbar_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_toggle_view)?.apply {
            setIcon(if (vm.isGridMode) R.drawable.ic_list else R.drawable.ic_grid)
            title = if (vm.isGridMode) "列表视图" else "宫格视图"
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_search -> {
                if (vm.searchBarOpen) {
                    closeSearchBar(clearQuery = true)
                } else {
                    openSearchBar()
                }
            }
            R.id.action_toggle_view -> toggleViewMode()
            R.id.action_sort -> {
                BrowserDialogsHelper.showSortDialog(this, vm.sortMode, vm.sortAsc) { newMode, newAsc ->
                    vm.sortMode = newMode
                    vm.sortAsc = newAsc
                    FolderSortPrefs.save(this, vm.sortScopeKey(), newMode, newAsc)
                    resetScrollForCurrentDir()
                    val key = Triple(vm.isRemote, vm.connectionId, vm.currentPath)
                    val cached = DirectoryListingCache.get(vm.isRemote, vm.connectionId, vm.currentPath)
                    if (cached != null) {
                        vm.lastDisplayedKey = key
                        vm.pendingScrollRestoreKey = key
                        applyListToAdapter(cached, key)
                    } else {
                        loadCurrentDir()
                    }
                }
            }
            R.id.action_new -> showNewMenu()
            R.id.action_refresh -> loadCurrentDir(isManualRefresh = true)
        }
        return true
    }

    private fun showNewMenu() {
        val anchor = findViewById<View>(R.id.action_new) ?: binding.toolbar
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "新建文件夹")
        if (client?.canWriteFilesIn(vm.currentPath) != false) {
            popup.menu.add(0, 2, 0, "新建文件")
        }
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> BrowserDialogsHelper.showInputDialog(this, "新建文件夹", "新建文件夹名称", positiveLabel = "创建") { name ->
                    lifecycleScope.launch {
                        try {
                            val validName = StorageClient.validateSingleEntryName(name)
                            withContext(Dispatchers.IO) {
                                val c = client ?: return@withContext
                                val target = c.joinPath(vm.currentPath, validName)
                                if (c.exists(target)) {
                                    throw java.io.IOException("同名文件或文件夹已存在：$validName")
                                }
                                c.mkdir(target)
                            }
                            DirectoryListingCache.invalidatePathAndDescendants(vm.isRemote, vm.connectionId, vm.currentPath)
                            loadCurrentDir()
                        } catch (e: Exception) {
                            Toast.makeText(this@FileBrowserActivity, "创建失败：${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                2 -> BrowserDialogsHelper.showInputDialog(this, "新建文件", "新建文件名称，如 note.txt", positiveLabel = "创建") { name ->
                    lifecycleScope.launch {
                        try {
                            val validName = StorageClient.validateSingleEntryName(name)
                            withContext(Dispatchers.IO) {
                                val c = client ?: return@withContext
                                val target = c.joinPath(vm.currentPath, validName)
                                if (c.exists(target)) {
                                    throw java.io.IOException("同名文件或文件夹已存在：$validName")
                                }
                                c.writeText(target, "")
                            }
                            DirectoryListingCache.invalidatePathAndDescendants(vm.isRemote, vm.connectionId, vm.currentPath)
                            loadCurrentDir()
                        } catch (e: Exception) {
                            Toast.makeText(this@FileBrowserActivity, "创建失败：${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            true
        }
        popup.show()
    }

    // ---------------- Selection & Clipboard Actions ----------------

    private fun setupSelectionActionBar() {
        binding.actionCopy.root.findViewById<TextView>(R.id.label).text = "复制"
        binding.actionCopy.root.findViewById<ImageView>(R.id.icon).setImageResource(R.drawable.ic_copy)
        binding.actionMove.root.findViewById<TextView>(R.id.label).text = "移动"
        binding.actionMove.root.findViewById<ImageView>(R.id.icon).setImageResource(R.drawable.ic_move)
        binding.actionRename.root.findViewById<TextView>(R.id.label).text = "重命名"
        binding.actionRename.root.findViewById<ImageView>(R.id.icon).setImageResource(R.drawable.ic_rename)
        binding.actionDelete.root.findViewById<TextView>(R.id.label).apply {
            text = "删除"
            setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.danger))
        }
        binding.actionDelete.root.findViewById<ImageView>(R.id.icon).setImageResource(R.drawable.ic_delete)
        binding.actionMore.root.findViewById<TextView>(R.id.label).text = "更多"
        binding.actionMore.root.findViewById<ImageView>(R.id.icon).setImageResource(R.drawable.ic_more_vert)

        binding.actionCopy.root.setOnClickListener { startCopyOrMove(isCut = false) }
        binding.actionMove.root.setOnClickListener { startCopyOrMove(isCut = true) }
        binding.actionRename.root.setOnClickListener { renameSelected() }
        binding.actionDelete.root.setOnClickListener { deleteSelected() }
        binding.actionMore.root.setOnClickListener { showMoreActionsForSelection(it) }
    }

    private fun selectedItems(): List<FileItem> =
        adapter.currentList.filter { adapter.selected.contains(it.path) }

    private fun startCopyOrMove(isCut: Boolean) {
        val items = selectedItems()
        if (items.isEmpty()) return
        FileClipboard.set(items, isCut, sourceIsRemote = vm.isRemote, sourceConnectionId = vm.connectionId)
        exitSelectionMode()
        invalidateOptionsMenu()
        updateClipboardBar()
    }

    private fun updateClipboardBar() {
        if (FileClipboard.isEmpty) {
            binding.clipboardActionBar.visibility = View.GONE
            return
        }
        binding.clipboardActionBar.visibility = View.VISIBLE
        val n = FileClipboard.items.size
        val verb = if (FileClipboard.isCut) "移动" else "复制"
        binding.txtClipboardStatus.text = "待$verb $n 项"
    }

    private fun pasteClipboard() {
        val items = FileClipboard.items
        if (items.isEmpty()) return
        if (client?.canWriteFilesIn(vm.currentPath) == false) {
            Toast.makeText(this, "请先进入一个存储桶（Bucket）后再执行粘贴", Toast.LENGTH_SHORT).show()
            return
        }
        if (PasteTransferManager.isRunning) {
            Toast.makeText(this, "已有粘贴任务正在进行中，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val isCut = FileClipboard.isCut
        val sameBackend = FileClipboard.isSameBackendAs(vm.isRemote, vm.connectionId)
        val destDir = vm.currentPath
        val destIsRemote = vm.isRemote
        val destConnId = vm.connectionId
        val clipSourceIsRemote = FileClipboard.sourceIsRemote
        val clipSourceConnectionId = FileClipboard.sourceConnectionId

        lifecycleScope.launch {
            var dedicatedDest: StorageClient? = null
            var dedicatedSource: StorageClient? = null
            try {
                dedicatedDest = withContext(Dispatchers.IO) {
                    ViewerClientResolver.createDedicated(this@FileBrowserActivity, destIsRemote, destConnId)
                }
                dedicatedSource = if (sameBackend) null else withContext(Dispatchers.IO) {
                    ViewerClientResolver.createDedicated(this@FileBrowserActivity, clipSourceIsRemote, clipSourceConnectionId)
                }
                FileClipboard.clear()
                updateClipboardBar()
                PasteTransferManager.start(
                    appContext = applicationContext,
                    items = items,
                    isCut = isCut,
                    destClient = dedicatedDest,
                    destDir = destDir,
                    sameBackend = sameBackend,
                    sourceClient = dedicatedSource,
                    ownsDestClient = true,
                    sourceIsRemote = clipSourceIsRemote,
                    sourceConnectionId = clipSourceConnectionId,
                    destIsRemote = destIsRemote,
                    destConnectionId = destConnId
                )
                invalidateOptionsMenu()
                pasteProgressHelper.showPasteProgressDialog()
            } catch (e: Exception) {
                withContext(Dispatchers.IO) {
                    runCatching { dedicatedSource?.close() }
                    runCatching { dedicatedDest?.close() }
                }
                Toast.makeText(this@FileBrowserActivity, "启动粘贴失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!vm.isRemote && client != null) {
            loadCurrentDir()
        }
    }

    override fun onResume() {
        super.onResume()
        updateClipboardBar()
        pasteProgressHelper.checkAndShow()
        if (vm.isRemote) {
            adapter.refreshRemoteThumbnails()
        }
    }

    override fun onPause() {
        super.onPause()
        saveScrollPosition()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeModalDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }
        activeModalDialog = null
    }

    private fun renameSelected() {
        val items = selectedItems()
        if (items.size != 1) {
            Toast.makeText(this, "请只选择一个文件/文件夹进行重命名", Toast.LENGTH_SHORT).show()
            return
        }
        val item = items[0]
        BrowserDialogsHelper.showInputDialog(this, "重命名", "新名称", initialText = item.name) { newName ->
            if (newName != item.name) {
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            client?.rename(item.path, newName)
                            if (vm.isRemote) {
                                RemoteFileCacheManager.invalidate(
                                    this@FileBrowserActivity,
                                    vm.connectionId,
                                    item.path,
                                    item.isDirectory
                                )
                            }
                        }
                        DirectoryListingCache.invalidatePathAndDescendants(vm.isRemote, vm.connectionId, vm.currentPath)
                        exitSelectionMode()
                        loadCurrentDir()
                    } catch (e: Exception) {
                        Toast.makeText(this@FileBrowserActivity, "重命名失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun deleteSelected() {
        val items = selectedItems()
        if (items.isEmpty()) return
        val total = items.size
        BrowserDialogsHelper.showDeleteConfirmDialog(this, total) {
            var deleteJob: Job? = null
            showCancellableProgressDialog(
                title = "正在删除…",
                initialMessage = "正在删除 0 / $total",
                cancelLabel = "停止",
                onCancel = { deleteJob?.cancel() }
            ) { updateMessage, dismiss ->
                deleteJob = lifecycleScope.launch {
                    var deletedCount = 0
                    try {
                        withContext(Dispatchers.IO) {
                            for ((index, item) in items.withIndex()) {
                                coroutineContext.ensureActive()
                                val current = index + 1
                                runOnUiThread {
                                    updateMessage("正在删除 $current / $total\n${item.name}")
                                }
                                client?.delete(item.path, item.isDirectory)
                                deletedCount++
                                if (item.isDirectory) {
                                    val pinConnId = if (vm.isRemote) vm.connectionId else -1L
                                    runCatching {
                                        AppDatabase.get(applicationContext).pinnedFolderDao().deleteByLocation(
                                            vm.isRemote,
                                            pinConnId,
                                            PinnedFolderEntity.normalizePath(item.path)
                                        )
                                    }
                                }
                                if (vm.isRemote) {
                                    RemoteFileCacheManager.invalidate(
                                        this@FileBrowserActivity,
                                        vm.connectionId,
                                        item.path,
                                        item.isDirectory
                                    )
                                }
                            }
                        }
                        DirectoryListingCache.invalidatePathAndDescendants(vm.isRemote, vm.connectionId, vm.currentPath)
                        exitSelectionMode()
                        loadCurrentDir()
                    } catch (_: CancellationException) {
                        if (deletedCount > 0) {
                            DirectoryListingCache.invalidatePathAndDescendants(vm.isRemote, vm.connectionId, vm.currentPath)
                            exitSelectionMode()
                            loadCurrentDir()
                        }
                        Toast.makeText(
                            this@FileBrowserActivity,
                            "已停止删除（已删除 $deletedCount / $total 项）",
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (e: Exception) {
                        if (deletedCount > 0) {
                            DirectoryListingCache.invalidatePathAndDescendants(vm.isRemote, vm.connectionId, vm.currentPath)
                            loadCurrentDir()
                        }
                        Toast.makeText(this@FileBrowserActivity, "删除失败：${e.message}", Toast.LENGTH_SHORT).show()
                    } finally {
                        dismiss()
                    }
                }
            }
        }
    }

    private fun showMoreActionsForSelection(anchor: View) {
        val items = selectedItems()
        val total = adapter.currentList.size
        if (total == 0) return
        val popup = PopupMenu(this, anchor)
        val allSelected = items.size == total
        popup.menu.add(if (allSelected) "取消全选" else "全选")
        val singleDir = items.size == 1 && items[0].isDirectory
        val pinLabel = if (singleDir && !vm.pickerMode) {
            if (isPathPinned(items[0].path)) "取消首页固定" else "固定到首页"
        } else null
        if (pinLabel != null) {
            popup.menu.add(pinLabel)
        }
        if (items.isNotEmpty()) {
            popup.menu.add("分享")
            val singleArchive = items.size == 1 && !items[0].isDirectory && ArchiveFormat.detect(items[0].name) != null
            if (singleArchive) popup.menu.add("解压") else popup.menu.add("压缩为 zip")
            popup.menu.add("打开方式")
            val singleNonTextFile = items.size == 1 && !items[0].isDirectory && items[0].kind != FileKind.TEXT
            if (singleNonTextFile) popup.menu.add("以文本方式打开")
            popup.menu.add("属性")
        }
        popup.setOnMenuItemClickListener {
            when (it.title) {
                "全选" -> { adapter.selectAll(); syncSelectionToViewModel(); updateToolbarTitle() }
                "取消全选" -> { adapter.deselectAll(); syncSelectionToViewModel(); updateToolbarTitle() }
                "固定到首页", "取消首页固定" -> if (singleDir) {
                    togglePinFolder(items[0].path, items[0].name)
                    exitSelectionMode()
                }
                "分享" -> shareItems(items)
                "解压" -> if (items.size == 1 && !items[0].isDirectory) extractArchiveItem(items[0])
                "压缩为 zip" -> compressItems(items)
                "打开方式" -> if (items.size == 1) openWithSystemApp(items[0])
                "以文本方式打开" -> if (items.size == 1 && !items[0].isDirectory) openAsText(items[0])
                "属性" -> if (items.size == 1) showProperties(items[0])
                else Toast.makeText(this, "请只选择一项查看属性", Toast.LENGTH_SHORT).show()
            }
            true
        }
        popup.show()
    }

    private fun isPathPinned(path: String): Boolean {
        val key = Triple(
            vm.isRemote,
            if (vm.isRemote) vm.connectionId else -1L,
            PinnedFolderEntity.normalizePath(path)
        )
        return pinnedFoldersByKey.containsKey(key)
    }

    private fun togglePinFolder(path: String, defaultName: String) {
        val normPath = PinnedFolderEntity.normalizePath(path)
        val connId = if (vm.isRemote) vm.connectionId else -1L
        val key = Triple(vm.isRemote, connId, normPath)
        val existing = pinnedFoldersByKey[key]
        val appCtx = applicationContext
        lifecycleScope.launch {
            if (existing != null) {
                withContext(Dispatchers.IO) {
                    AppDatabase.get(appCtx).pinnedFolderDao().deleteById(existing.id)
                    FolderSortPrefs.clearScope(appCtx, FolderSortPrefs.scopeKey(vm.isRemote, connId, normPath))
                }
                Toast.makeText(this@FileBrowserActivity, "已从首页快速访问取消固定", Toast.LENGTH_SHORT).show()
            } else {
                val title = defaultName.trim().ifBlank { PinnedFolderEntity.defaultTitle(normPath) }
                val insertedId = withContext(Dispatchers.IO) {
                    AppDatabase.get(appCtx).pinnedFolderDao().insert(
                        PinnedFolderEntity(
                            title = title,
                            isRemote = vm.isRemote,
                            connectionId = connId,
                            path = normPath
                        )
                    )
                }
                val msg = if (insertedId != -1L) "已固定「$title」到首页快速访问" else "该目录已在首页快速访问中"
                Toast.makeText(this@FileBrowserActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showBrokenPinnedShortcutDialog(pinnedId: Long, path: String, detail: String) {
        if (isFinishing || isDestroyed) return
        val dirName = PinnedFolderEntity.defaultTitle(path)
        MaterialAlertDialogBuilder(this)
            .setTitle("无法打开快捷目录")
            .setMessage("目录「$dirName」无法打开。\n$detail")
            .setPositiveButton("移除快捷方式") { _, _ ->
                val appCtx = applicationContext
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        AppDatabase.get(appCtx).pinnedFolderDao().deleteById(pinnedId)
                    }
                    Toast.makeText(this@FileBrowserActivity, "已移除失效快捷方式", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            .setNeutralButton("返回根目录") { _, _ ->
                vm.pinnedEntryPath = null
                vm.currentPath = vm.rootPath
                loadCurrentDir()
            }
            .setNegativeButton("关闭") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun openAsText(item: FileItem) {
        val intent = Intent(this, TextEditorActivity::class.java).apply {
            putExtra("isRemote", vm.isRemote)
            putExtra("connectionId", vm.connectionId)
            putExtra("path", item.path)
            putExtra("fileName", item.name)
            putExtra("itemSize", item.size)
            putExtra("itemModifiedAt", item.modifiedAt)
        }
        textEditorLauncher.launch(intent)
    }

    private fun shareItems(items: List<FileItem>) {
        if (vm.isRemote) {
            Toast.makeText(this, "远程文件请先下载到本地后再分享", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uris = ArrayList<Uri>()
            items.filter { !it.isDirectory }.forEach {
                uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", File(it.path)))
            }
            if (uris.isEmpty()) {
                Toast.makeText(this, "请选择文件进行分享（不支持直接分享空文件夹）", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0])
                else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享"))
        } catch (e: Exception) {
            Toast.makeText(this, "无法分享该文件：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun extractArchiveItem(item: FileItem) {
        if (vm.isRemote) {
            Toast.makeText(this, "暂只支持解压本地文件", Toast.LENGTH_SHORT).show()
            return
        }
        val format = ArchiveFormat.detect(item.name) ?: run {
            Toast.makeText(this, "暂不支持解压这种压缩格式", Toast.LENGTH_SHORT).show()
            return
        }
        val archiveFile = File(item.path)
        val defaultDir = ArchiveOperationsHelper.suggestExtractDir(archiveFile, format)
        if (defaultDir.exists() && defaultDir.isDirectory && (defaultDir.list()?.isNotEmpty() == true)) {
            val uniqueDir = ArchiveOperationsHelper.nextUniqueExtractDir(defaultDir)
            MaterialAlertDialogBuilder(this)
                .setTitle("目标文件夹已存在")
                .setMessage("目录「${defaultDir.name}」已存在且非空，请选择解压方式：")
                .setPositiveButton("解压到 ${uniqueDir.name}") { _, _ ->
                    runExtractArchive(archiveFile, format, uniqueDir)
                }
                .setNeutralButton("合并并覆盖") { _, _ ->
                    runExtractArchive(archiveFile, format, defaultDir)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val targetDir = if (defaultDir.exists() && !defaultDir.isDirectory) {
            ArchiveOperationsHelper.nextUniqueExtractDir(defaultDir)
        } else {
            defaultDir
        }
        runExtractArchive(archiveFile, format, targetDir)
    }

    private fun runExtractArchive(archiveFile: File, format: ArchiveFormat, destDir: File) {
        var extractJob: Job? = null
        showCancellableProgressDialog(
            title = "正在解压…",
            initialMessage = "准备解压到 ${destDir.name}…",
            cancelLabel = "取消",
            onCancel = { extractJob?.cancel() }
        ) { updateMessage, dismiss ->
            extractJob = lifecycleScope.launch {
                try {
                    val destRoot = withContext(Dispatchers.IO) {
                        ArchiveOperationsHelper.extractArchive(
                            archiveSrc = archiveFile,
                            format = format,
                            explicitDestDir = destDir
                        ) { entryName, count ->
                            runOnUiThread {
                                updateMessage("已解压 $count 项：$entryName")
                            }
                        }
                    }
                    DirectoryListingCache.invalidatePathAndDescendants(false, -1L, vm.currentPath)
                    exitSelectionMode()
                    loadCurrentDir()
                    Toast.makeText(this@FileBrowserActivity, "已解压到：${destRoot.name}", Toast.LENGTH_SHORT).show()
                } catch (_: CancellationException) {
                    DirectoryListingCache.invalidatePathAndDescendants(false, -1L, vm.currentPath)
                    loadCurrentDir()
                    Toast.makeText(this@FileBrowserActivity, "已取消解压", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@FileBrowserActivity, "解压失败：${e.message}", Toast.LENGTH_SHORT).show()
                } finally {
                    dismiss()
                }
            }
        }
    }

    private fun compressItems(items: List<FileItem>) {
        if (vm.isRemote) {
            Toast.makeText(this, "暂只支持压缩本地文件", Toast.LENGTH_SHORT).show()
            return
        }
        val defaultName = if (items.size == 1) {
            val single = items[0]
            val stem = if (single.isDirectory) single.name else single.name.substringBeforeLast('.').ifBlank { single.name }
            "$stem.zip"
        } else {
            "archive_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())}.zip"
        }
        BrowserDialogsHelper.showInputDialog(
            activity = this,
            title = "压缩为 ZIP",
            hint = "压缩包名称",
            initialText = defaultName,
            positiveLabel = "压缩"
        ) { requestedName ->
            var compressJob: Job? = null
            showCancellableProgressDialog(
                title = "正在压缩…",
                initialMessage = "准备中…",
                cancelLabel = "取消",
                onCancel = { compressJob?.cancel() }
            ) { updateMessage, dismiss ->
                compressJob = lifecycleScope.launch {
                    try {
                        val zipFile = withContext(Dispatchers.IO) {
                            ArchiveOperationsHelper.compressToZip(
                                items = items,
                                destDirPath = vm.currentPath,
                                requestedZipName = requestedName
                            ) { fileName, count ->
                                runOnUiThread {
                                    updateMessage("已压缩 $count 项：$fileName")
                                }
                            }
                        }
                        DirectoryListingCache.invalidatePathAndDescendants(false, -1L, vm.currentPath)
                        exitSelectionMode()
                        loadCurrentDir()
                        Toast.makeText(this@FileBrowserActivity, "已压缩为：${zipFile.name}", Toast.LENGTH_SHORT).show()
                    } catch (_: CancellationException) {
                        DirectoryListingCache.invalidatePathAndDescendants(false, -1L, vm.currentPath)
                        loadCurrentDir()
                        Toast.makeText(this@FileBrowserActivity, "已取消压缩", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Toast.makeText(this@FileBrowserActivity, "压缩失败：${e.message}", Toast.LENGTH_SHORT).show()
                    } finally {
                        dismiss()
                    }
                }
            }
        }
    }

    private fun showProperties(item: FileItem) {
        val intent = Intent(this, PropertiesActivity::class.java).apply {
            putExtra("name", item.name)
            putExtra("path", item.path)
            putExtra("size", item.size)
            putExtra("modifiedAt", item.modifiedAt)
            putExtra("isDirectory", item.isDirectory)
            putExtra("isRemote", item.isRemote)
            putExtra("connectionId", vm.connectionId)
        }
        startActivity(intent)
    }

    private fun confirmPick() {
        val result = Intent().apply {
            putExtra(EXTRA_PICKED_PATH, vm.currentPath)
            putExtra(EXTRA_IS_REMOTE, vm.isRemote)
            putExtra(EXTRA_CONNECTION_ID, vm.connectionId)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun showCancellableProgressDialog(
        title: String,
        initialMessage: String,
        cancelLabel: String = "取消",
        onCancel: () -> Unit,
        action: (updateMessage: (String) -> Unit, dismiss: () -> Unit) -> Unit
    ) {
        activeModalDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(initialMessage)
            .setCancelable(false)
            .setNegativeButton(cancelLabel) { _, _ -> onCancel() }
            .create()
        activeModalDialog = dialog
        dialog.show()
        action(
            { msg ->
                if (!isFinishing && !isDestroyed && dialog.isShowing) {
                    dialog.setMessage(msg)
                }
            },
            {
                if (activeModalDialog === dialog) activeModalDialog = null
                if (dialog.isShowing) runCatching { dialog.dismiss() }
            }
        )
    }

    companion object {
        const val EXTRA_IS_REMOTE = "isRemote"
        const val EXTRA_CONNECTION_ID = "connectionId"
        const val EXTRA_ROOT_PATH = "rootPath"
        const val EXTRA_INITIAL_PATH = "initialPath"
        const val EXTRA_PINNED_ID = "pinnedId"
        const val EXTRA_PICKER_MODE = "pickerMode"
        const val EXTRA_PICKED_PATH = "pickedPath"

        private const val PREFS_VIEW_MODE = "browser_view_prefs"
        private const val KEY_IS_GRID_MODE = "is_grid_mode"

        fun startLocal(context: Context, initialPath: String? = null, pinnedId: Long = -1L) {
            val i = Intent(context, FileBrowserActivity::class.java)
            i.putExtra(EXTRA_IS_REMOTE, false)
            if (!initialPath.isNullOrBlank()) i.putExtra(EXTRA_INITIAL_PATH, initialPath)
            if (pinnedId > 0L) i.putExtra(EXTRA_PINNED_ID, pinnedId)
            context.startActivity(i)
        }

        fun startRemote(
            context: Context,
            connectionId: Long,
            rootPath: String,
            initialPath: String? = null,
            pinnedId: Long = -1L
        ) {
            val i = Intent(context, FileBrowserActivity::class.java)
            i.putExtra(EXTRA_IS_REMOTE, true)
            i.putExtra(EXTRA_CONNECTION_ID, connectionId)
            i.putExtra(EXTRA_ROOT_PATH, rootPath)
            if (!initialPath.isNullOrBlank()) i.putExtra(EXTRA_INITIAL_PATH, initialPath)
            if (pinnedId > 0L) i.putExtra(EXTRA_PINNED_ID, pinnedId)
            context.startActivity(i)
        }

        fun pickerIntent(context: Context, isRemote: Boolean, connectionId: Long, rootPath: String): Intent {
            return Intent(context, FileBrowserActivity::class.java).apply {
                putExtra(EXTRA_IS_REMOTE, isRemote)
                putExtra(EXTRA_CONNECTION_ID, connectionId)
                putExtra(EXTRA_ROOT_PATH, rootPath)
                putExtra(EXTRA_PICKER_MODE, true)
            }
        }
    }
}

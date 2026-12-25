package com.cloudsync.backup.ui.viewer

import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import android.util.LruCache
import java.util.concurrent.atomic.AtomicLong
import com.cloudsync.backup.R
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.databinding.ActivityImageViewerBinding
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.util.ViewerClientResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ImageViewerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityImageViewerBinding
    private lateinit var pagerAdapter: ImagePagerAdapter
    private var hostPromptShowing = false
    private var dedicatedClient: StorageClient? = null

    private val downloadedTempFiles = java.util.Collections.synchronizedSet(mutableSetOf<File>())
    private val filesInUseForThumb = mutableSetOf<File>()
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityImageViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            forceLightBarsOff = true
        )

        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val connectionId = intent.getLongExtra(EXTRA_CONNECTION_ID, -1L)
        val sessionId = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
        val sessionItems = if (sessionId > 0L) getSession(sessionId) else null

        val items: List<FileItem> = when {
            !sessionItems.isNullOrEmpty() -> sessionItems
            else -> {
                val paths = intent.getStringArrayListExtra(EXTRA_PATHS)
                    ?: arrayListOf(intent.getStringExtra("path") ?: "")
                val names = intent.getStringArrayListExtra(EXTRA_NAMES)
                    ?: arrayListOf(intent.getStringExtra("fileName") ?: "图片")
                val sizes = intent.getLongArrayExtra(EXTRA_SIZES)
                    ?: longArrayOf(intent.getLongExtra("itemSize", 0L))
                val modified = intent.getLongArrayExtra(EXTRA_MODIFIED)
                    ?: longArrayOf(intent.getLongExtra("itemModifiedAt", 0L))
                paths.mapIndexed { idx, p ->
                    FileItem(
                        name = names.getOrElse(idx) { "图片" },
                        path = p,
                        isDirectory = false,
                        size = sizes.getOrElse(idx) { 0L },
                        modifiedAt = modified.getOrElse(idx) { 0L },
                        isRemote = isRemote
                    )
                }
            }
        }
        val initialIndex = savedInstanceState?.getInt("currentIndex")
            ?: intent.getIntExtra(EXTRA_START_INDEX, 0)
        val startIndex = initialIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.title = items.getOrNull(startIndex)?.name ?: "图片"
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        pagerAdapter = ImagePagerAdapter(isRemote, connectionId, items)
        binding.pagerImages.adapter = pagerAdapter
        binding.pagerImages.setCurrentItem(startIndex, false)
        binding.pagerImages.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                binding.toolbar.title = items.getOrNull(position)?.name ?: "图片"
            }
        })

        if (!isRemote) return
        resolveRemoteClient(connectionId)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::binding.isInitialized) {
            outState.putInt("currentIndex", binding.pagerImages.currentItem)
        }
    }

    private fun resolveRemoteClient(connectionId: Long) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val prev = dedicatedClient
                dedicatedClient = null
                val fresh = withContext(Dispatchers.IO) {
                    if (prev != null) runCatching { prev.close() }
                    ViewerClientResolver.createDedicated(this@ImageViewerActivity, true, connectionId)
                }
                if (isFinishing || isDestroyed) {
                    withContext(Dispatchers.IO) { runCatching { fresh.close() } }
                    return@launch
                }
                dedicatedClient = fresh
                pagerAdapter.remoteClient = fresh
                pagerAdapter.notifyDataSetChanged()
            } catch (e: Exception) {
                Toast.makeText(this@ImageViewerActivity, "加载失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun triggerThumbnailCache(
        connectionId: Long,
        item: FileItem,
        sourceFile: File,
        isTempFile: Boolean
    ) {
        if (isTempFile) {
            synchronized(downloadedTempFiles) {
                if (destroyed) return
                filesInUseForThumb.add(sourceFile)
            }
        }
        val appCtx = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                RemoteFileCacheManager.cacheThumbnailIfEnabled(appCtx, connectionId, item, sourceFile)
            } catch (_: Exception) {
            } finally {
                if (isTempFile) {
                    var shouldDelete = false
                    synchronized(downloadedTempFiles) {
                        filesInUseForThumb.remove(sourceFile)
                        if (destroyed && downloadedTempFiles.remove(sourceFile)) {
                            shouldDelete = true
                        }
                    }
                    if (shouldDelete) {
                        runCatching { sourceFile.delete() }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val toClose = dedicatedClient
        dedicatedClient = null
        pagerAdapter.remoteClient = null
        if (toClose != null) {
            // Force-close dedicated SFTP/HTTP client off the main thread so backing out mid-download
            // immediately aborts any blocked read without ever stalling FileBrowserActivity.
            CoroutineScope(Dispatchers.IO).launch { runCatching { toClose.close() } }
        }
        val toDelete = mutableListOf<File>()
        synchronized(downloadedTempFiles) {
            destroyed = true
            val iter = downloadedTempFiles.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                if (f !in filesInUseForThumb) {
                    toDelete.add(f)
                    iter.remove()
                }
            }
        }
        toDelete.forEach { runCatching { it.delete() } }
    }

    private inner class ImagePagerAdapter(
        private val isRemote: Boolean,
        private val connectionId: Long,
        private val items: List<FileItem>
    ) : RecyclerView.Adapter<ImagePagerAdapter.PageVH>() {

        var remoteClient: StorageClient? = null

        inner class PageVH(view: View) : RecyclerView.ViewHolder(view) {
            val imageView: ZoomableImageView = view.findViewById(R.id.imageView)
            val progress: ProgressBar = view.findViewById(R.id.pageProgressBar)
            var loadJob: Job? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_image_page, parent, false)
            return PageVH(view)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            holder.loadJob?.cancel()
            val item = items[position]
            if (!isRemote) {
                loadInto(holder, File(item.path), item)
                return
            }
            val c = remoteClient
            holder.progress.visibility = View.VISIBLE
            // Scoped to lifecycleScope so closing the Activity cancels in-flight downloads cleanly.
            holder.loadJob = lifecycleScope.launch {
                try {
                    val cached = withContext(Dispatchers.IO) {
                        RemoteFileCacheManager.getExistingCachedFile(this@ImageViewerActivity, connectionId, item)
                    }
                    if (cached != null) {
                        if (!isFinishing && !isDestroyed && holder.bindingAdapterPosition == position) {
                            loadInto(holder, cached, item)
                        }
                        if (RemoteFileCacheManager.existingThumbnail(this@ImageViewerActivity, connectionId, item.path) == null) {
                            triggerThumbnailCache(connectionId, item, cached, isTempFile = false)
                        }
                        return@launch
                    }
                    if (c == null) return@launch
                    val result = withContext(Dispatchers.IO) {
                        RemoteFileCacheManager.getOrDownloadFile(this@ImageViewerActivity, connectionId, item, c)
                    }
                    if (!result.isPersistentCache) {
                        synchronized(downloadedTempFiles) {
                            downloadedTempFiles.add(result.file)
                        }
                    }
                    if (!isFinishing && !isDestroyed && holder.bindingAdapterPosition == position) {
                        loadInto(holder, result.file, item)
                    }
                    triggerThumbnailCache(connectionId, item, result.file, isTempFile = !result.isPersistentCache)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: SftpUntrustedHostException) {
                    holder.progress.visibility = View.GONE
                    if (!hostPromptShowing) {
                        hostPromptShowing = true
                        SftpHostKeyDialogHelper.showTrustPrompt(
                            activity = this@ImageViewerActivity,
                            err = e,
                            connectionId = connectionId,
                            onTrusted = {
                                hostPromptShowing = false
                                resolveRemoteClient(connectionId)
                            },
                            onRejected = {
                                hostPromptShowing = false
                                finish()
                            }
                        )
                    }
                } catch (e: Exception) {
                    holder.progress.visibility = View.GONE
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@ImageViewerActivity, "加载失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        override fun onViewRecycled(holder: PageVH) {
            super.onViewRecycled(holder)
            holder.loadJob?.cancel()
            holder.loadJob = null
            if (!isFinishing && !isDestroyed) {
                Glide.with(this@ImageViewerActivity).clear(holder.imageView)
            }
        }

        private fun loadInto(holder: PageVH, model: Any, item: FileItem) {
            if (isFinishing || isDestroyed) return
            Glide.with(this@ImageViewerActivity)
                .load(model)
                .signature(ObjectKey("${item.modifiedAt}_${item.size}"))
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?, model: Any?, target: Target<Drawable>, isFirstResource: Boolean
                    ): Boolean {
                        holder.progress.visibility = View.GONE
                        Toast.makeText(this@ImageViewerActivity, "加载失败：${e?.message}", Toast.LENGTH_SHORT).show()
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable, model: Any, target: Target<Drawable>?,
                        dataSource: DataSource, isFirstResource: Boolean
                    ): Boolean {
                        holder.progress.visibility = View.GONE
                        return false
                    }
                })
                .into(holder.imageView)
        }

        override fun getItemCount() = items.size
    }

    companion object {
        const val EXTRA_IS_REMOTE = "isRemote"
        const val EXTRA_CONNECTION_ID = "connectionId"
        const val EXTRA_SESSION_ID = "sessionId"
        const val EXTRA_PATHS = "paths"
        const val EXTRA_NAMES = "names"
        const val EXTRA_START_INDEX = "startIndex"
        const val EXTRA_SIZES = "sizes"
        const val EXTRA_MODIFIED = "modified"

        private val nextSessionId = AtomicLong(1L)
        private val sessionStore = LruCache<Long, List<FileItem>>(4)

        fun putSession(items: List<FileItem>): Long {
            val id = nextSessionId.getAndIncrement()
            sessionStore.put(id, items.toList())
            return id
        }

        fun getSession(id: Long): List<FileItem>? = sessionStore.get(id)
    }
}

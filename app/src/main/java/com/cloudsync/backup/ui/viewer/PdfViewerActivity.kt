package com.cloudsync.backup.ui.viewer

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.DisplayMetrics
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.cloudsync.backup.R
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.databinding.ActivityPdfViewerBinding
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.util.ViewerClientResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class PdfViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPdfViewerBinding
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var downloadedTempFile: File? = null
    @Volatile
    private var activeDedicatedClient: StorageClient? = null

    private val renderLock = Mutex()
    private lateinit var pagerAdapter: PdfPagerAdapter
    private var initialPage = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPdfViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.pagerPdf
        )
        initialPage = savedInstanceState?.getInt("currentPage", 0) ?: 0

        val isRemote = intent.getBooleanExtra("isRemote", false)
        val connectionId = intent.getLongExtra("connectionId", -1L)
        val path = intent.getStringExtra("path") ?: ""
        val fileName = intent.getStringExtra("fileName") ?: "PDF"
        val itemSize = intent.getLongExtra("itemSize", 0L)
        val itemModifiedAt = intent.getLongExtra("itemModifiedAt", 0L)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.title = fileName
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        openPdf(isRemote, connectionId, path, fileName, itemSize, itemModifiedAt)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::binding.isInitialized) {
            outState.putInt("currentPage", binding.pagerPdf.currentItem)
        }
    }

    private fun openPdf(
        isRemote: Boolean,
        connectionId: Long,
        path: String,
        fileName: String,
        itemSize: Long,
        itemModifiedAt: Long
    ) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            var dedicatedClient: StorageClient? = null
            try {
                val localFile = withContext(Dispatchers.IO) {
                    if (!isRemote) {
                        File(path)
                    } else {
                        val item = FileItem(fileName, path, false, itemSize, itemModifiedAt, true)
                        RemoteFileCacheManager.getExistingCachedFile(this@PdfViewerActivity, connectionId, item)
                            ?: run {
                                val c = ViewerClientResolver.createDedicated(this@PdfViewerActivity, true, connectionId)
                                dedicatedClient = c
                                activeDedicatedClient = c
                                var lastPct = -1
                                val result = RemoteFileCacheManager.getOrDownloadFile(
                                    context = this@PdfViewerActivity,
                                    connectionId = connectionId,
                                    item = item,
                                    client = c
                                ) { read, total ->
                                    val pct = if (total > 0L) ((read * 100L) / total).toInt().coerceIn(0, 100) else -1
                                    if (pct >= 0 && pct != lastPct) {
                                        lastPct = pct
                                        runOnUiThread {
                                            if (!isFinishing && !isDestroyed) binding.toolbar.subtitle = "加载中 $pct%"
                                        }
                                    }
                                }
                                if (!result.isPersistentCache) downloadedTempFile = result.file
                                result.file
                            }
                    }
                }

                val opened = withContext(Dispatchers.IO) {
                    val descriptor = ParcelFileDescriptor.open(localFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    pfd = descriptor
                    PdfRenderer(descriptor)
                }
                renderer = opened

                pagerAdapter = PdfPagerAdapter(opened.pageCount)
                binding.pagerPdf.adapter = pagerAdapter
                val startPage = initialPage.coerceIn(0, (opened.pageCount - 1).coerceAtLeast(0))
                if (startPage > 0) {
                    binding.pagerPdf.setCurrentItem(startPage, false)
                }
                updatePageIndicator(startPage, opened.pageCount)
                binding.pagerPdf.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageSelected(position: Int) {
                        updatePageIndicator(position, opened.pageCount)
                    }
                })
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: SftpUntrustedHostException) {
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@PdfViewerActivity,
                    err = e,
                    connectionId = connectionId,
                    onTrusted = { openPdf(isRemote, connectionId, path, fileName, itemSize, itemModifiedAt) },
                    onRejected = { finish() }
                )
            } catch (_: SecurityException) {
                Toast.makeText(this@PdfViewerActivity, "该 PDF 文件受密码保护，暂不支持直接预览", Toast.LENGTH_LONG).show()
                finish()
            } catch (e: Exception) {
                Toast.makeText(this@PdfViewerActivity, "打开失败：${e.message}", Toast.LENGTH_SHORT).show()
                finish()
            } finally {
                val toClose = dedicatedClient
                if (activeDedicatedClient === toClose) activeDedicatedClient = null
                if (toClose != null) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { toClose.close() } }
                }
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun updatePageIndicator(position: Int, pageCount: Int) {
        binding.toolbar.subtitle = if (pageCount > 0) "第 ${position + 1} / $pageCount 页" else null
    }

    private inner class PdfPagerAdapter(private val pageCount: Int) :
        RecyclerView.Adapter<PdfPagerAdapter.PageVH>() {

        inner class PageVH(view: View) : RecyclerView.ViewHolder(view) {
            val imageView: ZoomableImageView = view.findViewById(R.id.imageView)
            val progress: ProgressBar = view.findViewById(R.id.pageProgressBar)
            var renderJob: Job? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_pdf_page, parent, false)
            return PageVH(view)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            holder.renderJob?.cancel()
            holder.imageView.setImageBitmap(null)
            holder.progress.visibility = View.VISIBLE
            holder.renderJob = lifecycleScope.launch {
                try {
                    val bitmap = renderPage(position)
                    if (holder.bindingAdapterPosition == position) {
                        holder.imageView.setImageBitmap(bitmap)
                        holder.progress.visibility = View.GONE
                    } else {
                        bitmap.recycle()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    holder.progress.visibility = View.GONE
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@PdfViewerActivity, "第 ${position + 1} 页渲染失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        override fun onViewRecycled(holder: PageVH) {
            super.onViewRecycled(holder)
            holder.renderJob?.cancel()
            holder.renderJob = null
            holder.imageView.setImageBitmap(null)
        }

        override fun getItemCount() = pageCount

        private suspend fun renderPage(index: Int): Bitmap = withContext(Dispatchers.IO) {
            renderLock.withLock {
                val r = renderer ?: throw IllegalStateException("PDF 已关闭")
                val metrics: DisplayMetrics = resources.displayMetrics
                r.openPage(index).use { page ->
                    // Clamp dimensions within OpenGL/Canvas hardware bitmap texture bounds (4096px)
                    // so long stitched receipt/infographic PDFs never crash with Canvas / OOM errors.
                    val maxDim = 4096
                    val desiredWidth = metrics.widthPixels.coerceIn(1, maxDim)
                    val pageW = page.width.coerceAtLeast(1)
                    val pageH = page.height.coerceAtLeast(1)
                    var scale = desiredWidth.toFloat() / pageW.toFloat()
                    if (pageH * scale > maxDim) {
                        scale = maxDim.toFloat() / pageH.toFloat()
                    }
                    val targetWidth = (pageW * scale).toInt().coerceIn(1, maxDim)
                    val targetHeight = (pageH * scale).toInt().coerceIn(1, maxDim)
                    val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val toClose = activeDedicatedClient
        activeDedicatedClient = null
        if (toClose != null) {
            CoroutineScope(Dispatchers.IO).launch { runCatching { toClose.close() } }
        }
        try { renderer?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        downloadedTempFile?.let { runCatching { it.delete() } }
    }
}

package com.cloudsync.backup.ui.viewer

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.cloudsync.backup.data.cache.MediaStreamCache
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.data.storage.WebDavStorageClient
import com.cloudsync.backup.databinding.ActivityVideoPlayerBinding
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.util.FileUtils
import com.cloudsync.backup.util.ViewerClientResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityVideoPlayerBinding
    private var player: ExoPlayer? = null
    private var downloadedTempFile: File? = null
    private var streamCacheConnectionId: Long? = null
    @Volatile
    private var activeDedicatedClient: StorageClient? = null
    private var savedPositionMs: Long = 0L
    private var savedPlayWhenReady: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            forceLightBarsOff = true
        )
        savedPositionMs = savedInstanceState?.getLong("playbackPos", 0L) ?: 0L
        savedPlayWhenReady = savedInstanceState?.getBoolean("playWhenReady", true) ?: true

        val isRemote = intent.getBooleanExtra("isRemote", false)
        val connectionId = intent.getLongExtra("connectionId", -1L)
        val path = intent.getStringExtra("path") ?: ""
        val fileName = intent.getStringExtra("fileName") ?: "视频"
        val itemSize = intent.getLongExtra("itemSize", 0L)
        val itemModifiedAt = intent.getLongExtra("itemModifiedAt", 0L)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.title = fileName
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        if (!isRemote) {
            binding.progressBar.visibility = View.VISIBLE
            preparePlayer(MediaItem.fromUri(Uri.fromFile(File(path))), isLocal = true, authHeader = null)
            return
        }

        loadRemoteVideo(connectionId, path, fileName, itemSize, itemModifiedAt, forceDownloadFallback = false)
    }

    private fun loadRemoteVideo(
        connectionId: Long,
        path: String,
        fileName: String,
        itemSize: Long,
        itemModifiedAt: Long,
        forceDownloadFallback: Boolean
    ) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            var dedicatedClient: StorageClient? = null
            try {
                val item = FileItem(fileName, path, false, itemSize, itemModifiedAt, true)

                // 1. If already cached on disk and up-to-date, play locally in 0ms!
                val cachedLocal = withContext(Dispatchers.IO) {
                    RemoteFileCacheManager.getExistingCachedFile(this@VideoPlayerActivity, connectionId, item)
                }
                if (cachedLocal != null) {
                    binding.toolbar.title = fileName
                    preparePlayer(MediaItem.fromUri(Uri.fromFile(cachedLocal)), isLocal = true, authHeader = null)
                    return@launch
                }

                val sharedClient = withContext(Dispatchers.IO) {
                    ViewerClientResolver.resolveShared(this@VideoPlayerActivity, true, connectionId)
                }
                val videoCacheCapBytes = withContext(Dispatchers.IO) {
                    RemoteFileCacheManager.getStreamCacheCapBytes(this@VideoPlayerActivity, connectionId, FileKind.VIDEO)
                }

                // 2. Always prefer instant HTTP Range streaming on S3 / WebDAV with ExoPlayer SimpleCache
                // progressive chunk caching — only watched chunks are cached, and exiting stops immediately.
                val streamUrl = if (forceDownloadFallback) {
                    null
                } else {
                    withContext(Dispatchers.IO) { sharedClient.getStreamableUrl(path) }
                }
                if (streamUrl != null) {
                    val authHeader = (sharedClient as? WebDavStorageClient)?.basicAuthHeader()
                    var streamCache: Cache? = null
                    if (videoCacheCapBytes != null) {
                        streamCache = MediaStreamCache.acquireForPlayback(
                            applicationContext,
                            connectionId,
                            FileKind.VIDEO,
                            videoCacheCapBytes
                        )
                        if (isFinishing || isDestroyed) {
                            MediaStreamCache.releasePlaybackRef(connectionId, FileKind.VIDEO)
                            return@launch
                        }
                        streamCacheConnectionId = connectionId
                    }
                    val mediaItem = MediaItem.Builder()
                        .setUri(streamUrl)
                        .apply {
                            if (streamCache != null) {
                                setCustomCacheKey(
                                    MediaStreamCache.buildCacheKey(connectionId, path, itemSize, itemModifiedAt)
                                )
                            }
                        }
                        .build()
                    preparePlayer(
                        item = mediaItem,
                        isLocal = false,
                        authHeader = authHeader,
                        streamCache = streamCache,
                        onStreamErrorFallback = {
                            releasePlayerAndStreamCache()
                            loadRemoteVideo(
                                connectionId, path, fileName, itemSize, itemModifiedAt,
                                forceDownloadFallback = true
                            )
                        }
                    )
                    return@launch
                }

                // 3. Protocols without direct HTTP streaming (e.g. SFTP): download via a dedicated client
                // with live progress so backing out never blocks FileBrowserActivity.
                val clientForDownload = withContext(Dispatchers.IO) {
                    ViewerClientResolver.createDedicated(this@VideoPlayerActivity, true, connectionId)
                }
                dedicatedClient = clientForDownload
                activeDedicatedClient = clientForDownload
                var lastPct = -1
                val result = withContext(Dispatchers.IO) {
                    RemoteFileCacheManager.getOrDownloadFile(
                        context = this@VideoPlayerActivity,
                        connectionId = connectionId,
                        item = item,
                        client = clientForDownload
                    ) { read, total ->
                        val pct = if (total > 0L) ((read * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    binding.toolbar.title = if (pct >= 0) {
                                        "$fileName · 缓冲 $pct%"
                                    } else {
                                        "$fileName · 已缓冲 ${FileUtils.formatSize(read)}"
                                    }
                                }
                            }
                        }
                    }
                }
                binding.toolbar.title = fileName
                if (!result.isPersistentCache) downloadedTempFile = result.file
                preparePlayer(MediaItem.fromUri(Uri.fromFile(result.file)), isLocal = true, authHeader = null)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: SftpUntrustedHostException) {
                binding.progressBar.visibility = View.GONE
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@VideoPlayerActivity,
                    err = e,
                    connectionId = connectionId,
                    onTrusted = {
                        loadRemoteVideo(connectionId, path, fileName, itemSize, itemModifiedAt, forceDownloadFallback)
                    },
                    onRejected = { finish() }
                )
            } catch (e: Exception) {
                binding.progressBar.visibility = View.GONE
                binding.toolbar.title = fileName
                Toast.makeText(this@VideoPlayerActivity, "播放失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                val toClose = dedicatedClient
                if (activeDedicatedClient === toClose) activeDedicatedClient = null
                if (toClose != null) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { toClose.close() } }
                }
            }
        }
    }

    private fun preparePlayer(
        item: MediaItem,
        isLocal: Boolean,
        authHeader: String?,
        streamCache: Cache? = null,
        onStreamErrorFallback: (() -> Unit)? = null
    ) {
        val dataSourceFactory: DataSource.Factory = if (isLocal) {
            DefaultDataSource.Factory(this)
        } else {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
                .apply {
                    if (authHeader != null) setDefaultRequestProperties(mapOf("Authorization" to authHeader))
                }
            if (streamCache != null) {
                val cacheSinkFactory = CacheDataSink.Factory()
                    .setCache(streamCache)
                    .setFragmentSize(MediaStreamCache.FRAGMENT_SIZE_BYTES)
                CacheDataSource.Factory()
                    .setCache(streamCache)
                    .setUpstreamDataSourceFactory(httpFactory)
                    .setCacheWriteDataSinkFactory(cacheSinkFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            } else {
                DefaultDataSource.Factory(this, httpFactory)
            }
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        var readyTriggered = false
        player = ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory).build().also { exo ->
            binding.playerView.player = exo
            exo.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY || playbackState == Player.STATE_IDLE) {
                        binding.progressBar.visibility = View.GONE
                    }
                    if (playbackState == Player.STATE_READY && !readyTriggered) {
                        readyTriggered = true
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!readyTriggered && onStreamErrorFallback != null) {
                        onStreamErrorFallback.invoke()
                        return
                    }
                    binding.progressBar.visibility = View.GONE
                    Toast.makeText(this@VideoPlayerActivity, "播放失败：${error.message}", Toast.LENGTH_SHORT).show()
                }
            })
            exo.setMediaItem(item)
            if (savedPositionMs > 0L) {
                exo.seekTo(savedPositionMs)
            }
            exo.prepare()
            exo.playWhenReady = savedPlayWhenReady
        }
    }

    private fun releasePlayerAndStreamCache() {
        player?.release()
        player = null
        val connId = streamCacheConnectionId
        streamCacheConnectionId = null
        if (connId != null) {
            MediaStreamCache.releasePlaybackRef(connId, FileKind.VIDEO)
            val appCtx = applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { RemoteFileCacheManager.enforceCurrentCap(appCtx, connId) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.let {
            outState.putLong("playbackPos", it.currentPosition.coerceAtLeast(0L))
            outState.putBoolean("playWhenReady", it.playWhenReady)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isFinishing) {
            // Immediately sever upstream HTTP reads as soon as the user navigates back.
            releasePlayerAndStreamCache()
        } else {
            player?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val toClose = activeDedicatedClient
        activeDedicatedClient = null
        if (toClose != null) {
            CoroutineScope(Dispatchers.IO).launch { runCatching { toClose.close() } }
        }
        releasePlayerAndStreamCache()
        downloadedTempFile?.let { runCatching { it.delete() } }
    }
}

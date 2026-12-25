package com.cloudsync.backup.ui.viewer

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.SeekBar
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
import com.cloudsync.backup.R
import com.cloudsync.backup.data.cache.MediaStreamCache
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.data.storage.WebDavStorageClient
import com.cloudsync.backup.databinding.ActivityAudioPlayerBinding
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
import java.util.Locale

@OptIn(UnstableApi::class)
class AudioPlayerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAudioPlayerBinding
    private var player: ExoPlayer? = null
    private var downloadedTempFile: File? = null
    private var streamCacheConnectionId: Long? = null
    @Volatile
    private var activeDedicatedClient: StorageClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private var userSeeking = false
    private var savedPositionMs: Long = 0L
    private var savedPlayWhenReady: Boolean = true

    private val progressRunnable = object : Runnable {
        override fun run() {
            player?.let { p ->
                val dur = p.duration
                if (!userSeeking && dur > 0L) {
                    binding.seekBar.max = 1000
                    val ratio = ((p.currentPosition.coerceAtLeast(0L) * 1000L) / dur).toInt().coerceIn(0, 1000)
                    binding.seekBar.progress = ratio
                    binding.txtPosition.text = formatMs(p.currentPosition)
                    binding.txtDuration.text = formatMs(dur)
                }
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAudioPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.controlsContainer,
            forceLightBarsOff = true
        )
        savedPositionMs = savedInstanceState?.getLong("playbackPos", 0L) ?: 0L
        savedPlayWhenReady = savedInstanceState?.getBoolean("playWhenReady", true) ?: true

        val isRemote = intent.getBooleanExtra("isRemote", false)
        val connectionId = intent.getLongExtra("connectionId", -1L)
        val path = intent.getStringExtra("path") ?: ""
        val fileName = intent.getStringExtra("fileName") ?: "音频"
        val itemSize = intent.getLongExtra("itemSize", 0L)
        val itemModifiedAt = intent.getLongExtra("itemModifiedAt", 0L)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.txtTitle.text = fileName

        binding.btnPlayPause.setOnClickListener { togglePlay() }
        binding.btnForward.setOnClickListener {
            player?.let { if (it.duration > 0) it.seekTo((it.currentPosition + 10000).coerceAtMost(it.duration)) }
        }
        binding.btnRewind.setOnClickListener {
            player?.let { it.seekTo((it.currentPosition - 10000).coerceAtLeast(0)) }
        }
        binding.seekBar.max = 1000
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                player?.let { p ->
                    val dur = p.duration
                    if (dur > 0L && seekBar != null) {
                        p.seekTo((seekBar.progress.toLong() * dur) / 1000L)
                    }
                }
            }
        })

        if (!isRemote) {
            binding.progressBar.visibility = View.GONE
            preparePlayer(MediaItem.fromUri(Uri.fromFile(File(path))), isLocal = true, authHeader = null)
            return
        }

        loadRemoteAudio(connectionId, path, fileName, itemSize, itemModifiedAt, forceDownloadFallback = false)
    }

    private fun loadRemoteAudio(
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

                val cachedLocal = withContext(Dispatchers.IO) {
                    RemoteFileCacheManager.getExistingCachedFile(this@AudioPlayerActivity, connectionId, item)
                }
                if (cachedLocal != null) {
                    binding.txtTitle.text = fileName
                    preparePlayer(MediaItem.fromUri(Uri.fromFile(cachedLocal)), isLocal = true, authHeader = null)
                    return@launch
                }

                val sharedClient = withContext(Dispatchers.IO) {
                    ViewerClientResolver.resolveShared(this@AudioPlayerActivity, true, connectionId)
                }
                val audioCacheCapBytes = withContext(Dispatchers.IO) {
                    RemoteFileCacheManager.getStreamCacheCapBytes(this@AudioPlayerActivity, connectionId, FileKind.AUDIO)
                }

                val streamUrl = if (forceDownloadFallback) {
                    null
                } else {
                    withContext(Dispatchers.IO) { sharedClient.getStreamableUrl(path) }
                }
                if (streamUrl != null) {
                    val authHeader = (sharedClient as? WebDavStorageClient)?.basicAuthHeader()
                    var streamCache: Cache? = null
                    if (audioCacheCapBytes != null) {
                        streamCache = MediaStreamCache.acquireForPlayback(
                            applicationContext,
                            connectionId,
                            FileKind.AUDIO,
                            audioCacheCapBytes
                        )
                        if (isFinishing || isDestroyed) {
                            MediaStreamCache.releasePlaybackRef(connectionId, FileKind.AUDIO)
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
                            loadRemoteAudio(
                                connectionId, path, fileName, itemSize, itemModifiedAt,
                                forceDownloadFallback = true
                            )
                        }
                    )
                    return@launch
                }

                val clientForDownload = withContext(Dispatchers.IO) {
                    ViewerClientResolver.createDedicated(this@AudioPlayerActivity, true, connectionId)
                }
                dedicatedClient = clientForDownload
                activeDedicatedClient = clientForDownload
                var lastPct = -1
                val result = withContext(Dispatchers.IO) {
                    RemoteFileCacheManager.getOrDownloadFile(
                        context = this@AudioPlayerActivity,
                        connectionId = connectionId,
                        item = item,
                        client = clientForDownload
                    ) { read, total ->
                        val pct = if (total > 0L) ((read * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    binding.txtTitle.text = if (pct >= 0) {
                                        "$fileName\n缓冲中 $pct%"
                                    } else {
                                        "$fileName\n已缓冲 ${FileUtils.formatSize(read)}"
                                    }
                                }
                            }
                        }
                    }
                }
                binding.txtTitle.text = fileName
                if (!result.isPersistentCache) downloadedTempFile = result.file
                preparePlayer(MediaItem.fromUri(Uri.fromFile(result.file)), isLocal = true, authHeader = null)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: SftpUntrustedHostException) {
                binding.progressBar.visibility = View.GONE
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@AudioPlayerActivity,
                    err = e,
                    connectionId = connectionId,
                    onTrusted = {
                        loadRemoteAudio(connectionId, path, fileName, itemSize, itemModifiedAt, forceDownloadFallback)
                    },
                    onRejected = { finish() }
                )
            } catch (e: Exception) {
                binding.progressBar.visibility = View.GONE
                binding.txtTitle.text = fileName
                Toast.makeText(this@AudioPlayerActivity, "播放失败：${e.message}", Toast.LENGTH_SHORT).show()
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
            val httpDataSourceFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
                .apply {
                    if (authHeader != null) setDefaultRequestProperties(mapOf("Authorization" to authHeader))
                }
            if (streamCache != null) {
                val cacheSinkFactory = CacheDataSink.Factory()
                    .setCache(streamCache)
                    .setFragmentSize(MediaStreamCache.fragmentSizeFor(FileKind.AUDIO))
                CacheDataSource.Factory()
                    .setCache(streamCache)
                    .setUpstreamDataSourceFactory(httpDataSourceFactory)
                    .setCacheWriteDataSinkFactory(cacheSinkFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            } else {
                DefaultDataSource.Factory(this, httpDataSourceFactory)
            }
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        var readyTriggered = false
        player = ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory).build().also { exo ->
            exo.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    binding.btnPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                }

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
                    Toast.makeText(this@AudioPlayerActivity, "播放失败：${error.message}", Toast.LENGTH_SHORT).show()
                }
            })
            exo.setMediaItem(item)
            if (savedPositionMs > 0L) {
                exo.seekTo(savedPositionMs)
            }
            exo.prepare()
            exo.playWhenReady = savedPlayWhenReady
        }
        handler.post(progressRunnable)
    }

    private fun releasePlayerAndStreamCache() {
        handler.removeCallbacks(progressRunnable)
        player?.release()
        player = null
        val connId = streamCacheConnectionId
        streamCacheConnectionId = null
        if (connId != null) {
            MediaStreamCache.releasePlaybackRef(connId, FileKind.AUDIO)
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
            // Immediately sever upstream HTTP reads when navigating back, while still allowing
            // background audio playback when the user only switches apps or locks the screen.
            releasePlayerAndStreamCache()
        }
    }

    private fun togglePlay() {
        player?.let { it.playWhenReady = !it.playWhenReady }
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.getDefault(), "%02d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.getDefault(), "%02d:%02d", mins, secs)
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

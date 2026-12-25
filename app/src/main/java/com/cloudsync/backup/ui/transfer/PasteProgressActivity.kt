package com.cloudsync.backup.ui.transfer

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.cloudsync.backup.R
import com.cloudsync.backup.databinding.ActivityPasteProgressBinding
import com.cloudsync.backup.transfer.ConflictChoice
import com.cloudsync.backup.transfer.ConflictKind
import com.cloudsync.backup.transfer.ConflictResolution
import com.cloudsync.backup.transfer.FileTransferStatus
import com.cloudsync.backup.transfer.PasteState
import com.cloudsync.backup.transfer.PasteTransferManager
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.util.FileUtils
import kotlinx.coroutines.launch

class PasteProgressActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPasteProgressBinding
    private var lastConflictToken: Long = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPasteProgressBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.scrollRoot
        )

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { acknowledgeAndClose() }
        binding.toolbar.title = "传输任务详情"

        binding.btnBack.setOnClickListener { acknowledgeAndClose() }

        setupConflictResolution()
        setupProgressActions()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PasteTransferManager.state.collect { updateUi(it) }
            }
        }
    }

    private fun acknowledgeAndClose() {
        if (!PasteTransferManager.isRunning) {
            PasteTransferManager.acknowledge()
        }
        finish()
    }

    private fun setupProgressActions() {
        binding.layoutProgress.btnPasteCancel.setOnClickListener {
            PasteTransferManager.cancel()
        }
        binding.layoutProgress.btnPasteMinimize.setOnClickListener {
            PasteTransferManager.isMinimizedByUser = true
            finish()
        }
    }

    private fun setupConflictResolution() {
        binding.layoutConflict.btnConflictConfirm.setOnClickListener {
            val resolution = when (binding.layoutConflict.radioConflictOptions.checkedRadioButtonId) {
                R.id.radioSkip -> ConflictResolution.SKIP
                R.id.radioOverwrite -> ConflictResolution.OVERWRITE
                else -> ConflictResolution.KEEP_BOTH
            }
            val applyToAll = binding.layoutConflict.checkApplyToAll.isChecked
            PasteTransferManager.resolveConflict(ConflictChoice(resolution, applyToAll))
        }
        binding.layoutConflict.btnConflictCancel.setOnClickListener {
            PasteTransferManager.cancel()
        }
    }

    private fun updateUi(state: PasteState) {
        when (state) {
            PasteState.Idle -> showSummaryCard("没有进行中的粘贴任务")
            is PasteState.Scanning -> {
                showProgress()
                binding.layoutProgress.txtPasteTitle.text = "正在${state.operationLabel}"
                binding.layoutProgress.txtPasteFile.text = "正在计算文件大小…"
                binding.layoutProgress.progressPaste.isIndeterminate = true
                binding.layoutProgress.txtPastePercent.text = ""
                binding.layoutProgress.txtPasteBytes.text = ""
                binding.layoutProgress.txtPasteCount.text = ""
                binding.layoutProgress.txtPasteSpeed.text = ""
            }
            is PasteState.Running -> {
                showProgress()
                binding.layoutProgress.txtPasteTitle.text = "正在${state.operationLabel}"
                binding.layoutProgress.txtPasteFile.text = state.currentFileName
                binding.layoutProgress.txtPasteCount.text = "${state.fileIndex} / ${state.fileCount} 个文件"
                if (state.isAtomicServerOp) {
                    binding.layoutProgress.progressPaste.isIndeterminate = true
                    binding.layoutProgress.txtPastePercent.text = "处理中"
                    binding.layoutProgress.txtPasteBytes.text = "服务端原子操作"
                    binding.layoutProgress.txtPasteSpeed.text = ""
                } else {
                    binding.layoutProgress.progressPaste.isIndeterminate = false
                    binding.layoutProgress.progressPaste.max = 100
                    binding.layoutProgress.progressPaste.progress = state.percent
                    binding.layoutProgress.txtPastePercent.text = "${state.percent}%"
                    binding.layoutProgress.txtPasteBytes.text = "${FileUtils.formatSize(state.bytesTransferred)} / ${FileUtils.formatSize(state.totalBytes)}"
                    binding.layoutProgress.txtPasteSpeed.text = if (state.bytesPerSecond > 0) {
                        val eta = FileUtils.formatEta(state.etaSeconds)
                        if (eta.isNotEmpty()) "${FileUtils.formatSpeed(state.bytesPerSecond)} · $eta"
                        else FileUtils.formatSpeed(state.bytesPerSecond)
                    } else ""
                }
            }
            is PasteState.NeedsConflictResolution -> {
                binding.layoutIdle.visibility = View.GONE
                binding.layoutProgress.root.visibility = View.GONE
                binding.layoutConflict.root.visibility = View.VISIBLE
                val c = binding.layoutConflict
                if (lastConflictToken != state.conflictToken) {
                    lastConflictToken = state.conflictToken
                    c.checkApplyToAll.isChecked = false
                    c.radioConflictOptions.check(R.id.radioKeepBoth)
                }
                when (state.conflictKind) {
                    ConflictKind.SAME_LOCATION -> {
                        c.txtConflictTitle.text = "创建副本确认"
                        c.txtConflictMessage.text = "「${state.fileName}」已在当前文件夹中（${state.fileIndex}/${state.fileCount}），是否创建重命名副本？"
                        c.radioKeepBoth.text = "保留两者（自动重命名）"
                        c.radioOverwrite.visibility = View.GONE
                        c.radioSkip.text = "跳过此项"
                        c.checkApplyToAll.text = "对后续所有重复项应用此操作"
                    }
                    ConflictKind.FOLDER_EXISTS -> {
                        c.txtConflictTitle.text = "发现同名文件夹"
                        c.txtConflictMessage.text = "目标目录已存在同名文件夹「${state.fileName}」（${state.fileIndex}/${state.fileCount}），请选择处理方式："
                        c.radioKeepBoth.text = "保留两者（重命名新文件夹）"
                        c.radioOverwrite.visibility = View.VISIBLE
                        c.radioOverwrite.text = "合并文件夹（内部同名文件再提示）"
                        c.radioSkip.text = "跳过此文件夹"
                        c.checkApplyToAll.text = "对后续所有同名文件夹应用此操作"
                    }
                    ConflictKind.TYPE_MISMATCH -> {
                        c.txtConflictTitle.text = "文件与文件夹重名冲突"
                        c.txtConflictMessage.text = "目标目录已存在不同类型（文件/文件夹）的同名项「${state.fileName}」（${state.fileIndex}/${state.fileCount}），无法直接覆盖或合并："
                        c.radioKeepBoth.text = "保留两者（自动重命名）"
                        c.radioOverwrite.visibility = View.GONE
                        c.radioSkip.text = "跳过此项"
                        c.checkApplyToAll.text = "对后续所有冲突项应用此操作"
                    }
                    ConflictKind.FILE_EXISTS -> {
                        c.txtConflictTitle.text = "发现同名文件"
                        c.txtConflictMessage.text = "「${state.fileName}」在目标文件夹中已存在（${state.fileIndex}/${state.fileCount}）"
                        c.radioKeepBoth.text = "保留两者（自动重命名）"
                        c.radioOverwrite.visibility = View.VISIBLE
                        c.radioOverwrite.text = "覆盖目标文件"
                        c.radioSkip.text = "跳过此文件"
                        c.checkApplyToAll.text = "对后续所有同名文件应用此操作"
                    }
                }
            }
            is PasteState.Finalizing -> {
                showProgress()
                binding.layoutProgress.progressPaste.isIndeterminate = true
                binding.layoutProgress.txtPasteTitle.text = "正在${state.operationLabel} · 收尾中"
                binding.layoutProgress.txtPasteFile.text = "正在清理已移动的源文件夹…"
                binding.layoutProgress.txtPastePercent.text = ""
                binding.layoutProgress.txtPasteBytes.text = ""
                binding.layoutProgress.txtPasteCount.text = ""
                binding.layoutProgress.txtPasteSpeed.text = ""
            }
            is PasteState.Success -> {
                if (state.failedCount > 0) {
                    val failedLines = state.results
                        .filter { it.status == FileTransferStatus.FAILED }
                        .take(10)
                        .joinToString("\n") { "✗ ${it.fileName}: ${it.message ?: "失败"}" }
                    showSummaryCard(
                        "${state.operationLabel}完成（成功 ${state.successCount}，跳过 ${state.skippedCount}，失败 ${state.failedCount}）\n\n$failedLines"
                    )
                } else {
                    PasteTransferManager.acknowledge()
                    finish()
                }
            }
            PasteState.Cancelled -> {
                PasteTransferManager.acknowledge()
                finish()
            }
            is PasteState.Failed -> {
                showSummaryCard("操作失败：\n${state.message}")
            }
        }
    }

    private fun showSummaryCard(message: String) {
        binding.layoutIdle.visibility = View.VISIBLE
        binding.layoutProgress.root.visibility = View.GONE
        binding.layoutConflict.root.visibility = View.GONE
        binding.txtIdleSummary.text = message
    }

    private fun showProgress() {
        binding.layoutIdle.visibility = View.GONE
        binding.layoutProgress.root.visibility = View.VISIBLE
        binding.layoutConflict.root.visibility = View.GONE
    }
}

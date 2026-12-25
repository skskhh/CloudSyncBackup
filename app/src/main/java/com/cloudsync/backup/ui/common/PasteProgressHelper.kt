package com.cloudsync.backup.ui.common

import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.cloudsync.backup.R
import com.cloudsync.backup.transfer.ConflictChoice
import com.cloudsync.backup.transfer.ConflictKind
import com.cloudsync.backup.transfer.ConflictResolution
import com.cloudsync.backup.transfer.FileTransferStatus
import com.cloudsync.backup.transfer.PasteState
import com.cloudsync.backup.transfer.PasteTransferManager
import com.cloudsync.backup.util.FileUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

/**
 * Lifecycle-aware helper for showing paste progress and conflict resolution dialogs without
 * leaking windows on rotation/destroy, racing with [com.cloudsync.backup.ui.transfer.PasteProgressActivity]
 * while backgrounded, or silently stalling on conflicts after "后台运行".
 */
class PasteProgressHelper(private val activity: AppCompatActivity) {

    private class ProgressDialogViews(
        val dialog: AlertDialog,
        val txtTitle: TextView,
        val txtFile: TextView,
        val txtPercent: TextView,
        val txtBytes: TextView,
        val txtCount: TextView,
        val txtSpeed: TextView,
        val progressBar: ProgressBar
    )

    private var progressViews: ProgressDialogViews? = null
    private var conflictDialog: AlertDialog? = null
    private var activeConflictToken: Long = -1L
    private var lastHandledRunId: Long = -1L

    var onFinish: (() -> Unit)? = null

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                dismissAllDialogs()
            }
        })

        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    PasteTransferManager.state.collect { state ->
                        handleState(state)
                    }
                } finally {
                    // Dismiss transient dialogs when Activity leaves foreground (e.g. when user opens
                    // PasteProgressActivity from the notification) so two activities never race.
                    dismissAllDialogs()
                }
            }
        }
    }

    private fun dismissSafely(dialog: AlertDialog?) {
        if (dialog?.isShowing == true) {
            runCatching { dialog.dismiss() }
        }
    }

    private fun dismissProgressDialog() {
        val pv = progressViews ?: return
        progressViews = null
        dismissSafely(pv.dialog)
    }

    private fun dismissConflictDialog() {
        val cd = conflictDialog ?: return
        conflictDialog = null
        activeConflictToken = -1L
        dismissSafely(cd)
    }

    private fun dismissAllDialogs() {
        dismissConflictDialog()
        dismissProgressDialog()
    }

    fun checkAndShow() {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        handleState(PasteTransferManager.state.value)
    }

    fun showPasteProgressDialog() {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        handleState(PasteTransferManager.state.value)
    }

    private fun ensureProgressViews(): ProgressDialogViews? {
        if (activity.isFinishing || activity.isDestroyed) return null
        if (PasteTransferManager.isMinimizedByUser) return null
        progressViews?.let { existing ->
            if (!existing.dialog.isShowing) {
                runCatching { existing.dialog.show() }
            }
            return existing
        }

        val view = activity.layoutInflater.inflate(R.layout.dialog_paste_progress, null)
        val txtTitle = view.findViewById<TextView>(R.id.txtPasteTitle)
        val txtFile = view.findViewById<TextView>(R.id.txtPasteFile)
        val txtPercent = view.findViewById<TextView>(R.id.txtPastePercent)
        val txtBytes = view.findViewById<TextView>(R.id.txtPasteBytes)
        val txtCount = view.findViewById<TextView>(R.id.txtPasteCount)
        val txtSpeed = view.findViewById<TextView>(R.id.txtPasteSpeed)
        val progressBar = view.findViewById<ProgressBar>(R.id.progressPaste)
        val btnCancel = view.findViewById<View>(R.id.btnPasteCancel)
        val btnMinimize = view.findViewById<View>(R.id.btnPasteMinimize)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(view)
            .setCancelable(false)
            .create()
        UiInsetsHelper.makeDialogWindowTransparent(dialog)

        btnCancel.setOnClickListener {
            PasteTransferManager.cancel()
            dismissAllDialogs()
        }
        btnMinimize.setOnClickListener {
            PasteTransferManager.isMinimizedByUser = true
            dismissProgressDialog()
            Toast.makeText(activity, "已最小化，可在通知栏查看进度", Toast.LENGTH_SHORT).show()
        }

        val views = ProgressDialogViews(
            dialog = dialog,
            txtTitle = txtTitle,
            txtFile = txtFile,
            txtPercent = txtPercent,
            txtBytes = txtBytes,
            txtCount = txtCount,
            txtSpeed = txtSpeed,
            progressBar = progressBar
        )
        progressViews = views
        runCatching { dialog.show() }
        return views
    }

    private fun handleState(state: PasteState) {
        if (activity.isFinishing || activity.isDestroyed) return
        when (state) {
            is PasteState.Scanning -> {
                dismissConflictDialog()
                val pv = ensureProgressViews() ?: return
                pv.txtTitle.text = "正在${state.operationLabel}"
                pv.txtFile.text = "正在计算文件大小…"
                pv.progressBar.isIndeterminate = true
                pv.txtPercent.text = ""
                pv.txtBytes.text = ""
                pv.txtCount.text = ""
                pv.txtSpeed.text = ""
            }
            is PasteState.Running -> {
                dismissConflictDialog()
                val pv = ensureProgressViews() ?: return
                pv.txtTitle.text = "正在${state.operationLabel}"
                pv.txtFile.text = state.currentFileName
                pv.txtCount.text = "${state.fileIndex} / ${state.fileCount} 个文件"
                if (state.isAtomicServerOp) {
                    pv.progressBar.isIndeterminate = true
                    pv.txtPercent.text = "处理中"
                    pv.txtBytes.text = "服务端原子操作（无字节流）"
                    pv.txtSpeed.text = ""
                } else {
                    pv.progressBar.isIndeterminate = false
                    pv.txtPercent.text = "${state.percent}%"
                    pv.progressBar.max = 100
                    pv.progressBar.progress = state.percent
                    pv.txtBytes.text = "${FileUtils.formatSize(state.bytesTransferred)} / ${FileUtils.formatSize(state.totalBytes)}"
                    pv.txtSpeed.text = if (state.bytesPerSecond > 0) {
                        val eta = FileUtils.formatEta(state.etaSeconds)
                        if (eta.isNotEmpty()) "${FileUtils.formatSpeed(state.bytesPerSecond)} · $eta"
                        else FileUtils.formatSpeed(state.bytesPerSecond)
                    } else ""
                }
            }
            is PasteState.NeedsConflictResolution -> {
                // Hide progress dialog while conflict dialog is displayed so the two never overlap.
                // Also show conflict dialog even when minimized so an in-app user never stalls silently.
                progressViews?.dialog?.let { dlg ->
                    if (dlg.isShowing) runCatching { dlg.hide() }
                }
                showConflictDialog(state)
            }
            is PasteState.Finalizing -> {
                dismissConflictDialog()
                val pv = ensureProgressViews() ?: return
                pv.progressBar.isIndeterminate = true
                pv.txtTitle.text = "正在${state.operationLabel} · 收尾中"
                pv.txtFile.text = "正在清理已移动的源文件夹…"
                pv.txtPercent.text = ""
                pv.txtBytes.text = ""
                pv.txtCount.text = ""
                pv.txtSpeed.text = ""
            }
            is PasteState.Success -> {
                dismissAllDialogs()
                val runId = PasteTransferManager.currentRunId
                if (runId != 0L && lastHandledRunId != runId) {
                    lastHandledRunId = runId
                    if (state.failedCount > 0) {
                        val detail = state.results
                            .filter { it.status == FileTransferStatus.FAILED }
                            .take(8)
                            .joinToString("\n") { "• ${it.fileName}: ${it.message ?: "失败"}" }
                        MaterialAlertDialogBuilder(activity)
                            .setTitle("部分文件失败")
                            .setMessage(detail.ifBlank { "详见通知栏结果" })
                            .setPositiveButton("知道了") { _, _ -> PasteTransferManager.acknowledge() }
                            .setOnDismissListener { PasteTransferManager.acknowledge() }
                            .show()
                    } else {
                        PasteTransferManager.acknowledge()
                    }
                    onFinish?.invoke()
                }
            }
            PasteState.Cancelled -> {
                dismissAllDialogs()
                val runId = PasteTransferManager.currentRunId
                if (runId != 0L && lastHandledRunId != runId) {
                    lastHandledRunId = runId
                    PasteTransferManager.acknowledge()
                    onFinish?.invoke()
                }
            }
            is PasteState.Failed -> {
                dismissAllDialogs()
                val runId = PasteTransferManager.currentRunId
                if (runId != 0L && lastHandledRunId != runId) {
                    lastHandledRunId = runId
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("粘贴失败")
                        .setMessage(state.message)
                        .setPositiveButton("知道了") { _, _ -> PasteTransferManager.acknowledge() }
                        .setOnDismissListener { PasteTransferManager.acknowledge() }
                        .show()
                }
            }
            PasteState.Idle -> {
                dismissAllDialogs()
            }
        }
    }

    private fun showConflictDialog(state: PasteState.NeedsConflictResolution) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (conflictDialog?.isShowing == true && activeConflictToken == state.conflictToken) return

        // Always close any previous conflict dialog before opening the next one so back-to-back
        // conflicts never drop the second prompt and deadlock PasteTransferManager!
        dismissSafely(conflictDialog)
        conflictDialog = null
        activeConflictToken = state.conflictToken

        val view = activity.layoutInflater.inflate(R.layout.dialog_conflict_resolution, null)
        val txtTitle = view.findViewById<TextView>(R.id.txtConflictTitle)
        val txtMessage = view.findViewById<TextView>(R.id.txtConflictMessage)
        val radioGroup = view.findViewById<android.widget.RadioGroup>(R.id.radioConflictOptions)
        val radioKeepBoth = view.findViewById<android.widget.RadioButton>(R.id.radioKeepBoth)
        val radioOverwrite = view.findViewById<android.widget.RadioButton>(R.id.radioOverwrite)
        val radioSkip = view.findViewById<android.widget.RadioButton>(R.id.radioSkip)
        val checkApplyToAll = view.findViewById<android.widget.CheckBox>(R.id.checkApplyToAll)
        val btnConfirm = view.findViewById<View>(R.id.btnConflictConfirm)
        val btnCancel = view.findViewById<View>(R.id.btnConflictCancel)

        when (state.conflictKind) {
            ConflictKind.SAME_LOCATION -> {
                txtTitle.text = "创建副本确认"
                txtMessage.text = "「${state.fileName}」已在当前文件夹中（第 ${state.fileIndex}/${state.fileCount} 项），是否创建重命名副本？"
                radioKeepBoth.text = "保留两者（自动重命名）"
                radioOverwrite.visibility = View.GONE
                radioSkip.text = "跳过此项"
                checkApplyToAll.text = "对后续所有重复项应用此操作"
                radioGroup.check(R.id.radioKeepBoth)
            }
            ConflictKind.FOLDER_EXISTS -> {
                txtTitle.text = "发现同名文件夹"
                txtMessage.text = "目标目录已存在同名文件夹「${state.fileName}」（第 ${state.fileIndex}/${state.fileCount} 项），请选择处理方式："
                radioKeepBoth.text = "保留两者（重命名新文件夹）"
                radioOverwrite.visibility = View.VISIBLE
                radioOverwrite.text = "合并文件夹（内部同名文件再提示）"
                radioSkip.text = "跳过此文件夹"
                checkApplyToAll.text = "对后续所有同名文件夹应用此操作"
            }
            ConflictKind.TYPE_MISMATCH -> {
                txtTitle.text = "文件与文件夹重名冲突"
                txtMessage.text = "目标目录已存在不同类型（文件/文件夹）的同名项「${state.fileName}」（第 ${state.fileIndex}/${state.fileCount} 项），无法直接覆盖或合并："
                radioKeepBoth.text = "保留两者（自动重命名）"
                radioOverwrite.visibility = View.GONE
                radioSkip.text = "跳过此项"
                checkApplyToAll.text = "对后续所有冲突项应用此操作"
                radioGroup.check(R.id.radioKeepBoth)
            }
            ConflictKind.FILE_EXISTS -> {
                txtTitle.text = "发现同名文件"
                txtMessage.text = "「${state.fileName}」在目标文件夹中已存在（第 ${state.fileIndex}/${state.fileCount} 个文件）"
                radioKeepBoth.text = "保留两者（自动重命名）"
                radioOverwrite.visibility = View.VISIBLE
                radioOverwrite.text = "覆盖目标文件"
                radioSkip.text = "跳过此文件"
                checkApplyToAll.text = "对后续所有同名文件应用此操作"
            }
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(view)
            .setCancelable(false)
            .create()
        UiInsetsHelper.makeDialogWindowTransparent(dialog)

        btnConfirm.setOnClickListener {
            val resolution = when (radioGroup.checkedRadioButtonId) {
                R.id.radioSkip -> ConflictResolution.SKIP
                R.id.radioOverwrite -> ConflictResolution.OVERWRITE
                else -> ConflictResolution.KEEP_BOTH
            }
            val applyAll = checkApplyToAll.isChecked
            conflictDialog = null
            activeConflictToken = -1L
            dismissSafely(dialog)
            PasteTransferManager.resolveConflict(ConflictChoice(resolution, applyAll))
        }
        btnCancel?.setOnClickListener {
            conflictDialog = null
            activeConflictToken = -1L
            dismissSafely(dialog)
            PasteTransferManager.cancel()
        }

        conflictDialog = dialog
        dialog.show()
    }
}

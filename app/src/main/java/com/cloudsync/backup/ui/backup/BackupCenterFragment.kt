package com.cloudsync.backup.ui.backup

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.cloudsync.backup.backup.BackupForegroundService
import com.cloudsync.backup.backup.BackupScheduler
import com.cloudsync.backup.backup.BackupTaskRunner
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.BackupLogEntity
import com.cloudsync.backup.data.db.BackupTaskEntity
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.databinding.FragmentBackupCenterBinding
import com.cloudsync.backup.util.FileUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BackupCenterFragment : Fragment() {
    private var _binding: FragmentBackupCenterBinding? = null
    private val binding get() = _binding!!

    private var remoteConnections: List<RemoteConnectionEntity> = emptyList()
    private var latestTasks: List<BackupTaskEntity> = emptyList()
    private var latestLogs: List<BackupLogEntity> = emptyList()
    private lateinit var taskAdapter: BackupTaskAdapter
    private lateinit var logAdapter: BackupLogAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentBackupCenterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupLists()
        binding.fabAddTask.setOnClickListener {
            startActivity(Intent(requireContext(), AddBackupTaskActivity::class.java))
        }

        val db = AppDatabase.get(requireContext())
        db.remoteConnectionDao().observeAll().observe(viewLifecycleOwner) {
            remoteConnections = it
            taskAdapter.notifyDataSetChanged()
        }
    }

    private fun setupLists() {
        taskAdapter = BackupTaskAdapter(
            onMore = { task, anchor -> showTaskMenu(task, anchor) },
            onRunNow = { task -> runNow(task) },
            onStopNow = { task -> stopNow(task) },
            onToggleEnabled = { task, enabled -> setTaskEnabled(task, enabled) },
            remoteNameResolver = { id -> remoteConnections.firstOrNull { it.id == id }?.displayName ?: "远端存储" }
        )
        binding.recyclerTasks.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerTasks.adapter = taskAdapter

        viewLifecycleOwner.lifecycleScope.launch {
            BackupTaskRunner.runningTaskIdsFlow.collect { running ->
                taskAdapter.runningIds = running
            }
        }

        logAdapter = BackupLogAdapter()
        binding.recyclerLogs.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerLogs.adapter = logAdapter

        val db = AppDatabase.get(requireContext())
        db.backupTaskDao().observeAll().observe(viewLifecycleOwner) { list ->
            latestTasks = list
            taskAdapter.items = list
            binding.txtTaskListTitle.text = "备份计划 (${list.size})"
            binding.txtEmptyTasks.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            binding.recyclerTasks.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            updateOverviewBanner()
        }
        db.backupLogDao().observeRecent().observe(viewLifecycleOwner) { logs ->
            latestLogs = logs
            logAdapter.items = logs
            binding.txtEmptyRecentLogs.visibility = if (logs.isEmpty()) View.VISIBLE else View.GONE
            binding.recyclerLogs.visibility = if (logs.isEmpty()) View.GONE else View.VISIBLE
            updateOverviewBanner()
        }
    }

    private fun updateOverviewBanner() {
        val total = latestTasks.size
        if (total == 0) {
            binding.txtBackupSummaryStats.text = "暂无备份计划 · 点击右下角新建定时同步"
            return
        }
        val enabledCount = latestTasks.count { it.enabled }
        val lastLog = latestLogs.firstOrNull()
        val lastRunStr = if (lastLog != null) {
            val status = if (lastLog.success) "成功" else "失败"
            "最近运行：${FileUtils.formatDate(lastLog.ranAt)}（$status）"
        } else {
            "尚无运行记录"
        }
        binding.txtBackupSummaryStats.text = "已启用 $enabledCount / $total 个计划 · $lastRunStr"
    }

    private fun runNow(task: BackupTaskEntity) {
        val svcIntent = Intent(requireContext(), BackupForegroundService::class.java)
        svcIntent.putExtra("taskId", task.id)
        svcIntent.putExtra(BackupForegroundService.EXTRA_MANUAL_RUN, true)
        ContextCompat.startForegroundService(requireContext(), svcIntent)
        Toast.makeText(requireContext(), "已开始执行「${task.name}」", Toast.LENGTH_SHORT).show()
    }

    private fun stopNow(task: BackupTaskEntity) {
        BackupTaskRunner.cancelTaskRun(task.id)
        androidx.work.WorkManager.getInstance(requireContext()).apply {
            cancelUniqueWork("cloudsync_scheduled_backup_${task.id}_immediate")
        }
        Toast.makeText(requireContext(), "已请求停止「${task.name}」", Toast.LENGTH_SHORT).show()
    }

    private fun showTaskMenu(task: BackupTaskEntity, anchor: View) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add("编辑计划")
        popup.menu.add(if (task.enabled) "暂停计划" else "启用计划")
        popup.menu.add("查看该计划日志")
        popup.menu.add("删除计划")
        popup.setOnMenuItemClickListener { item ->
            when (item.title) {
                "编辑计划" -> {
                    val i = Intent(requireContext(), AddBackupTaskActivity::class.java)
                    i.putExtra("taskId", task.id)
                    startActivity(i)
                }
                "暂停计划", "启用计划" -> setTaskEnabled(task, !task.enabled)
                "查看该计划日志" -> {
                    val i = Intent(requireContext(), BackupTaskLogsActivity::class.java)
                    i.putExtra("taskId", task.id)
                    i.putExtra("taskName", task.name)
                    startActivity(i)
                }
                "删除计划" -> confirmDelete(task)
            }
            true
        }
        popup.show()
    }

    private fun setTaskEnabled(task: BackupTaskEntity, enabled: Boolean) {
        val appCtx = requireContext().applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            val updated = task.copy(enabled = enabled)
            AppDatabase.get(appCtx).backupTaskDao().update(updated)
            BackupScheduler.scheduleTask(appCtx, updated)
        }
    }

    private fun confirmDelete(task: BackupTaskEntity) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("删除备份计划")
            .setMessage("确定删除「${task.name}」吗？此操作不可撤销，已产生的历史运行日志会保留。")
            .setPositiveButton("删除") { _, _ ->
                val appCtx = requireContext().applicationContext
                lifecycleScope.launch(Dispatchers.IO) {
                    BackupScheduler.cancelTask(appCtx, task.id)
                    val db = AppDatabase.get(appCtx)
                    db.backupTaskDao().delete(task)
                    db.syncRecordDao().deleteAllForTask(task.id)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

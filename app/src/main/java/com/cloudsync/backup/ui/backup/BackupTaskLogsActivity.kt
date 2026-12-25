package com.cloudsync.backup.ui.backup

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.databinding.ActivityBackupTaskLogsBinding
import com.cloudsync.backup.ui.common.UiInsetsHelper

/** Shows the run history for a single backup plan, opened from its "查看运行日志"
 *  overflow menu item on [BackupCenterFragment]. */
class BackupTaskLogsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityBackupTaskLogsBinding
    private lateinit var adapter: BackupLogAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBackupTaskLogsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.recyclerLogs
        )
        setSupportActionBar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        val taskId = intent.getLongExtra("taskId", -1L)
        val taskName = intent.getStringExtra("taskName")
        binding.toolbar.title = if (taskName != null) "运行日志 · $taskName" else "运行日志"

        adapter = BackupLogAdapter()
        binding.recyclerLogs.layoutManager = LinearLayoutManager(this)
        binding.recyclerLogs.adapter = adapter

        if (taskId < 0) {
            binding.txtEmptyLogs.visibility = View.VISIBLE
            binding.recyclerLogs.visibility = View.GONE
            return
        }

        AppDatabase.get(this).backupLogDao().observeByTask(taskId).observe(this) { logs ->
            adapter.items = logs
            binding.txtEmptyLogs.visibility = if (logs.isEmpty()) View.VISIBLE else View.GONE
            binding.recyclerLogs.visibility = if (logs.isEmpty()) View.GONE else View.VISIBLE
        }
    }
}

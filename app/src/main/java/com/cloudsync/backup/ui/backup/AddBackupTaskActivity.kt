package com.cloudsync.backup.ui.backup

import android.app.TimePickerDialog
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.MainActivity
import com.cloudsync.backup.R
import com.cloudsync.backup.backup.BackupScheduler
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.BackupTaskEntity
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.BackupDirection
import com.cloudsync.backup.databinding.ActivityAddBackupTaskBinding
import com.cloudsync.backup.ui.browser.FileBrowserActivity
import com.cloudsync.backup.ui.common.UiInsetsHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class AddBackupTaskActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAddBackupTaskBinding

    private var editingId: Long = -1L
    private var selectedDirection = BackupDirection.SYNC_LOCAL_TO_REMOTE
    private var localPath: String? = null
    private var remoteConnectionId: Long? = null
    private var remotePath: String? = null
    private var hour = 2
    private var minute = 0
    private var wifiOnly = true
    private var existingEnabled = true
    private var existingLastRunAt = 0L
    private var existingCreatedAt = System.currentTimeMillis()
    private var originalLocalPath: String? = null
    private var originalRemoteConnectionId: Long? = null
    private var originalRemotePath: String? = null
    private val selectedWeekdays = mutableSetOf(1, 2, 3, 4, 5, 6, 7)

    private var remoteConnections: List<RemoteConnectionEntity> = emptyList()

    private val localPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val path = result.data?.getStringExtra(FileBrowserActivity.EXTRA_PICKED_PATH)
            if (path != null) {
                localPath = path
                binding.txtLocalPath.text = path
                binding.txtLocalPath.setTextColor(resources.getColor(R.color.text_primary, theme))
            }
        }
    }

    private val remotePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val path = result.data?.getStringExtra(FileBrowserActivity.EXTRA_PICKED_PATH)
            val connId = result.data?.getLongExtra(FileBrowserActivity.EXTRA_CONNECTION_ID, -1L) ?: -1L
            if (path != null && connId >= 0) {
                remotePath = path
                remoteConnectionId = connId
                val name = remoteConnections.firstOrNull { it.id == connId }?.displayName ?: "远端"
                binding.txtRemotePath.text = "$name : $path"
                binding.txtRemotePath.setTextColor(resources.getColor(R.color.text_primary, theme))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAddBackupTaskBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.scrollForm
        )
        setSupportActionBar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        editingId = intent.getLongExtra("taskId", -1L)
        binding.toolbar.title = if (editingId >= 0) "编辑备份计划" else "新建备份计划"
        if (editingId >= 0) binding.btnSaveTask.text = "保存修改"

        if (savedInstanceState != null) {
            restoreFromInstanceState(savedInstanceState)
        }

        setupDirectionOptions()
        setupPathPickers()
        setupTimeAndNetwork()
        setupWeekdayChips()
        binding.btnSaveTask.setOnClickListener { saveTask() }

        val db = AppDatabase.get(this)
        db.remoteConnectionDao().observeAll().observe(this) {
            remoteConnections = it
            val connId = remoteConnectionId
            val rPath = remotePath
            if (connId != null && rPath != null) {
                val name = remoteConnections.firstOrNull { c -> c.id == connId }?.displayName ?: "远端"
                binding.txtRemotePath.text = "$name : $rPath"
            }
        }

        if (savedInstanceState == null && editingId >= 0) loadExisting(editingId)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("selectedDirection", selectedDirection.name)
        outState.putString("localPath", localPath)
        remoteConnectionId?.let { outState.putLong("remoteConnectionId", it) }
        outState.putString("remotePath", remotePath)
        outState.putInt("hour", hour)
        outState.putInt("minute", minute)
        outState.putBoolean("wifiOnly", wifiOnly)
        outState.putBoolean("existingEnabled", existingEnabled)
        outState.putLong("existingLastRunAt", existingLastRunAt)
        outState.putLong("existingCreatedAt", existingCreatedAt)
        outState.putString("originalLocalPath", originalLocalPath)
        originalRemoteConnectionId?.let { outState.putLong("originalRemoteConnectionId", it) }
        outState.putString("originalRemotePath", originalRemotePath)
        outState.putIntArray("selectedWeekdays", selectedWeekdays.toIntArray())
    }

    private fun restoreFromInstanceState(state: Bundle) {
        state.getString("selectedDirection")?.let {
            runCatching { BackupDirection.valueOf(it) }.getOrNull()?.let { d -> selectedDirection = d }
        }
        localPath = state.getString("localPath")
        localPath?.let {
            binding.txtLocalPath.text = it
            binding.txtLocalPath.setTextColor(resources.getColor(R.color.text_primary, theme))
        }
        if (state.containsKey("remoteConnectionId")) {
            remoteConnectionId = state.getLong("remoteConnectionId")
        }
        remotePath = state.getString("remotePath")
        if (remoteConnectionId != null && remotePath != null) {
            binding.txtRemotePath.text = "远端 : $remotePath"
            binding.txtRemotePath.setTextColor(resources.getColor(R.color.text_primary, theme))
        }
        hour = state.getInt("hour", hour)
        minute = state.getInt("minute", minute)
        binding.txtTime.text = String.format(Locale.getDefault(), "%02d:%02d", hour, minute)
        wifiOnly = state.getBoolean("wifiOnly", wifiOnly)
        existingEnabled = state.getBoolean("existingEnabled", existingEnabled)
        existingLastRunAt = state.getLong("existingLastRunAt", existingLastRunAt)
        existingCreatedAt = state.getLong("existingCreatedAt", existingCreatedAt)
        originalLocalPath = state.getString("originalLocalPath")
        if (state.containsKey("originalRemoteConnectionId")) {
            originalRemoteConnectionId = state.getLong("originalRemoteConnectionId")
        }
        originalRemotePath = state.getString("originalRemotePath")
        state.getIntArray("selectedWeekdays")?.let {
            selectedWeekdays.clear()
            selectedWeekdays.addAll(it.toList())
        }
    }

    private fun loadExisting(id: Long) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val task = withContext(Dispatchers.IO) {
                AppDatabase.get(this@AddBackupTaskActivity).backupTaskDao().getById(id)
            }
            binding.progressBar.visibility = View.GONE
            if (task == null) {
                Toast.makeText(this@AddBackupTaskActivity, "该计划已不存在", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            binding.editTaskName.setText(task.name)
            selectedDirection = task.direction
            setupDirectionOptions()

            localPath = task.localPath
            originalLocalPath = task.localPath
            binding.txtLocalPath.text = task.localPath
            binding.txtLocalPath.setTextColor(resources.getColor(R.color.text_primary, theme))

            remoteConnectionId = task.remoteConnectionId
            originalRemoteConnectionId = task.remoteConnectionId
            remotePath = task.remotePath
            originalRemotePath = task.remotePath
            val name = remoteConnections.firstOrNull { it.id == task.remoteConnectionId }?.displayName ?: "远端"
            binding.txtRemotePath.text = "$name : ${task.remotePath}"
            binding.txtRemotePath.setTextColor(resources.getColor(R.color.text_primary, theme))

            hour = task.hour
            minute = task.minute
            binding.txtTime.text = String.format(Locale.getDefault(), "%02d:%02d", hour, minute)

            wifiOnly = task.wifiOnly
            existingEnabled = task.enabled
            existingLastRunAt = task.lastRunAt
            existingCreatedAt = task.createdAt
            setupTimeAndNetwork()

            selectedWeekdays.clear()
            selectedWeekdays.addAll(task.weekdays)
            setupWeekdayChips()
        }
    }

    private fun setupDirectionOptions() {
        val configs = listOf(
            Triple(binding.optSyncLocalToRemote, "镜像同步：本地 → 云端", "单向镜像：以本地为准，云端多余文件将被清理") to BackupDirection.SYNC_LOCAL_TO_REMOTE,
            Triple(binding.optSyncRemoteToLocal, "镜像同步：云端 → 本地", "单向镜像：以云端为准，本地多余文件将被清理") to BackupDirection.SYNC_REMOTE_TO_LOCAL,
            Triple(binding.optCopyLocalToRemote, "增量复制：本地 → 云端", "仅上传本地新增或有变化的文件，不删除云端已有文件") to BackupDirection.COPY_LOCAL_TO_REMOTE,
            Triple(binding.optCopyRemoteToLocal, "增量复制：云端 → 本地", "仅下载云端新增或有变化的文件，不删除本地已有文件") to BackupDirection.COPY_REMOTE_TO_LOCAL
        )
        fun refresh() {
            configs.forEach { (triple, direction) ->
                val b = triple.first
                b.txtTitle.text = triple.second
                b.txtDesc.text = triple.third
                val selected = selectedDirection == direction
                b.imgRadio.setImageResource(if (selected) R.drawable.ic_radio_on else R.drawable.ic_radio_off)
                b.root.isSelected = selected
                b.root.setBackgroundResource(if (selected) R.drawable.bg_file_grid_selected else R.drawable.bg_pill_inactive)
            }
        }
        configs.forEach { (triple, direction) ->
            triple.first.root.setOnClickListener { selectedDirection = direction; refresh() }
        }
        refresh()
    }

    private fun setupPathPickers() {
        binding.rowLocalPath.setOnClickListener {
            if (!MainActivity.ensureLocalStoragePermission(this)) return@setOnClickListener
            localPickerLauncher.launch(
                FileBrowserActivity.pickerIntent(
                    this,
                    false,
                    -1L,
                    Environment.getExternalStorageDirectory().absolutePath
                )
            )
        }
        binding.rowRemotePath.setOnClickListener {
            if (remoteConnections.isEmpty()) {
                Toast.makeText(this, "请先在「存储首页」添加一个远端存储", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val names = remoteConnections.map { it.displayName }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("选择远端存储")
                .setItems(names) { _, which ->
                    val conn = remoteConnections[which]
                    remotePickerLauncher.launch(FileBrowserActivity.pickerIntent(this, true, conn.id, conn.rootPath))
                }
                .show()
        }
    }

    private fun setupTimeAndNetwork() {
        binding.rowTime.setOnClickListener {
            TimePickerDialog(this, { _, h, m ->
                hour = h; minute = m
                binding.txtTime.text = String.format(Locale.getDefault(), "%02d:%02d", h, m)
            }, hour, minute, true).show()
        }
        fun refreshNetwork() {
            binding.btnWifiOnly.setBackgroundResource(if (wifiOnly) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.btnWifiOnly.setTextColor(resources.getColor(if (wifiOnly) R.color.primary else R.color.text_secondary, theme))
            binding.btnAnyNetwork.setBackgroundResource(if (!wifiOnly) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.btnAnyNetwork.setTextColor(resources.getColor(if (!wifiOnly) R.color.primary else R.color.text_secondary, theme))
        }
        binding.btnWifiOnly.setOnClickListener { wifiOnly = true; refreshNetwork() }
        binding.btnAnyNetwork.setOnClickListener { wifiOnly = false; refreshNetwork() }
        refreshNetwork()
    }

    private fun setupWeekdayChips() {
        binding.rowWeekdays.removeAllViews()
        val labels = listOf("一" to 2, "二" to 3, "三" to 4, "四" to 5, "五" to 6, "六" to 7, "日" to 1)
        labels.forEach { (label, calDay) ->
            val tv = TextView(this)
            tv.text = label
            tv.textSize = 13f
            tv.gravity = android.view.Gravity.CENTER
            val sizePx = (36 * resources.displayMetrics.density).toInt()
            val lp = android.widget.LinearLayout.LayoutParams(sizePx, sizePx)
            lp.marginEnd = (6 * resources.displayMetrics.density).toInt()
            tv.layoutParams = lp
            fun refresh() {
                val selected = selectedWeekdays.contains(calDay)
                tv.setBackgroundResource(R.drawable.bg_chip)
                tv.isSelected = selected
                tv.setTextColor(if (selected) resources.getColor(R.color.white, theme) else resources.getColor(R.color.text_secondary, theme))
            }
            tv.setOnClickListener {
                if (selectedWeekdays.contains(calDay)) selectedWeekdays.remove(calDay) else selectedWeekdays.add(calDay)
                refresh()
            }
            refresh()
            binding.rowWeekdays.addView(tv)
        }
    }

    private fun saveTask() {
        val name = binding.editTaskName.text.toString().trim().ifBlank { "备份任务 ${System.currentTimeMillis() % 10000}" }
        val lPath = localPath
        val rConnId = remoteConnectionId
        val rPath = remotePath
        if (lPath == null) { Toast.makeText(this, "请先选择本地备份路径", Toast.LENGTH_SHORT).show(); return }
        if (rConnId == null || rPath == null) { Toast.makeText(this, "请先选择远端备份路径", Toast.LENGTH_SHORT).show(); return }
        if (selectedWeekdays.isEmpty()) { Toast.makeText(this, "请至少选择一个重复星期", Toast.LENGTH_SHORT).show(); return }

        val entity = BackupTaskEntity(
            id = if (editingId >= 0) editingId else 0,
            name = name,
            direction = selectedDirection,
            localPath = lPath,
            remoteConnectionId = rConnId,
            remotePath = rPath,
            hour = hour,
            minute = minute,
            weekdays = selectedWeekdays.toSet(),
            wifiOnly = wifiOnly,
            enabled = existingEnabled,
            lastRunAt = if (editingId >= 0) existingLastRunAt else 0L,
            createdAt = if (editingId >= 0) existingCreatedAt else System.currentTimeMillis()
        )
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val db = AppDatabase.get(this@AddBackupTaskActivity)
            val dao = db.backupTaskDao()
            val savedTask = withContext(Dispatchers.IO) {
                if (editingId >= 0) {
                    val pathsOrEndpointChanged = originalLocalPath != lPath ||
                        originalRemoteConnectionId != rConnId ||
                        originalRemotePath != rPath
                    if (pathsOrEndpointChanged) {
                        // Purge stale sync baseline records when folder paths or remote target change!
                        db.syncRecordDao().deleteAllForTask(editingId)
                    }
                    dao.update(entity)
                    entity
                } else {
                    entity.copy(id = dao.insert(entity))
                }
            }
            BackupScheduler.scheduleTask(this@AddBackupTaskActivity, savedTask)
            binding.progressBar.visibility = View.GONE
            if (!BackupScheduler.hasExactAlarmPermission(this@AddBackupTaskActivity)) {
                AlertDialog.Builder(this@AddBackupTaskActivity)
                    .setTitle("建议开启“闹钟和提醒”权限")
                    .setMessage("未授予精确闹钟权限时，系统将通过 WorkManager 在设定时间附近且满足网络条件时自动执行备份。如需准点触发，建议前往系统设置开启该权限。")
                    .setPositiveButton("去设置") { _, _ ->
                        try {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                    data = android.net.Uri.parse("package:$packageName")
                                }
                            )
                        } catch (_: Exception) {
                            runCatching {
                                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
                            }
                        }
                    }
                    .setNegativeButton("暂不", null)
                    .setOnDismissListener { finish() }
                    .show()
            } else {
                Toast.makeText(this@AddBackupTaskActivity, "已保存并激活调度", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }
}

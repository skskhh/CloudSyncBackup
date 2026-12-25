package com.cloudsync.backup.ui.browser

import android.graphics.Typeface
import android.os.Environment
import android.os.StatFs
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.MainActivity
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.databinding.ItemStorageSwitchBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Extracted modal dialogs and bottom sheets for [FileBrowserActivity] to keep the Activity lean.
 */
object BrowserDialogsHelper {

    fun showSortDialog(
        activity: AppCompatActivity,
        currentMode: SortMode,
        currentAsc: Boolean,
        onSelected: (SortMode, Boolean) -> Unit
    ) {
        val options = arrayOf(
            "默认顺序",
            "按名称 ▲（A → Z）", "按名称 ▼（Z → A）",
            "按大小 ▲（小 → 大）", "按大小 ▼（大 → 小）",
            "按时间 ▲（旧 → 新）", "按时间 ▼（新 → 旧）",
            "按类型 ▲", "按类型 ▼"
        )
        val mapping = arrayOf(
            SortMode.NONE to true,
            SortMode.NAME to true, SortMode.NAME to false,
            SortMode.SIZE to true, SortMode.SIZE to false,
            SortMode.DATE to true, SortMode.DATE to false,
            SortMode.TYPE to true, SortMode.TYPE to false
        )
        val currentIndex = mapping.indexOfFirst { it.first == currentMode && it.second == currentAsc }
            .coerceAtLeast(0)

        MaterialAlertDialogBuilder(activity)
            .setTitle("排序方式")
            .setSingleChoiceItems(options, currentIndex) { dialog, which ->
                val (newMode, newAsc) = mapping[which]
                onSelected(newMode, newAsc)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showInputDialog(
        activity: AppCompatActivity,
        title: String,
        hint: String,
        initialText: String = "",
        positiveLabel: String = "确定",
        onSubmit: (String) -> Unit
    ) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_input, null)
        val inputLayout = view.findViewById<TextInputLayout>(R.id.inputLayout)
        val edit = view.findViewById<EditText>(R.id.editInput)
        inputLayout.hint = hint
        if (initialText.isNotEmpty()) {
            edit.setText(initialText)
            val lastDot = initialText.lastIndexOf('.')
            if (lastDot > 0) {
                edit.setSelection(0, lastDot)
            } else {
                edit.setSelection(initialText.length)
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(positiveLabel) { _, _ ->
                val text = edit.text.toString().trim()
                if (text.isNotBlank()) onSubmit(text)
            }
            .setNegativeButton("取消", null)
            .create()

        edit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                val text = edit.text.toString().trim()
                if (text.isNotBlank()) {
                    dialog.dismiss()
                    onSubmit(text)
                }
                true
            } else false
        }

        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        edit.requestFocus()
    }

    fun showDeleteConfirmDialog(
        activity: AppCompatActivity,
        count: Int,
        onConfirm: () -> Unit
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("确认删除")
            .setMessage("确定要删除选中的 $count 项吗？此操作不可撤销。")
            .setPositiveButton("删除") { _, _ -> onConfirm() }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showStorageSwitcher(
        activity: AppCompatActivity,
        activeIsRemote: Boolean,
        activeConnectionId: Long,
        onSwitch: (newIsRemote: Boolean, newConnectionId: Long, newRootPath: String) -> Unit
    ) {
        activity.lifecycleScope.launch {
            val remotes = withContext(Dispatchers.IO) {
                AppDatabase.get(activity).remoteConnectionDao().getAll()
            }
            val usedPct = withContext(Dispatchers.IO) {
                try {
                    val stat = StatFs(Environment.getExternalStorageDirectory().path)
                    val total = stat.blockCountLong * stat.blockSizeLong
                    val free = stat.availableBlocksLong * stat.blockSizeLong
                    if (total <= 0) null else (((total - free) * 100) / total).toInt()
                } catch (_: Exception) {
                    null
                }
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch

            val dialog = BottomSheetDialog(activity)
            val density = activity.resources.displayMetrics.density
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ContextCompat.getColor(activity, R.color.card_bg))
                setPadding(0, (10 * density).toInt(), 0, (18 * density).toInt())
            }

            // Drag handle pill
            val handle = View(activity).apply {
                setBackgroundResource(R.drawable.bg_badge_capsule)
                alpha = 0.45f
                layoutParams = LinearLayout.LayoutParams(
                    (36 * density).toInt(),
                    (4 * density).toInt()
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = (12 * density).toInt()
                }
            }
            container.addView(handle)

            val headerTitle = TextView(activity).apply {
                text = "切换存储空间"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                setPadding((18 * density).toInt(), (2 * density).toInt(), (18 * density).toInt(), (8 * density).toInt())
            }
            container.addView(headerTitle)

            fun addRow(
                name: String,
                desc: String,
                iconRes: Int,
                rowIsRemote: Boolean,
                rowConnectionId: Long,
                rowRootPath: String
            ) {
                val row = ItemStorageSwitchBinding.inflate(activity.layoutInflater, container, false)
                row.txtName.text = name
                row.txtDesc.text = desc
                row.imgIcon.setImageResource(iconRes)
                val isActive = rowIsRemote == activeIsRemote && rowConnectionId == activeConnectionId
                row.imgActive.visibility = if (isActive) View.VISIBLE else View.GONE
                if (isActive) {
                    row.txtName.setTextColor(ContextCompat.getColor(activity, R.color.primary))
                }
                row.root.setOnClickListener {
                    dialog.dismiss()
                    if (!isActive) {
                        if (!rowIsRemote && !MainActivity.ensureLocalStoragePermission(activity)) {
                            return@setOnClickListener
                        }
                        onSwitch(rowIsRemote, rowConnectionId, rowRootPath)
                    }
                }
                container.addView(row.root)
            }

            val localDesc = if (usedPct != null) "设备内置存储空间 · 已用 $usedPct%" else "设备内置存储空间"
            addRow(
                "本地存储",
                localDesc,
                R.drawable.ic_local_storage,
                false,
                -1L,
                Environment.getExternalStorageDirectory().absolutePath
            )
            for (conn: RemoteConnectionEntity in remotes) {
                val desc = when (conn.type) {
                    RemoteType.SFTP -> "SFTP · ${conn.host}:${conn.port}"
                    RemoteType.WEBDAV -> "WebDAV · ${conn.webdavUrl}"
                    RemoteType.S3 -> "S3 · ${conn.s3Endpoint}"
                }
                val icon = when (conn.type) {
                    RemoteType.SFTP -> R.drawable.ic_sftp
                    RemoteType.WEBDAV -> R.drawable.ic_webdav
                    RemoteType.S3 -> R.drawable.ic_s3
                }
                addRow(conn.displayName, desc, icon, true, conn.id, conn.rootPath)
            }

            dialog.setContentView(container)
            dialog.show()
        }
    }
}

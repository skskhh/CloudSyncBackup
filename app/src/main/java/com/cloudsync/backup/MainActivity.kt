package com.cloudsync.backup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.backup.BackupScheduler
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.databinding.ActivityMainBinding
import com.cloudsync.backup.ui.backup.BackupCenterFragment
import com.cloudsync.backup.ui.common.PasteProgressHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.ui.guide.BackupGuideFragment
import com.cloudsync.backup.ui.home.StorageHomeFragment
import com.cloudsync.backup.util.ThemePrefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val pasteProgressHelper by lazy { PasteProgressHelper(this) }

    private val homeTag = "tab_home"
    private val backupTag = "tab_backup"
    private val guideTag = "tab_guide"
    private var activeTag = homeTag
    private var promptedStorageThisSession = false
    private var lastKnownExactAlarmGranted: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.headerTop.root,
            bottomInsetTarget = binding.bottomNav
        )

        promptedStorageThisSession = savedInstanceState?.getBoolean(KEY_PROMPTED_STORAGE, false) ?: false

        lastKnownExactAlarmGranted = BackupScheduler.hasExactAlarmPermission(this)

        binding.headerTop.btnToggleTheme.setOnClickListener {
            // AppCompatDelegate.setDefaultNightMode automatically recreates started activities;
            // calling recreate() manually right after causes a redundant double recreation.
            ThemePrefs.toggle(this)
        }

        requestNeededPermissions()

        if (savedInstanceState == null) {
            val homeFragment = StorageHomeFragment()
            val backupFragment = BackupCenterFragment()
            val guideFragment = BackupGuideFragment()
            supportFragmentManager.beginTransaction()
                .add(R.id.fragmentContainer, homeFragment, homeTag)
                .add(R.id.fragmentContainer, backupFragment, backupTag)
                .add(R.id.fragmentContainer, guideFragment, guideTag)
                .hide(backupFragment)
                .hide(guideFragment)
                .commit()
        } else {
            activeTag = listOf(homeTag, backupTag, guideTag).firstOrNull { tag ->
                supportFragmentManager.findFragmentByTag(tag)?.isHidden == false
            } ?: homeTag
            if (intent.getBooleanExtra(EXTRA_GO_HOME, false)) {
                binding.bottomNav.selectedItemId = R.id.nav_home
            }
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            val tag = when (item.itemId) {
                R.id.nav_home -> homeTag
                R.id.nav_backup -> backupTag
                R.id.nav_guide -> guideTag
                else -> homeTag
            }
            showTab(tag)
            true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PROMPTED_STORAGE, promptedStorageThisSession)
    }

    private fun showTab(tag: String) {
        if (tag == activeTag && supportFragmentManager.findFragmentByTag(tag) != null) return
        val fm = supportFragmentManager
        val transaction = fm.beginTransaction()
        fm.findFragmentByTag(activeTag)?.let { transaction.hide(it) }
        fm.findFragmentByTag(tag)?.let { transaction.show(it) }
        transaction.commit()
        activeTag = tag
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_GO_HOME, false)) {
            binding.bottomNav.selectedItemId = R.id.nav_home
        }
        pasteProgressHelper.checkAndShow()
    }

    override fun onResume() {
        super.onResume()
        // Never re-launch Settings unconditionally in onResume() — doing so traps users in an
        // infinite Settings redirect loop if they press Back without granting permission.
        pasteProgressHelper.checkAndShow()

        val nowExact = BackupScheduler.hasExactAlarmPermission(this)
        if (lastKnownExactAlarmGranted != null && lastKnownExactAlarmGranted != nowExact) {
            lastKnownExactAlarmGranted = nowExact
            val appCtx = applicationContext
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val enabled = AppDatabase.get(appCtx).backupTaskDao().getAllEnabled()
                enabled.forEach { BackupScheduler.scheduleTask(appCtx, it) }
            }
        } else {
            lastKnownExactAlarmGranted = nowExact
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val toRequest = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (toRequest.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, toRequest.toTypedArray(), 1001)
        }

        if (!promptedStorageThisSession && !hasAllFilesAccess(this)) {
            promptedStorageThisSession = true
            promptAllFilesAccessDialog(this)
        }
    }

    companion object {
        const val EXTRA_GO_HOME = "go_home"
        private const val KEY_PROMPTED_STORAGE = "prompted_storage"

        fun hasAllFilesAccess(activity: AppCompatActivity): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ActivityCompat.checkSelfPermission(
                    activity,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }
        }

        /**
         * Verifies local storage permission before entering local file browser / local path picker.
         * Returns `true` if already granted; otherwise shows an explanatory dialog and returns `false`.
         */
        fun ensureLocalStoragePermission(activity: AppCompatActivity): Boolean {
            if (hasAllFilesAccess(activity)) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                promptAllFilesAccessDialog(activity)
            } else {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    1001
                )
            }
            return false
        }

        private fun promptAllFilesAccessDialog(activity: AppCompatActivity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            MaterialAlertDialogBuilder(activity)
                .setTitle("需要所有文件访问权限")
                .setMessage("管理本地文件与执行本地目录备份需要授予「所有文件访问权限」。若暂不开启，仍可正常使用云端存储功能。")
                .setPositiveButton("去开启") { _, _ ->
                    launchAllFilesSettings(activity)
                }
                .setNegativeButton("稍后", null)
                .show()
        }

        private fun launchAllFilesSettings(activity: AppCompatActivity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${activity.packageName}")
                }
                activity.startActivity(intent)
            } catch (_: Exception) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }
}

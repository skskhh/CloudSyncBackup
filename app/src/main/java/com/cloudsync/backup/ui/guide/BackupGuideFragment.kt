package com.cloudsync.backup.ui.guide

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.cloudsync.backup.MainActivity
import com.cloudsync.backup.R
import com.cloudsync.backup.backup.BackupScheduler
import com.cloudsync.backup.databinding.FragmentBackupGuideBinding

class BackupGuideFragment : Fragment() {
    private var _binding: FragmentBackupGuideBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentBackupGuideBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refreshPermissionStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            refreshPermissionStatus()
        }
    }

    private fun refreshPermissionStatus() {
        val act = activity as? AppCompatActivity ?: return

        val filesGranted = MainActivity.hasAllFilesAccess(act)
        bindPermBadge(
            badge = binding.txtPermFilesBadge,
            row = binding.rowPermFiles,
            granted = filesGranted
        ) {
            MainActivity.ensureLocalStoragePermission(act)
        }

        val alarmGranted = BackupScheduler.hasExactAlarmPermission(act)
        bindPermBadge(
            badge = binding.txtPermAlarmBadge,
            row = binding.rowPermAlarm,
            granted = alarmGranted
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:${act.packageName}")
                        )
                    )
                } catch (_: Exception) {
                    runCatching { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)) }
                }
            }
        }

        val notifGranted = NotificationManagerCompat.from(act).areNotificationsEnabled()
        bindPermBadge(
            badge = binding.txtPermNotifBadge,
            row = binding.rowPermNotif,
            granted = notifGranted
        ) {
            try {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, act.packageName)
                }
                startActivity(intent)
            } catch (_: Exception) {
                val fallback = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${act.packageName}")
                )
                runCatching { startActivity(fallback) }
            }
        }
    }

    private fun bindPermBadge(
        badge: TextView,
        row: View,
        granted: Boolean,
        onRequest: () -> Unit
    ) {
        val ctx = requireContext()
        if (granted) {
            badge.text = "已就绪 ✓"
            badge.setBackgroundResource(R.drawable.bg_badge_success)
            badge.setTextColor(ContextCompat.getColor(ctx, R.color.success))
            badge.setOnClickListener(null)
            row.setOnClickListener(null)
            row.isClickable = false
        } else {
            badge.text = "去开启"
            badge.setBackgroundResource(R.drawable.bg_pill_active)
            badge.setTextColor(ContextCompat.getColor(ctx, R.color.primary))
            badge.setOnClickListener { onRequest() }
            row.setOnClickListener { onRequest() }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

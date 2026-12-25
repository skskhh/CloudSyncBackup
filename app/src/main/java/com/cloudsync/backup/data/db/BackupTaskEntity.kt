package com.cloudsync.backup.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.cloudsync.backup.data.model.BackupDirection

/**
 * A scheduled backup rule: local <-> remote, direction, path pair, schedule.
 * [weekdays] uses the same 1-indexed convention as Calendar.DAY_OF_WEEK
 * (1 = Sunday ... 7 = Saturday) to match the UI's 一二三四五六日 chips (Mon..Sun order in UI,
 * but stored using Calendar convention for AlarmManager math).
 */
@Entity(tableName = "backup_tasks")
data class BackupTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val direction: BackupDirection,
    val localPath: String,
    val remoteConnectionId: Long,
    val remotePath: String,
    val hour: Int,
    val minute: Int,
    val weekdays: Set<Int>,
    val wifiOnly: Boolean = true,
    val enabled: Boolean = true,
    val lastRunAt: Long = 0,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "backup_logs")
data class BackupLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: Long,
    val taskName: String,
    val ranAt: Long,
    val success: Boolean,
    val filesTransferred: Int,
    val message: String
)

package com.cloudsync.backup.data.db

import androidx.room.TypeConverter
import com.cloudsync.backup.data.model.BackupDirection
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.data.model.SftpAuthType

class Converters {
    @TypeConverter
    fun fromRemoteType(v: RemoteType): String = v.name
    @TypeConverter
    fun toRemoteType(v: String): RemoteType = RemoteType.valueOf(v)

    @TypeConverter
    fun fromSftpAuthType(v: SftpAuthType): String = v.name
    @TypeConverter
    fun toSftpAuthType(v: String): SftpAuthType = SftpAuthType.valueOf(v)

    @TypeConverter
    fun fromDirection(v: BackupDirection): String = v.name
    @TypeConverter
    fun toDirection(v: String): BackupDirection = BackupDirection.valueOf(v)

    @TypeConverter
    fun fromWeekdaySet(v: Set<Int>): String = v.joinToString(",")
    @TypeConverter
    fun toWeekdaySet(v: String): Set<Int> =
        if (v.isBlank()) emptySet() else v.split(",").map { it.trim().toInt() }.toSet()
}

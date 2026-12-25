package com.cloudsync.backup.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.data.model.SftpAuthType

/**
 * Stores the configuration for one remote storage connection.
 * Sensitive secret columns are encrypted at rest via [com.cloudsync.backup.util.SecretCipher]
 * inside [RemoteConnectionDao].
 */
@Entity(tableName = "remote_connections")
data class RemoteConnectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val displayName: String,
    val type: RemoteType,

    // SFTP
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val sftpAuthType: SftpAuthType = SftpAuthType.PASSWORD,
    val password: String = "",
    val privateKey: String = "",       // PEM contents pasted / imported by user
    val privateKeyPassphrase: String = "",
    @ColumnInfo(defaultValue = "")
    val sftpKnownHostKey: String = "", // Trusted SSH server SHA256 fingerprint (TOFU)

    // WebDAV
    val webdavUrl: String = "",        // e.g. https://dav.example.com/remote.php/dav/files/user/
    val webdavUsername: String = "",
    val webdavPassword: String = "",

    // S3 / MinIO
    val s3Endpoint: String = "",       // e.g. http://minio.example.com:9000
    val s3AccessKey: String = "",
    val s3SecretKey: String = "",
    val s3Bucket: String = "",
    val s3PathStyle: Boolean = true,   // MinIO typically uses path-style; cloud S3 often uses virtual-host style

    val rootPath: String = "/",
    val createdAt: Long = System.currentTimeMillis(),

    // Per-connection cache policy (see com.cloudsync.backup.data.cache.RemoteFileCacheManager).
    val cacheEnabled: Boolean = false,
    val cachedKinds: String = "IMAGE,TEXT,PDF",
    val cacheMaxSizeMb: Int = 200,
    val cacheWifiOnly: Boolean = false,
    val cacheThumbnails: Boolean = true
)

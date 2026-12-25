package com.cloudsync.backup.data.storage

import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.RemoteType

object StorageClientFactory {
    fun create(conn: RemoteConnectionEntity): StorageClient = when (conn.type) {
        RemoteType.SFTP -> SftpStorageClient(conn)
        RemoteType.WEBDAV -> WebDavStorageClient(conn)
        RemoteType.S3 -> S3StorageClient(conn)
    }
}

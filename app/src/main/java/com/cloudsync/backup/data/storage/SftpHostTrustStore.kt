package com.cloudsync.backup.data.storage

import android.content.Context
import com.cloudsync.backup.App
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/**
 * Thrown before SFTP user authentication whenever the server's SSH host key is either
 * seen for the very first time (TOFU) or differs from the previously trusted fingerprint
 * (potential MITM or server reinstall).
 */
class SftpUntrustedHostException(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String,
    val previousFingerprint: String?
) : IOException(
    if (previousFingerprint == null) {
        "首次连接 SFTP 主机 $host:$port，请先确认服务器指纹（$keyType $fingerprint）"
    } else {
        "警告：SFTP 主机 $host:$port 的公钥指纹已变更！新指纹：$fingerprint（原指纹：$previousFingerprint）"
    }
)

/**
 * Trust-On-First-Use (TOFU) store for SFTP server host keys, persisted in private
 * SharedPreferences and mirrored in [com.cloudsync.backup.data.db.RemoteConnectionEntity.sftpKnownHostKey].
 */
object SftpHostTrustStore {
    private const val PREF_NAME = "sftp_known_hosts"

    private fun normalizeEndpoint(host: String, port: Int): String =
        "${host.trim().lowercase()}:$port"

    private fun prefs(context: Context = App.instance) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getTrustedFingerprint(host: String, port: Int, fallbackKnownKey: String = ""): String? {
        val fromPrefs = prefs().getString(normalizeEndpoint(host, port), null)
        if (!fromPrefs.isNullOrBlank()) return fromPrefs
        if (fallbackKnownKey.isNotBlank()) {
            // Seed prefs from DB entity if present.
            prefs().edit().putString(normalizeEndpoint(host, port), fallbackKnownKey).apply()
            return fallbackKnownKey
        }
        return null
    }

    @Synchronized
    fun trustHost(host: String, port: Int, fingerprint: String) {
        prefs().edit().putString(normalizeEndpoint(host, port), fingerprint).apply()
    }

    @Synchronized
    fun clearHost(host: String, port: Int) {
        prefs().edit().remove(normalizeEndpoint(host, port)).apply()
    }

    /** Computes standard OpenSSH SHA256 fingerprint (`SHA256:<base64-without-padding>`). */
    fun computeSha256Fingerprint(keyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBlob)
        val b64 = Base64.getEncoder().withoutPadding().encodeToString(digest)
        return "SHA256:$b64"
    }

    /** Parses the leading length-prefixed algorithm name from an SSH wire-format public key blob. */
    fun parseKeyAlgorithm(keyBlob: ByteArray): String {
        return try {
            if (keyBlob.size < 4) return "UNKNOWN"
            val len = ByteBuffer.wrap(keyBlob, 0, 4).int
            if (len <= 0 || 4 + len > keyBlob.size) return "UNKNOWN"
            String(keyBlob, 4, len, Charsets.US_ASCII)
        } catch (_: Exception) {
            "UNKNOWN"
        }
    }

    /**
     * Builds a JSch [HostKeyRepository] scoped to one `(host, port)` connection attempt.
     * Invokes [onUntrusted] before returning `NOT_INCLUDED` or `CHANGED` so the caller can
     * rethrow the exact [SftpUntrustedHostException] with full fingerprint details.
     */
    fun createRepository(
        host: String,
        port: Int,
        entityKnownKey: String,
        onUntrusted: (SftpUntrustedHostException) -> Unit
    ): HostKeyRepository = object : HostKeyRepository {
        override fun check(checkHost: String?, key: ByteArray?): Int {
            if (key == null) return HostKeyRepository.NOT_INCLUDED
            val actualFp = computeSha256Fingerprint(key)
            val keyType = parseKeyAlgorithm(key)
            val trustedFp = getTrustedFingerprint(host, port, entityKnownKey)
            return when {
                trustedFp == null -> {
                    onUntrusted(SftpUntrustedHostException(host, port, keyType, actualFp, null))
                    HostKeyRepository.NOT_INCLUDED
                }
                trustedFp == actualFp -> HostKeyRepository.OK
                else -> {
                    onUntrusted(SftpUntrustedHostException(host, port, keyType, actualFp, trustedFp))
                    HostKeyRepository.CHANGED
                }
            }
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) {}
        override fun remove(host: String?, type: String?) {}
        override fun remove(host: String?, type: String?, key: ByteArray?) {}
        override fun getKnownHostsRepositoryID(): String = "cloudsync_tofu_store"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}

package com.cloudsync.backup.ui.remote

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.R
import com.cloudsync.backup.data.db.AppDatabase
import com.cloudsync.backup.data.db.RemoteConnectionEntity
import com.cloudsync.backup.data.model.RemoteType
import com.cloudsync.backup.data.model.SftpAuthType
import com.cloudsync.backup.data.storage.SftpHostTrustStore
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.data.storage.StorageClientCache
import com.cloudsync.backup.data.storage.StorageClientFactory
import com.cloudsync.backup.databinding.ActivityAddRemoteBinding
import com.cloudsync.backup.ui.browser.DirectoryListingCache
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AddRemoteActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAddRemoteBinding
    private var selectedType = RemoteType.SFTP
    private var selectedAuth = SftpAuthType.PASSWORD
    private var editingId: Long = -1L
    /** Preserves cache policy, rootPath, createdAt, and trusted host key when editing. */
    private var existingEntity: RemoteConnectionEntity? = null
    private var confirmedHostFingerprint: String? = null
    private var confirmedHostEndpoint: String? = null
    private var loadedExistingOnce = false

    private val pickKeyFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            try {
                val text = contentResolver.openInputStream(it)?.bufferedReader()?.readText() ?: ""
                binding.editSftpKey.setText(text)
            } catch (e: Exception) {
                Toast.makeText(this, "读取私钥文件失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAddRemoteBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.scrollForm
        )
        setSupportActionBar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        editingId = intent.getLongExtra("connectionId", -1L)
        if (editingId >= 0) {
            binding.toolbar.title = "编辑远端存储"
        }

        setupTabs()
        setupAuthToggle()
        binding.btnImportKeyFile.setOnClickListener { pickKeyFile.launch("*/*") }
        binding.btnTestConnection.setOnClickListener { testConnection() }
        binding.btnSaveConnection.setOnClickListener { saveConnection() }

        if (savedInstanceState != null) {
            loadedExistingOnce = savedInstanceState.getBoolean("loadedExistingOnce", false)
            confirmedHostFingerprint = savedInstanceState.getString("confirmedHostFingerprint")
            confirmedHostEndpoint = savedInstanceState.getString("confirmedHostEndpoint")
            val savedType = savedInstanceState.getString("selectedType")?.let {
                runCatching { RemoteType.valueOf(it) }.getOrNull()
            } ?: RemoteType.SFTP
            val savedAuth = savedInstanceState.getString("selectedAuth")?.let {
                runCatching { SftpAuthType.valueOf(it) }.getOrNull()
            } ?: SftpAuthType.PASSWORD
            when (savedType) {
                RemoteType.SFTP -> binding.tabSftp.performClick()
                RemoteType.WEBDAV -> binding.tabWebdav.performClick()
                RemoteType.S3 -> binding.tabS3.performClick()
            }
            if (savedAuth == SftpAuthType.PRIVATE_KEY) binding.btnAuthKey.performClick()
            else binding.btnAuthPassword.performClick()
            if (editingId >= 0) {
                // Reload base entity metadata only without overwriting user-edited text fields!
                lifecycleScope.launch {
                    existingEntity = withContext(Dispatchers.IO) {
                        AppDatabase.get(this@AddRemoteActivity).remoteConnectionDao().getById(editingId)
                    }
                }
            }
        } else if (editingId >= 0) {
            loadExisting(editingId)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("loadedExistingOnce", loadedExistingOnce)
        outState.putString("selectedType", selectedType.name)
        outState.putString("selectedAuth", selectedAuth.name)
        outState.putString("confirmedHostFingerprint", confirmedHostFingerprint)
        outState.putString("confirmedHostEndpoint", confirmedHostEndpoint)
    }

    private fun setupTabs() {
        fun select(type: RemoteType) {
            selectedType = type
            val activeColor = ContextCompat.getColor(this, R.color.primary)
            val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
            binding.tabSftp.setBackgroundResource(if (type == RemoteType.SFTP) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.tabSftp.setTextColor(if (type == RemoteType.SFTP) activeColor else inactiveColor)
            binding.tabWebdav.setBackgroundResource(if (type == RemoteType.WEBDAV) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.tabWebdav.setTextColor(if (type == RemoteType.WEBDAV) activeColor else inactiveColor)
            binding.tabS3.setBackgroundResource(if (type == RemoteType.S3) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.tabS3.setTextColor(if (type == RemoteType.S3) activeColor else inactiveColor)
            binding.groupSftp.visibility = if (type == RemoteType.SFTP) View.VISIBLE else View.GONE
            binding.groupWebdav.visibility = if (type == RemoteType.WEBDAV) View.VISIBLE else View.GONE
            binding.groupS3.visibility = if (type == RemoteType.S3) View.VISIBLE else View.GONE
        }
        binding.tabSftp.setOnClickListener { select(RemoteType.SFTP) }
        binding.tabWebdav.setOnClickListener { select(RemoteType.WEBDAV) }
        binding.tabS3.setOnClickListener { select(RemoteType.S3) }
        select(RemoteType.SFTP)
    }

    private fun setupAuthToggle() {
        fun select(auth: SftpAuthType) {
            selectedAuth = auth
            val activeColor = ContextCompat.getColor(this, R.color.primary)
            val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
            binding.btnAuthPassword.setBackgroundResource(if (auth == SftpAuthType.PASSWORD) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.btnAuthPassword.setTextColor(if (auth == SftpAuthType.PASSWORD) activeColor else inactiveColor)
            binding.btnAuthKey.setBackgroundResource(if (auth == SftpAuthType.PRIVATE_KEY) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
            binding.btnAuthKey.setTextColor(if (auth == SftpAuthType.PRIVATE_KEY) activeColor else inactiveColor)
            binding.boxSftpPassword.visibility = if (auth == SftpAuthType.PASSWORD) View.VISIBLE else View.GONE
            binding.boxSftpKey.visibility = if (auth == SftpAuthType.PRIVATE_KEY) View.VISIBLE else View.GONE
        }
        binding.btnAuthPassword.setOnClickListener { select(SftpAuthType.PASSWORD) }
        binding.btnAuthKey.setOnClickListener { select(SftpAuthType.PRIVATE_KEY) }
        select(SftpAuthType.PASSWORD)
    }

    private fun loadExisting(id: Long) {
        lifecycleScope.launch {
            val conn = withContext(Dispatchers.IO) {
                AppDatabase.get(this@AddRemoteActivity).remoteConnectionDao().getById(id)
            } ?: return@launch
            existingEntity = conn
            loadedExistingOnce = true
            confirmedHostFingerprint = conn.sftpKnownHostKey.ifBlank { null }
            confirmedHostEndpoint = if (conn.sftpKnownHostKey.isNotBlank()) {
                "${conn.host.trim().lowercase()}:${conn.port}"
            } else {
                null
            }

            binding.editDisplayName.setText(conn.displayName)
            when (conn.type) {
                RemoteType.SFTP -> binding.tabSftp.performClick()
                RemoteType.WEBDAV -> binding.tabWebdav.performClick()
                RemoteType.S3 -> binding.tabS3.performClick()
            }
            binding.editSftpHost.setText(conn.host)
            binding.editSftpPort.setText(conn.port.toString())
            binding.editSftpUser.setText(conn.username)
            if (conn.sftpAuthType == SftpAuthType.PRIVATE_KEY) binding.btnAuthKey.performClick()
            binding.editSftpPassword.setText(conn.password)
            binding.editSftpKey.setText(conn.privateKey)
            binding.editSftpPassphrase.setText(conn.privateKeyPassphrase)
            binding.editWebdavUrl.setText(conn.webdavUrl)
            binding.editWebdavUser.setText(conn.webdavUsername)
            binding.editWebdavPassword.setText(conn.webdavPassword)
            binding.editS3Endpoint.setText(conn.s3Endpoint)
            binding.editS3AccessKey.setText(conn.s3AccessKey)
            binding.editS3SecretKey.setText(conn.s3SecretKey)
            binding.editS3Bucket.setText(conn.s3Bucket)
            binding.checkS3PathStyle.isChecked = conn.s3PathStyle
        }
    }

    private fun buildEntity(): RemoteConnectionEntity {
        val base = existingEntity
        val newHost = binding.editSftpHost.text?.toString()?.trim() ?: ""
        val newPort = binding.editSftpPort.text?.toString()?.toIntOrNull() ?: 22
        val targetEndpoint = "${newHost.lowercase()}:$newPort"
        val hostUnchanged = base != null && base.host.trim().equals(newHost, ignoreCase = true) && base.port == newPort
        val validConfirmedFp = if (confirmedHostEndpoint == targetEndpoint) confirmedHostFingerprint else null
        val knownHostKey = validConfirmedFp
            ?: SftpHostTrustStore.getTrustedFingerprint(newHost, newPort, if (hostUnchanged) base?.sftpKnownHostKey ?: "" else "")
            ?: ""

        return (base ?: RemoteConnectionEntity(
            id = if (editingId >= 0) editingId else 0,
            displayName = defaultName(),
            type = selectedType
        )).copy(
            id = if (editingId >= 0) editingId else 0,
            displayName = binding.editDisplayName.text?.toString()?.trim()?.ifBlank { defaultName() } ?: defaultName(),
            type = selectedType,
            host = newHost,
            port = newPort,
            username = binding.editSftpUser.text?.toString()?.trim() ?: "",
            sftpAuthType = selectedAuth,
            password = binding.editSftpPassword.text?.toString() ?: "",
            privateKey = binding.editSftpKey.text?.toString() ?: "",
            privateKeyPassphrase = binding.editSftpPassphrase.text?.toString() ?: "",
            sftpKnownHostKey = knownHostKey,
            webdavUrl = binding.editWebdavUrl.text?.toString()?.trim() ?: "",
            webdavUsername = binding.editWebdavUser.text?.toString()?.trim() ?: "",
            webdavPassword = binding.editWebdavPassword.text?.toString() ?: "",
            s3Endpoint = binding.editS3Endpoint.text?.toString()?.trim() ?: "",
            s3AccessKey = binding.editS3AccessKey.text?.toString()?.trim() ?: "",
            s3SecretKey = binding.editS3SecretKey.text?.toString() ?: "",
            s3Bucket = binding.editS3Bucket.text?.toString()?.trim() ?: "",
            s3PathStyle = binding.checkS3PathStyle.isChecked
        )
    }

    private fun defaultName(): String = when (selectedType) {
        RemoteType.SFTP -> binding.editSftpHost.text?.toString()?.trim()?.ifBlank { "SFTP 连接" } ?: "SFTP 连接"
        RemoteType.WEBDAV -> "WebDAV 连接"
        RemoteType.S3 -> binding.editS3Bucket.text?.toString()?.trim()?.ifBlank { "S3 连接（全部存储桶）" } ?: "S3 连接"
    }

    private fun testConnection() {
        val entity = buildEntity()
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            var client: StorageClient? = null
            try {
                client = withContext(Dispatchers.IO) {
                    val c = StorageClientFactory.create(entity)
                    c.testConnection()
                    c
                }
                Toast.makeText(this@AddRemoteActivity, "连接成功！", Toast.LENGTH_SHORT).show()
            } catch (e: SftpUntrustedHostException) {
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@AddRemoteActivity,
                    err = e,
                    connectionId = editingId,
                    onTrusted = { fp ->
                        confirmedHostFingerprint = fp
                        confirmedHostEndpoint = "${e.host.trim().lowercase()}:${e.port}"
                        testConnection()
                    }
                )
            } catch (e: Exception) {
                Toast.makeText(this@AddRemoteActivity, "连接失败：${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                try { client?.close() } catch (_: Exception) {}
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun saveConnection() {
        val entity = buildEntity()
        if (selectedType == RemoteType.SFTP && entity.host.isBlank()) {
            Toast.makeText(this, "请填写主机地址", Toast.LENGTH_SHORT).show(); return
        }
        if (selectedType == RemoteType.WEBDAV && entity.webdavUrl.isBlank()) {
            Toast.makeText(this, "请填写 WebDAV 地址", Toast.LENGTH_SHORT).show(); return
        }
        if (selectedType == RemoteType.S3 && entity.s3Endpoint.isBlank()) {
            Toast.makeText(this, "请填写 Endpoint", Toast.LENGTH_SHORT).show(); return
        }

        // For SFTP connections without a trusted fingerprint yet, probe host fingerprint before saving
        // so first-time setup verifies server identity right away as described in the user guide.
        if (selectedType == RemoteType.SFTP && entity.sftpKnownHostKey.isBlank()) {
            binding.progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                var client: StorageClient? = null
                try {
                    client = withContext(Dispatchers.IO) {
                        val c = StorageClientFactory.create(entity)
                        c.testConnection()
                        c
                    }
                    persistAndFinish(buildEntity())
                } catch (e: SftpUntrustedHostException) {
                    SftpHostKeyDialogHelper.showTrustPrompt(
                        activity = this@AddRemoteActivity,
                        err = e,
                        connectionId = editingId,
                        onTrusted = { fp ->
                            confirmedHostFingerprint = fp
                            confirmedHostEndpoint = "${e.host.trim().lowercase()}:${e.port}"
                            lifecycleScope.launch { persistAndFinish(buildEntity()) }
                        }
                    )
                } catch (e: Exception) {
                    // Server might be offline when editing; allow saving anyway after informing user.
                    Toast.makeText(this@AddRemoteActivity, "暂无法校验主机指纹（${e.message}），将在首次打开时确认", Toast.LENGTH_LONG).show()
                    persistAndFinish(entity)
                } finally {
                    try { client?.close() } catch (_: Exception) {}
                    binding.progressBar.visibility = View.GONE
                }
            }
            return
        }

        lifecycleScope.launch { persistAndFinish(entity) }
    }

    private suspend fun persistAndFinish(entity: RemoteConnectionEntity) {
        withContext(Dispatchers.IO) {
            val dao = AppDatabase.get(this@AddRemoteActivity).remoteConnectionDao()
            if (editingId >= 0) dao.update(entity) else dao.insert(entity)
        }
        if (editingId >= 0) {
            StorageClientCache.invalidateRemote(editingId)
            DirectoryListingCache.invalidateRemote(editingId)
        }
        Toast.makeText(this@AddRemoteActivity, "已保存", Toast.LENGTH_SHORT).show()
        finish()
    }
}

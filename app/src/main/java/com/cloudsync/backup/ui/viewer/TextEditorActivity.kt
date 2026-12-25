package com.cloudsync.backup.ui.viewer

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cloudsync.backup.R
import com.cloudsync.backup.data.cache.RemoteFileCacheManager
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.storage.SftpUntrustedHostException
import com.cloudsync.backup.data.storage.StorageClient
import com.cloudsync.backup.databinding.ActivityTextEditorBinding
import com.cloudsync.backup.ui.common.SftpHostKeyDialogHelper
import com.cloudsync.backup.ui.common.UiInsetsHelper
import com.cloudsync.backup.util.ViewerClientResolver
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

class TextEditorActivity : AppCompatActivity() {
    companion object {
        private const val WARN_FILE_BYTES = 3L * 1024 * 1024
        private const val MAX_EDITABLE_BYTES = 16L * 1024 * 1024
    }

    private lateinit var binding: ActivityTextEditorBinding
    private var client: StorageClient? = null
    private lateinit var path: String
    private var fileName: String = "文本编辑"
    private var itemSize: Long = 0L
    private var itemModifiedAt: Long = 0L
    private var isRemote = false
    private var connectionId = -1L
    private var dirty = false
    private var loaded = false
    private var readOnly = false
    private var detectedCharsetName: String = "UTF-8"
    private var hasUtf8Bom: Boolean = false
    private var menuSaveItem: MenuItem? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTextEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsetsHelper.enableEdgeToEdge(
            activity = this,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.scrollEditor
        )

        isRemote = intent.getBooleanExtra("isRemote", false)
        connectionId = intent.getLongExtra("connectionId", -1L)
        path = intent.getStringExtra("path") ?: ""
        readOnly = intent.getBooleanExtra("readOnly", false)
        fileName = intent.getStringExtra("fileName") ?: "文本编辑"
        itemSize = intent.getLongExtra("itemSize", 0L)
        itemModifiedAt = intent.getLongExtra("itemModifiedAt", 0L)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.title = if (readOnly) "$fileName（预览）" else fileName
        binding.toolbar.setNavigationOnClickListener { confirmExitIfDirty() }

        onBackPressedDispatcher.addCallback(this) {
            confirmExitIfDirty()
        }

        binding.editText.isEnabled = !readOnly
        binding.editText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (loaded && !readOnly) {
                    dirty = true
                    updateSaveButtonState()
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        if (savedInstanceState != null && savedInstanceState.getBoolean("loaded", false)) {
            // Preserve user's in-progress edits across screen rotation / theme change!
            loaded = true
            dirty = savedInstanceState.getBoolean("dirty", false)
            detectedCharsetName = savedInstanceState.getString("detectedCharsetName") ?: "UTF-8"
            hasUtf8Bom = savedInstanceState.getBoolean("hasUtf8Bom", false)
            binding.progressBar.visibility = View.GONE
            lifecycleScope.launch {
                runCatching {
                    client = withContext(Dispatchers.IO) {
                        ViewerClientResolver.resolveShared(this@TextEditorActivity, isRemote, connectionId)
                    }
                }
            }
            return
        }

        checkSizeAndLoad(confirmedLarge = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("loaded", loaded)
        outState.putBoolean("dirty", dirty)
        outState.putString("detectedCharsetName", detectedCharsetName)
        outState.putBoolean("hasUtf8Bom", hasUtf8Bom)
    }

    private fun confirmExitIfDirty() {
        if (!dirty || readOnly) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("未保存的修改")
            .setMessage("当前文本已有修改尚未保存，是否在退出前保存？")
            .setPositiveButton("保存并退出") { _, _ -> save(finishAfterSave = true) }
            .setNegativeButton("放弃修改") { _, _ -> finish() }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun checkSizeAndLoad(confirmedLarge: Boolean) {
        val knownSize = if (!isRemote) runCatching { File(path).length() }.getOrDefault(itemSize) else itemSize
        if (knownSize > MAX_EDITABLE_BYTES) {
            binding.progressBar.visibility = View.GONE
            AlertDialog.Builder(this)
                .setTitle("文件过大")
                .setMessage("该文件大小约 ${knownSize / (1024 * 1024)} MB，超过编辑器安全上限（16 MB），为防止内存溢出暂不支持直接打开。")
                .setPositiveButton("返回") { _, _ -> finish() }
                .setCancelable(false)
                .show()
            return
        }
        if (!confirmedLarge && knownSize > WARN_FILE_BYTES) {
            binding.progressBar.visibility = View.GONE
            AlertDialog.Builder(this)
                .setTitle("文件较大")
                .setMessage("这个文件约 ${knownSize / 1024} KB，一次性加载可能会比较卡顿。是否继续打开？")
                .setPositiveButton("继续打开") { _, _ -> checkSizeAndLoad(confirmedLarge = true) }
                .setNegativeButton("取消") { _, _ -> finish() }
                .setCancelable(false)
                .show()
            return
        }
        loadContent()
    }

    private data class DecodedText(
        val text: String,
        val charsetName: String,
        val hasUtf8Bom: Boolean,
        val isLikelyBinary: Boolean
    )

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val r = input.read(buf)
            if (r == -1) break
            total += r
            if (total > maxBytes) {
                throw IOException("文件体积超过编辑器 16 MB 安全上限")
            }
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private fun decodeBytesPreservingCharset(raw: ByteArray): DecodedText {
        if (raw.isEmpty()) return DecodedText("", "UTF-8", false, false)

        // 1. Check explicit BOMs first.
        if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            val str = String(raw, 3, raw.size - 3, Charsets.UTF_8)
            return DecodedText(str, "UTF-8", true, false)
        }
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
            val str = String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
            return DecodedText(str, "UTF-16LE", false, false)
        }
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            val str = String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
            return DecodedText(str, "UTF-16BE", false, false)
        }

        // Check NUL bytes in sample (true binary files vs multibyte text).
        val sampleLen = minOf(raw.size, 8000)
        var nulCount = 0
        for (i in 0 until sampleLen) {
            if (raw[i] == 0.toByte()) nulCount++
        }
        if (nulCount > 0) {
            return DecodedText(String(raw, Charsets.UTF_8), "UTF-8", false, true)
        }

        // 2. Try strict UTF-8 decoding.
        val strictUtf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        }.getOrNull()
        if (strictUtf8 != null) {
            return DecodedText(strictUtf8, "UTF-8", false, false)
        }

        // 3. Fallback to GB18030 (superset of GBK/GB2312) for Chinese legacy text files.
        val gbCharset = runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
        val gbDecoded = runCatching {
            gbCharset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        }.getOrNull()
        if (gbDecoded != null) {
            return DecodedText(gbDecoded, gbCharset.name(), false, false)
        }

        val fallback = String(raw, Charsets.UTF_8)
        return DecodedText(fallback, "UTF-8", false, looksBinary(fallback))
    }

    private fun loadContent() {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                client = withContext(Dispatchers.IO) {
                    ViewerClientResolver.resolveShared(this@TextEditorActivity, isRemote, connectionId)
                }
                val decoded = withContext(Dispatchers.IO) {
                    val rawBytes: ByteArray = if (isRemote) {
                        val item = FileItem(fileName, path, false, itemSize, itemModifiedAt, true)
                        val cached = RemoteFileCacheManager.getOrDownloadFile(
                            this@TextEditorActivity,
                            connectionId,
                            item,
                            client!!
                        )
                        try {
                            cached.file.inputStream().use { readBoundedBytes(it, MAX_EDITABLE_BYTES.toInt()) }
                        } finally {
                            if (!cached.isPersistentCache) {
                                runCatching { cached.file.delete() }
                            }
                        }
                    } else {
                        File(path).inputStream().use { readBoundedBytes(it, MAX_EDITABLE_BYTES.toInt()) }
                    }
                    decodeBytesPreservingCharset(rawBytes)
                }
                detectedCharsetName = decoded.charsetName
                hasUtf8Bom = decoded.hasUtf8Bom
                binding.progressBar.visibility = View.GONE
                if (decoded.isLikelyBinary) {
                    AlertDialog.Builder(this@TextEditorActivity)
                        .setTitle("可能不是文本文件")
                        .setMessage("这个文件看起来包含二进制内容，用文本方式打开可能显示为乱码，保存会覆盖原文件。是否仍要继续？")
                        .setPositiveButton("继续打开") { _, _ ->
                            binding.editText.setText(decoded.text)
                            loaded = true
                        }
                        .setNegativeButton("取消") { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                } else {
                    binding.editText.setText(decoded.text)
                    loaded = true
                }
            } catch (e: SftpUntrustedHostException) {
                binding.progressBar.visibility = View.GONE
                SftpHostKeyDialogHelper.showTrustPrompt(
                    activity = this@TextEditorActivity,
                    err = e,
                    connectionId = connectionId,
                    onTrusted = { loadContent() },
                    onRejected = { finish() }
                )
            } catch (e: Exception) {
                binding.progressBar.visibility = View.GONE
                Toast.makeText(this@TextEditorActivity, "打开失败：${e.message}", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.text_editor_menu, menu)
        menuSaveItem = menu.findItem(R.id.action_save)
        if (readOnly) {
            menuSaveItem?.isVisible = false
        } else {
            updateSaveButtonState()
        }
        return true
    }

    private fun updateSaveButtonState() {
        val item = menuSaveItem ?: return
        item.isEnabled = dirty
        item.icon?.alpha = if (dirty) 255 else 90
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_save) save(finishAfterSave = false)
        return true
    }

    private fun save(finishAfterSave: Boolean) {
        val content = binding.editText.text.toString()
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val c = client ?: ViewerClientResolver.resolveShared(this@TextEditorActivity, isRemote, connectionId)
                        .also { client = it }
                    val charset = runCatching { Charset.forName(detectedCharsetName) }.getOrDefault(Charsets.UTF_8)
                    val encodedBody = content.toByteArray(charset)
                    val finalBytes = when {
                        hasUtf8Bom && charset == Charsets.UTF_8 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + encodedBody
                        charset == Charsets.UTF_16LE -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + encodedBody
                        charset == Charsets.UTF_16BE -> byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + encodedBody
                        else -> encodedBody
                    }
                    ByteArrayInputStream(finalBytes).use { bais ->
                        c.writeStream(path, bais, finalBytes.size.toLong(), System.currentTimeMillis())
                    }
                    if (isRemote) RemoteFileCacheManager.invalidate(this@TextEditorActivity, connectionId, path)
                }
                dirty = false
                updateSaveButtonState()
                setResult(RESULT_OK)
                Toast.makeText(this@TextEditorActivity, "已保存", Toast.LENGTH_SHORT).show()
                if (finishAfterSave) finish()
            } catch (e: Exception) {
                Toast.makeText(this@TextEditorActivity, "保存失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun looksBinary(content: String): Boolean {
        val sample = content.take(8000)
        if (sample.isEmpty()) return false
        var suspicious = 0
        for (c in sample) {
            if (c == '\u0000' || c == '\uFFFD') suspicious++
        }
        return suspicious.toDouble() / sample.length > 0.01
    }
}

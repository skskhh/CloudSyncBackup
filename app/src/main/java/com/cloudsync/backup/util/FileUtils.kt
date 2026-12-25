package com.cloudsync.backup.util

import com.cloudsync.backup.R
import com.cloudsync.backup.data.model.FileItem
import com.cloudsync.backup.data.model.FileKind
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.ln
import kotlin.math.pow

object FileUtils {
    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(0, units.size - 1)
        return String.format(Locale.getDefault(), "%.2f %s", bytes / 1024.0.pow(digitGroups.toDouble()), units[digitGroups])
    }

    // SimpleDateFormat is neither thread-safe nor cheap to construct, and formatDate() is
    // called from onBindViewHolder — twice per row — on every scroll frame. A ThreadLocal
    // instance is reused instead of allocating a new formatter per call (list adapter binding
    // is main-thread-only in this app, but ThreadLocal keeps this safe even if that changes).
    private val dateFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    fun formatDate(millis: Long): String {
        if (millis <= 0) return "--"
        return dateFormat.get()!!.format(Date(millis))
    }

    /** e.g. "3.20 MB/s". Reuses the same unit ladder as [formatSize]. */
    fun formatSpeed(bytesPerSecond: Long): String = "${formatSize(bytesPerSecond)}/s"

    /** e.g. "剩余 1 分 30 秒" / "剩余 45 秒". Returns "" when [seconds] is null (not yet known). */
    fun formatEta(seconds: Long?): String {
        if (seconds == null) return ""
        if (seconds <= 0) return "即将完成"
        val m = seconds / 60
        val s = seconds % 60
        return if (m > 0) "剩余 ${m} 分 ${s} 秒" else "剩余 ${s} 秒"
    }

    private val DOC_EXTENSIONS = setOf("doc", "docx")
    private val SHEET_EXTENSIONS = setOf("xls", "xlsx", "csv")
    private val PPT_EXTENSIONS = setOf("ppt", "pptx")
    private val APK_EXTENSIONS = setOf("apk")

    /** Actual programming-language / markup / structured config-and-data files — gets the
     *  "&lt;/&gt;" code icon. This covers JSON/YAML/XML/INI-style config alongside real source
     *  code, since these are all authored and read like code in practice. Free-form prose
     *  (txt, md, log, rtf, ...) still falls through to the plain-text "notes" icon; see
     *  [FileItem.TEXT_EXTENSIONS]. */
    private val CODE_EXTENSIONS = setOf(
        "js", "jsx", "ts", "tsx", "mjs", "cjs", "vue",
        "java", "kt", "kts", "gradle", "groovy",
        "py", "rb", "php", "go", "rs", "swift", "c", "h", "cpp", "cc", "hpp",
        "cs", "m", "mm", "scala", "lua", "r", "pl", "pm", "dart",
        "sh", "bash", "zsh", "bat", "cmd", "ps1", "sql",
        "html", "htm", "css", "scss", "sass", "less",
        "json", "xml", "yaml", "yml", "ini", "conf", "cfg", "toml", "properties", "plist"
    )

    /** Icon shown in the file browser. This purposely looks at the file's extension directly
     *  (rather than only [FileItem.kind]) so visually-distinct types — Word vs. a spreadsheet vs.
     *  plain source code, all of which are [FileKind.TEXT] for "which viewer opens it" purposes —
     *  still get their own recognizable icon. [FileItem.kind] itself is left untouched, so open
     *  behaviour, caching policy, etc. are unaffected by this. */
    fun iconFor(item: FileItem): Int {
        if (item.isDirectory) return R.drawable.ic_folder
        val lowerName = item.name.lowercase()
        val ext = item.name.substringAfterLast('.', "").lowercase()
        return when {
            item.kind == FileKind.IMAGE -> R.drawable.ic_image
            item.kind == FileKind.VIDEO -> R.drawable.ic_video
            item.kind == FileKind.AUDIO -> R.drawable.ic_audio
            item.kind == FileKind.PDF -> R.drawable.ic_pdf
            ext in DOC_EXTENSIONS -> R.drawable.ic_word
            ext in SHEET_EXTENSIONS -> R.drawable.ic_spreadsheet
            ext in PPT_EXTENSIONS -> R.drawable.ic_ppt
            ext in APK_EXTENSIONS -> R.drawable.ic_apk
            item.kind == FileKind.ARCHIVE -> R.drawable.ic_archive
            ext in CODE_EXTENSIONS -> R.drawable.ic_code
            item.kind == FileKind.TEXT || FileItem.TEXT_FILENAMES.contains(lowerName) -> R.drawable.ic_text
            else -> R.drawable.ic_file_generic
        }
    }
}

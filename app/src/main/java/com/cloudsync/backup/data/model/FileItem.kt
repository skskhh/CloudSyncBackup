package com.cloudsync.backup.data.model

/** File type categories used to decide icon / viewer behaviour */
enum class FileKind { FOLDER, IMAGE, VIDEO, AUDIO, TEXT, PDF, ARCHIVE, OTHER }

/**
 * A single item (file or folder) shown in the browser list.
 * [path] is the full absolute path on the local device, or the remote path
 * relative to the connection root (always using '/' separators).
 */
data class FileItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val isRemote: Boolean
) {
    val kind: FileKind
        get() {
            if (isDirectory) return FileKind.FOLDER
            val lowerName = name.lowercase()
            if (TEXT_FILENAMES.contains(lowerName)) return FileKind.TEXT
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext.isEmpty()) return FileKind.OTHER
            return when (ext) {
                "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic" -> FileKind.IMAGE
                "mp4", "mkv", "avi", "mov", "webm", "3gp", "flv" -> FileKind.VIDEO
                "mp3", "wav", "flac", "aac", "ogg", "m4a" -> FileKind.AUDIO
                "pdf" -> FileKind.PDF
                in TEXT_EXTENSIONS -> FileKind.TEXT
                "zip", "rar", "7z", "tar", "gz", "bz2", "tgz", "tbz2" -> FileKind.ARCHIVE
                else -> FileKind.OTHER
            }
        }

    companion object {
        /** Filenames (no dot, or dot-prefixed) that are plain text even without a
         *  "normal" extension — mirrors what desktop Notepad-style editors treat as text. */
        val TEXT_FILENAMES = setOf(
            "dockerfile", "makefile", "cmakelists.txt", "rakefile", "gemfile", "procfile",
            "license", "license.txt", "readme", "notice", "authors", "changelog", "changelog.md",
            "todo", ".gitignore", ".gitattributes", ".gitmodules", ".editorconfig", ".env",
            ".npmrc", ".babelrc", ".eslintrc", ".prettierrc", ".dockerignore", ".flake8",
            ".htaccess", ".bash_profile", ".bashrc", ".zshrc", ".profile"
        )

        /** Extensions treated as plain text and opened in the built-in text editor,
         *  covering markup/config/data formats plus common source-code file types. */
        val TEXT_EXTENSIONS = setOf(
            // plain text / docs / logs / data
            "txt", "md", "markdown", "log", "csv", "tsv", "rtf",
            // structured data / config
            "json", "xml", "yaml", "yml", "ini", "conf", "cfg", "toml", "properties",
            "plist",
            // web
            "html", "htm", "css", "scss", "sass", "less", "svg",
            // scripting / programming languages
            "js", "jsx", "ts", "tsx", "mjs", "cjs", "vue",
            "java", "kt", "kts", "gradle", "groovy",
            "py", "rb", "php", "go", "rs", "swift", "c", "h", "cpp", "cc", "hpp",
            "cs", "m", "mm", "scala", "lua", "r", "pl", "pm", "dart",
            // shell / scripts
            "sh", "bash", "zsh", "bat", "cmd", "ps1",
            // build / misc
            "sql", "diff", "patch", "tex", "vtt", "srt"
        )
    }
}

/**
 * Direction mode for a scheduled backup task, matches the four options in the UI.
 * All four are one-way (source -> destination). `SYNC_*` additionally deletes destination
 * files that no longer exist at the source, so the destination becomes an exact mirror of
 * the source; it does NOT pull the destination's own independent changes back, and does not
 * do any conflict resolution — a file that only ever existed at the destination is
 * indistinguishable from one the source deleted, and gets deleted either way. `COPY_*` never
 * deletes anything at the destination.
 */
enum class BackupDirection {
    SYNC_LOCAL_TO_REMOTE,   // 同步本地到云端 (one-way mirror: local -> remote, deletes remote-only files)
    SYNC_REMOTE_TO_LOCAL,   // 同步远端到本地 (one-way mirror: remote -> local, deletes local-only files)
    COPY_LOCAL_TO_REMOTE,   // 复制本地到云端 (one-way push of new/changed files, no deletion)
    COPY_REMOTE_TO_LOCAL    // 复制远端到本地 (one-way pull of new/changed files, no deletion)
}

enum class RemoteType { SFTP, WEBDAV, S3 }

enum class SftpAuthType { PASSWORD, PRIVATE_KEY }

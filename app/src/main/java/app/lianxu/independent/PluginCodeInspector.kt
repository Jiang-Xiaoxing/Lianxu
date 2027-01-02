package app.lianxu.independent

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.zip.ZipFile

internal data class InspectedPluginFile(
    val path: String,
    val bytes: Int,
    val content: String,
    val truncated: Boolean,
)

internal data class PluginCodeInspection(
    val files: List<InspectedPluginFile>,
    val skippedPaths: List<String>,
    val totalBytes: Int,
    val truncated: Boolean,
    val oversizeForClipboard: Boolean,
) {
    fun formatForExport(): String = buildString {
        for (f in files) {
            append("=== ").append(f.path).append(" (").append(f.bytes).append(" B")
            if (f.truncated) append(", truncated")
            append(") ===\n")
            append(f.content)
            if (!f.content.endsWith('\n')) append('\n')
            append('\n')
        }
        if (skippedPaths.isNotEmpty()) {
            append("=== Skipped (binary/over-limit) ===\n")
            skippedPaths.forEach { append("- ").append(it).append('\n') }
        }
    }
}

/** Read-only bounded text code inspector for verified staged ZIPs and immutable installed dirs. */
internal object PluginCodeInspector {
    const val MAX_FILE_BYTES = 128 * 1024
    const val MAX_TOTAL_BYTES = 512 * 1024
    const val CLIPBOARD_SAFE_BYTES = 128 * 1024
    val TEXT_EXTENSIONS = setOf("json", "js", "mjs", "html", "htm", "css", "md", "txt")

    private fun isTextPath(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in TEXT_EXTENSIONS
    }

    fun inspectZip(zipFile: File): PluginCodeInspection {
        val entries = PluginInstaller.scanCentralDirectory(zipFile).sortedBy { it.normalizedPath }
        val files = mutableListOf<InspectedPluginFile>()
        val skipped = mutableListOf<String>()
        var total = 0
        var anyTruncated = false

        ZipFile(zipFile).use { zf ->
            for (entry in entries) {
                if (!isTextPath(entry.normalizedPath)) {
                    skipped += entry.normalizedPath
                    continue
                }
                if (total >= MAX_TOTAL_BYTES) {
                    skipped += entry.normalizedPath
                    anyTruncated = true
                    continue
                }
                val ze = zf.getEntry(entry.rawName) ?: error("插件 ZIP 条目缺失：${entry.normalizedPath}")
                require(!ze.isDirectory) { "插件条目类型异常：${entry.normalizedPath}" }
                val allowed = minOf(MAX_FILE_BYTES, MAX_TOTAL_BYTES - total)
                val out = ByteArrayOutputStream(minOf(allowed, 8192))
                var fileTruncated = false
                zf.getInputStream(ze).use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val remain = allowed - out.size()
                        if (remain <= 0) {
                            if (input.read() >= 0) fileTruncated = true
                            break
                        }
                        val n = input.read(buf, 0, minOf(buf.size, remain))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                val raw = out.toByteArray()
                total += raw.size
                if (fileTruncated) anyTruncated = true
                files += InspectedPluginFile(
                    path = entry.normalizedPath,
                    bytes = raw.size,
                    content = String(raw, Charsets.UTF_8),
                    truncated = fileTruncated,
                )
            }
        }
        return PluginCodeInspection(
            files = files,
            skippedPaths = skipped,
            totalBytes = total,
            truncated = anyTruncated,
            oversizeForClipboard = anyTruncated || total > CLIPBOARD_SAFE_BYTES,
        )
    }

    fun inspectDirectory(versionDir: File): PluginCodeInspection {
        require(versionDir.exists() && versionDir.isDirectory) { "插件目录不存在" }
        require(!Files.isSymbolicLink(versionDir.toPath())) { "拒绝读取符号链接目录" }
        val canonicalRoot = versionDir.canonicalPath + File.separator
        val candidates = mutableListOf<Pair<String, File>>()

        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                require(!Files.isSymbolicLink(child.toPath())) { "插件目录包含符号链接，已拒绝读取：${child.name}" }
                val canonical = child.canonicalPath
                require(canonical.startsWith(canonicalRoot)) { "插件目录路径越界：${child.name}" }
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                val normalized = PluginManifest.normalizeRelativePath(rel)
                if (child.isDirectory) walk(child, normalized)
                else if (child.isFile) candidates += normalized to child
            }
        }
        walk(versionDir, "")

        val files = mutableListOf<InspectedPluginFile>()
        val skipped = mutableListOf<String>()
        var total = 0
        var anyTruncated = false

        for ((rel, file) in candidates.sortedBy { it.first }) {
            if (!isTextPath(rel)) {
                skipped += rel
                continue
            }
            if (total >= MAX_TOTAL_BYTES) {
                skipped += rel
                anyTruncated = true
                continue
            }
            val allowed = minOf(MAX_FILE_BYTES, MAX_TOTAL_BYTES - total)
            val out = ByteArrayOutputStream(minOf(allowed, 8192))
            var fileTruncated = false
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val remain = allowed - out.size()
                    if (remain <= 0) {
                        if (input.read() >= 0) fileTruncated = true
                        break
                    }
                    val n = input.read(buf, 0, minOf(buf.size, remain))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            val raw = out.toByteArray()
            total += raw.size
            if (fileTruncated) anyTruncated = true
            files += InspectedPluginFile(
                path = rel,
                bytes = raw.size,
                content = String(raw, Charsets.UTF_8),
                truncated = fileTruncated,
            )
        }
        return PluginCodeInspection(
            files = files,
            skippedPaths = skipped,
            totalBytes = total,
            truncated = anyTruncated,
            oversizeForClipboard = anyTruncated || total > CLIPBOARD_SAFE_BYTES,
        )
    }
}

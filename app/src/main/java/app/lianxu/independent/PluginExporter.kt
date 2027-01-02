package app.lianxu.independent

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class ExportedPluginPackage(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
) {
    val sizeBytes: Long get() = bytes.size.toLong()
}

/**
 * Pure exporter for immutable installed plugin/skill packages.
 * Reads ONLY plugin.versionDir(rootDir); never touches data/, PluginVault, bindings, or nonSecretConfig.
 */
internal object PluginExporter {
    const val SHARE_CACHE_SUBDIR = "plugin-share"
    private val UNSAFE_NAME_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]""")

    private fun sanitizeSegment(raw: String, maxLen: Int): String {
        val cleaned = UNSAFE_NAME_CHARS.replace(raw, "_").trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return ""
        return cleaned.take(maxLen).trim().let { if (it == "." || it == "..") "" else it }
    }

    fun suggestedFileName(plugin: InstalledPlugin): String {
        val safeName = sanitizeSegment(plugin.manifest.name, 48)
            .ifEmpty { sanitizeSegment(plugin.id, 48) }
            .ifEmpty { "plugin" }
        return when (plugin.sourceKind) {
            PluginSourceKind.MARKDOWN -> "$safeName.md"
            PluginSourceKind.ZIP -> {
                val safeVer = sanitizeSegment(plugin.manifest.version, 24).ifEmpty { "1.0.0" }
                "$safeName-v$safeVer.lxplugin.zip"
            }
        }
    }

    fun mimeType(sourceKind: PluginSourceKind): String = when (sourceKind) {
        PluginSourceKind.ZIP -> "application/zip"
        PluginSourceKind.MARKDOWN -> "text/markdown"
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    fun exportBytes(plugin: InstalledPlugin, rootDir: File): ExportedPluginPackage {
        val versionDir = plugin.versionDir(rootDir)
        require(versionDir.exists() && versionDir.isDirectory) { "扩展包目录不存在" }
        require(!Files.isSymbolicLink(versionDir.toPath())) { "拒绝读取符号链接目录" }
        val canonicalRoot = versionDir.canonicalPath + File.separator
        val fileName = suggestedFileName(plugin)

        return when (plugin.sourceKind) {
            PluginSourceKind.MARKDOWN -> exportMarkdown(versionDir, canonicalRoot, fileName)
            PluginSourceKind.ZIP -> exportZip(versionDir, canonicalRoot, fileName)
        }
    }

    private fun exportMarkdown(versionDir: File, canonicalRoot: String, fileName: String): ExportedPluginPackage {
        val mdFile = File(versionDir, "skills/SKILL.md")
        require(mdFile.exists() && mdFile.isFile) { "技能文件不存在" }
        require(!Files.isSymbolicLink(mdFile.toPath())) { "拒绝读取符号链接文件" }
        require(mdFile.canonicalPath.startsWith(canonicalRoot)) { "技能文件路径越界" }

        val out = ByteArrayOutputStream()
        mdFile.inputStream().use { input ->
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                require(total <= PluginManifest.MAX_MARKDOWN_BYTES) { "技能文件超过 256 KiB 上限" }
                out.write(buf, 0, n)
            }
        }
        val raw = out.toByteArray()
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            decoder.decode(ByteBuffer.wrap(raw))
        } catch (_: CharacterCodingException) {
            error("技能文件不是有效的 UTF-8 文本")
        }
        return ExportedPluginPackage(fileName, mimeType(PluginSourceKind.MARKDOWN), raw)
    }

    private fun exportZip(versionDir: File, canonicalRoot: String, fileName: String): ExportedPluginPackage {
        val candidates = mutableListOf<Pair<String, File>>()
        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                require(!Files.isSymbolicLink(child.toPath())) { "扩展包包含符号链接，已拒绝导出：${child.name}" }
                require(child.canonicalPath.startsWith(canonicalRoot)) { "扩展包路径越界：${child.name}" }
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                val normalized = PluginManifest.normalizeRelativePath(rel)
                if (child.isDirectory) walk(child, normalized)
                else if (child.isFile) candidates += normalized to child
            }
        }
        walk(versionDir, "")
        val sorted = candidates.sortedBy { it.first }
        require(sorted.isNotEmpty() && sorted.size <= PluginInstaller.MAX_ENTRIES) { "扩展包文件数量无效" }
        require(sorted.any { it.first == "manifest.json" }) { "扩展包缺少 manifest.json" }

        val out = ByteArrayOutputStream()
        var totalRaw = 0L
        ZipOutputStream(out).use { zos ->
            val buf = ByteArray(8192)
            for ((rel, file) in sorted) {
                val entry = ZipEntry(rel).apply { time = 0L }
                zos.putNextEntry(entry)
                var entryBytes = 0L
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        entryBytes += n
                        totalRaw += n
                        require(entryBytes <= PluginInstaller.MAX_ENTRY_BYTES) { "扩展包单文件超过 4 MiB 上限" }
                        require(totalRaw <= PluginInstaller.MAX_UNZIPPED_BYTES) { "扩展包总大小超过 32 MiB 上限" }
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
                require(out.size().toLong() <= PluginInstaller.MAX_ZIP_BYTES) { "导出包超过 8 MiB 上限" }
            }
        }
        val zipBytes = out.toByteArray()
        require(zipBytes.size.toLong() <= PluginInstaller.MAX_ZIP_BYTES) { "导出包超过 8 MiB 上限" }
        return ExportedPluginPackage(fileName, mimeType(PluginSourceKind.ZIP), zipBytes)
    }

    fun writeShareFile(context: Context, exported: ExportedPluginPackage): File {
        val shareRoot = File(context.cacheDir, SHARE_CACHE_SUBDIR)
        if (shareRoot.exists()) {
            shareRoot.listFiles()?.forEach { it.deleteRecursively() }
        }
        val slotDir = File(shareRoot, UUID.randomUUID().toString())
        check(slotDir.mkdirs() || slotDir.isDirectory) { "无法创建分享临时目录" }
        val safeFileName = sanitizeSegment(exported.fileName, 96).ifEmpty { "plugin-export" }
        val target = File(slotDir, safeFileName)
        val rootCanonical = shareRoot.canonicalPath + File.separator
        require(target.canonicalPath.startsWith(rootCanonical)) { "分享文件路径越界" }
        FileOutputStream(target).use { out ->
            out.write(exported.bytes)
            out.fd.sync()
        }
        return target
    }

    fun buildShareIntent(context: Context, exported: ExportedPluginPackage, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = exported.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, exported.fileName)
            clipData = ClipData.newRawUri(exported.fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun sharePackage(context: Context, exported: ExportedPluginPackage): Boolean {
        val launched = runCatching {
            val file = writeShareFile(context, exported)
            val sendIntent = buildShareIntent(context, exported, file)
            val chooser = Intent.createChooser(sendIntent, exported.fileName)
            context.startActivity(chooser)
        }.isSuccess
        if (!launched) {
            Toast.makeText(context, "无法打开分享面板", Toast.LENGTH_SHORT).show()
        }
        return launched
    }

    fun writePackageToUri(context: Context, uri: Uri, bytes: ByteArray): Boolean = try {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
        } != null
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }
}

@Composable
internal fun PluginExportSheet(
    plugin: InstalledPlugin,
    rootDir: File,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isSkill = plugin.sourceKind == PluginSourceKind.MARKDOWN
    val title = if (isSkill) "导出技能" else "导出扩展包"
    val fallbackName = remember(plugin.id, plugin.installGen) { PluginExporter.suggestedFileName(plugin) }
    val mime = remember(plugin.sourceKind) { PluginExporter.mimeType(plugin.sourceKind) }

    var exported by remember(plugin.id, plugin.installGen) { mutableStateOf<ExportedPluginPackage?>(null) }
    var preparing by remember(plugin.id, plugin.installGen) { mutableStateOf(true) }
    var failed by remember(plugin.id, plugin.installGen) { mutableStateOf(false) }
    var saving by remember(plugin.id, plugin.installGen) { mutableStateOf(false) }

    LaunchedEffect(plugin.id, plugin.installGen, rootDir) {
        preparing = true
        failed = false
        val pkg = withContext(Dispatchers.IO) {
            runCatching { PluginExporter.exportBytes(plugin, rootDir) }.getOrNull()
        }
        exported = pkg
        failed = pkg == null
        preparing = false
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val pkg = exported ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        saving = true
        scope.launch {
            val ok = try {
                withContext(Dispatchers.IO) { PluginExporter.writePackageToUri(context, uri, pkg.bytes) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                saving = false
            }
            Toast.makeText(context, if (ok) "已保存" else "保存失败", Toast.LENGTH_SHORT).show()
            if (ok) onClose()
        }
    }

    val ready = exported != null && !preparing && !saving
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = if (Paper.luminance() < .5f) .45f else .22f))
                .clickable(onClick = onClose),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Paper)
                    .clickable(enabled = false) {}
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .testTag("plugin-export-sheet"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink)
                    SoftTextButton(onClose) { Text("关闭", color = Muted) }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Chrome)
                        .border(1.dp, Line, RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        exported?.fileName ?: fallbackName,
                        Modifier.weight(1f).testTag("plugin-export-filename"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    when {
                        preparing -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Muted)
                        failed -> Text("打包失败", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                        else -> Text(
                            PluginExporter.formatSize(exported!!.sizeBytes),
                            style = MaterialTheme.typography.labelMedium,
                            color = Muted,
                            modifier = Modifier.testTag("plugin-export-size"),
                        )
                    }
                }
                Button(
                    onClick = {
                        val pkg = exported ?: return@Button
                        saving = true
                        scope.launch {
                            val ok = try {
                                withContext(Dispatchers.IO) {
                                    val file = PluginExporter.writeShareFile(context, pkg)
                                    val intent = PluginExporter.buildShareIntent(context, pkg, file)
                                    file to intent
                                }.let { (_, intent) ->
                                    runCatching { context.startActivity(Intent.createChooser(intent, pkg.fileName)) }.isSuccess
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                false
                            } finally {
                                saving = false
                            }
                            if (!ok) Toast.makeText(context, "无法打开分享面板", Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = ready,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("plugin-export-share"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) { Text("分享给好友 / 群聊") }
                OutlinedButton(
                    onClick = { saver.launch(exported?.fileName ?: fallbackName) },
                    enabled = ready,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("plugin-export-save"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Line),
                ) { Text("保存到手机", color = Ink) }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

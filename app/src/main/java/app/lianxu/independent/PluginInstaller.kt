package app.lianxu.independent

import android.content.Context
import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

internal data class StagedPluginPreview(
    val stagingId: String,
    val sourceKind: PluginSourceKind,
    val displayName: String,
    val digestSha256: String,
    val manifest: PluginManifest,
    val existingVersion: String?,
    val permissionDiff: PluginPermissionDiff,
    val expectedPrevGen: Long? = null,
)

/** Two-step bounded ZIP / standalone Markdown plugin installer with immutable version dirs. */
internal class PluginInstaller(
    private val rootDir: File,
    private val registry: PluginRegistry,
    private val vault: PluginVault? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val beforePointerCommit: (() -> Unit)? = null,
) {
    constructor(context: Context, store: Store) : this(
        rootDir = PluginStore.rootDir(context),
        registry = PluginRegistry(ProcessingRepository(store), PluginStore.rootDir(context), PluginVault(context, store.databaseName)),
        vault = PluginVault(context, store.databaseName),
    )

    companion object {
        const val MAX_ZIP_BYTES = 8L * 1024 * 1024
        const val MAX_UNZIPPED_BYTES = 32L * 1024 * 1024
        const val MAX_ENTRY_BYTES = 4L * 1024 * 1024
        const val MAX_ENTRIES = 512
        const val MAX_RATIO = 100L
        const val RATIO_CHECK_MIN_BYTES = 64L * 1024

        private val STAGING_ID_REGEX = Regex("^[a-f0-9-]{8,64}$")
        private val gson = Gson()

        private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8)
        private fun u32(b: ByteArray, at: Int) = (0..3).fold(0L) { n, i -> n or ((b[at + i].toLong() and 255) shl (8 * i)) }
        private fun readAt(f: RandomAccessFile, at: Long, n: Int): ByteArray {
            require(at >= 0 && at <= f.length() - n) { "插件 ZIP 目录越界或不完整" }
            return ByteArray(n).also { f.seek(at); f.readFully(it) }
        }

        internal data class CdEntry(val normalizedPath: String, val rawName: String, val isDir: Boolean, val compressedSize: Long)

        internal fun scanCentralDirectory(zipFile: File): List<CdEntry> = RandomAccessFile(zipFile, "r").use { f ->
            val length = f.length()
            require(length in 22..MAX_ZIP_BYTES) { "插件包大小无效或超过 8 MiB 上限" }
            require(u32(readAt(f, 0, 4), 0) == 0x04034b50L) { "插件 ZIP 文件头无效" }
            val tailSize = minOf(length, 65557L).toInt()
            val tail = readAt(f, length - tailSize, tailSize)
            val end = (tailSize - 22 downTo 0).firstOrNull { i ->
                u32(tail, i) == 0x06054b50L && i + 22 + u16(tail, i + 20) == tailSize
            } ?: error("插件 ZIP 结尾缺失或含额外尾部")
            val endAt = length - tailSize + end
            require(u16(tail, end + 4) == 0 && u16(tail, end + 6) == 0) { "暂不支持分卷 ZIP 插件" }
            val count = u16(tail, end + 10).toLong()
            val onDisk = u16(tail, end + 8).toLong()
            val size = u32(tail, end + 12)
            val offset = u32(tail, end + 16)
            require(count != 65535L && onDisk != 65535L && size != 0xffffffffL && offset != 0xffffffffL) {
                "插件包不得使用 ZIP64 扩展"
            }
            require(count in 1..MAX_ENTRIES.toLong() && count == onDisk) { "插件文件数量无效或超过 $MAX_ENTRIES" }
            require(size in 46..MAX_ZIP_BYTES && offset >= 4 && offset <= endAt && offset + size == endAt) {
                "插件 ZIP 目录边界无效"
            }

            val limit = offset + size
            var at = offset
            var actual = 0
            val seenExact = hashSetOf<String>()
            val seenLower = hashSetOf<String>()
            val entries = mutableListOf<CdEntry>()
            while (at < limit) {
                require(++actual <= count) { "插件目录实际条数超出声明" }
                require(limit - at >= 46) { "插件 ZIP 目录记录不完整" }
                val header = readAt(f, at, 46)
                require(u32(header, 0) == 0x02014b50L) { "插件 ZIP 目录记录签名无效" }
                val versionMadeBy = u16(header, 4)
                val compressedSize = u32(header, 20)
                val nameLen = u16(header, 28)
                val extraLen = u16(header, 30)
                val commentLen = u16(header, 32)
                val extAttr = u32(header, 38)
                require(nameLen in 1..240) { "插件条目录路径为空或过长" }
                val recLen = 46L + nameLen + extraLen + commentLen
                require(recLen <= limit - at) { "插件 ZIP 目录记录越界" }

                val unixType = (extAttr ushr 16) and 0xF000L
                require(unixType != 0xA000L) { "插件包不得包含符号链接" }
                val isUnix = (versionMadeBy ushr 8) == 3
                if (isUnix && unixType != 0L) {
                    require(unixType == 0x8000L || unixType == 0x4000L) { "插件包包含不支持的特殊文件类型" }
                }

                val rawBytes = readAt(f, at + 46, nameLen)
                val rawName = String(rawBytes, Charsets.UTF_8)
                require('\u0000' !in rawName && rawName.none { it.code < 0x20 || it.code == 0x7f }) {
                    "插件路径含非法控制字符"
                }
                val isDir = rawName.endsWith("/")
                if (isDir) {
                    val trimmed = rawName.dropLast(1)
                    if (trimmed.isNotEmpty()) PluginManifest.normalizeRelativePath(trimmed)
                } else {
                    val normalized = PluginManifest.normalizeRelativePath(rawName)
                    val lower = normalized.lowercase(Locale.ROOT)
                    require(seenExact.add(normalized)) { "插件包存在重复路径：$normalized" }
                    require(seenLower.add(lower)) { "插件包存在大小写冲突路径：$normalized" }
                    entries += CdEntry(normalized, rawName, isDir = false, compressedSize = compressedSize)
                }
                at += recLen
            }
            require(at == limit && actual.toLong() == count) { "插件 ZIP 目录条数与声明不一致" }
            entries
        }

        private fun streamWithLimits(
            input: InputStream,
            compressedSize: Long,
            runningTotal: Long,
            sink: (ByteArray, Int) -> Unit,
        ): Long {
            val buf = ByteArray(8192)
            var entryBytes = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                entryBytes += n
                require(entryBytes <= MAX_ENTRY_BYTES) { "插件单文件超过 4 MiB 上限" }
                require(runningTotal + entryBytes <= MAX_UNZIPPED_BYTES) { "插件解压总大小超过 32 MiB 上限" }
                if (entryBytes > RATIO_CHECK_MIN_BYTES) {
                    require(compressedSize > 0L && entryBytes <= compressedSize * MAX_RATIO) {
                        "插件文件压缩比异常（超过 ${MAX_RATIO}x）"
                    }
                }
                sink(buf, n)
            }
            return entryBytes
        }

        fun gcOrphanDirs(rootDir: File, active: List<InstalledPlugin>, vault: PluginVault? = null) =
            PluginInstallLocks.withGlobalGcLock {
                val stagingRoot = File(rootDir, "_staging")
                if (stagingRoot.exists()) stagingRoot.deleteRecursively()
                val activeByDir = active.associate { PluginFileIO.safeDirName(it.id) to it.packageDirName }
                rootDir.listFiles()?.forEach { dir ->
                    if (!dir.isDirectory || dir.name == "_staging") return@forEach
                    val keepVersion = activeByDir[dir.name]
                    if (keepVersion == null) {
                        dir.deleteRecursively()
                    } else {
                        dir.listFiles()?.forEach { child ->
                            if (child.isDirectory && child.name.startsWith("v_") && child.name != keepVersion) {
                                child.deleteRecursively()
                            }
                        }
                    }
                }
                vault?.gcOrphanSecrets(active.map { it.secretScope() }.toSet())
            }

        fun gcOrphanDirs(context: Context, store: Store) {
            val root = PluginStore.rootDir(context)
            val vault = PluginVault(context, store.databaseName)
            val active = PluginRegistry(ProcessingRepository(store), root, vault).list()
            gcOrphanDirs(root, active, vault)
        }
    }

    private data class StagedMeta(
        val stagingId: String,
        val sourceKind: PluginSourceKind,
        val displayName: String,
        val digestSha256: String,
        val manifestJson: String,
        val expectedPrevGen: Long? = null,
    )

    private fun stagingDir(stagingId: String): File {
        require(STAGING_ID_REGEX.matches(stagingId)) { "暂存 ID 无效" }
        return File(rootDir, "_staging/$stagingId")
    }

    private fun copyBoundedWithSha(input: InputStream, target: File, maxBytes: Long): String {
        target.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileOutputStream(target).use { out ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                require(total <= maxBytes) { "插件包超过大小上限" }
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
            }
            out.fd.sync()
        }
        return digest.digest().hexDigest()
    }

    private fun validateAndReadManifestFromZip(zipFile: File): Pair<PluginManifest, List<CdEntry>> {
        val cdEntries = scanCentralDirectory(zipFile)
        val byPath = cdEntries.associateBy { it.normalizedPath }
        val manifestEntry = byPath["manifest.json"] ?: error("插件包缺少 manifest.json")
        val manifestBytes = ByteArrayOutputStream()
        var total = 0L
        ZipFile(zipFile).use { zf ->
            // Verify every ZipFile entry belongs to the checked CD list and stream-check sizes/ratios.
            for (cd in cdEntries) {
                val ze = zf.getEntry(cd.rawName) ?: error("插件 ZIP 条目缺失：${cd.normalizedPath}")
                require(!ze.isDirectory) { "插件条目类型异常：${cd.normalizedPath}" }
                zf.getInputStream(ze).use { input ->
                    val written = streamWithLimits(input, cd.compressedSize, total) { buf, n ->
                        if (cd.normalizedPath == "manifest.json") {
                            require(manifestBytes.size() + n <= PluginManifest.MAX_MANIFEST_BYTES) {
                                "manifest.json 超过 128 KiB 上限"
                            }
                            manifestBytes.write(buf, 0, n)
                        }
                    }
                    total += written
                }
            }
            val manifest = PluginManifest.parseJson(String(manifestBytes.toByteArray(), Charsets.UTF_8))
            for (declared in manifest.declaredFiles()) {
                require(declared in byPath) { "清单引用文件不存在：$declared" }
            }
            return manifest to cdEntries
        }
    }

    private fun buildPreview(stagingId: String, sourceKind: PluginSourceKind, displayName: String, digest: String, manifest: PluginManifest): StagedPluginPreview {
        val existing = registry.get(manifest.id)
        val diff = PluginPermissionDiff.between(
            old = existing?.approvedPermissions,
            new = manifest.permissions,
            oldTools = existing?.manifest?.tools?.map { it.name }.orEmpty(),
            newTools = manifest.tools.map { it.name },
        )
        return StagedPluginPreview(
            stagingId = stagingId,
            sourceKind = sourceKind,
            displayName = displayName,
            digestSha256 = digest,
            manifest = manifest,
            existingVersion = existing?.version,
            permissionDiff = diff,
            expectedPrevGen = existing?.installGen,
        )
    }

    private val InstalledPlugin.version: String get() = manifest.version

    fun stageZip(input: InputStream, displayName: String): StagedPluginPreview {
        val id = UUID.randomUUID().toString()
        val dir = stagingDir(id)
        try {
            val zipFile = File(dir, "package.zip")
            val digest = copyBoundedWithSha(input, zipFile, MAX_ZIP_BYTES)
            val (manifest, _) = validateAndReadManifestFromZip(zipFile)
            val preview = buildPreview(id, PluginSourceKind.ZIP, displayName, digest, manifest)
            val meta = StagedMeta(id, PluginSourceKind.ZIP, displayName, digest, gson.toJson(manifest), preview.expectedPrevGen)
            PluginFileIO.writeAtomic(File(dir, "meta.json"), gson.toJson(meta).toByteArray(Charsets.UTF_8))
            return preview
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    /** Stage a bundled official package after strict SHA-256 verification; uses the exact same preview/commit path. */
    fun stageVerifiedAsset(input: InputStream, displayName: String, expectedSha256: String): StagedPluginPreview {
        val expected = expectedSha256.trim().lowercase(Locale.ROOT)
        require(expected.matches(Regex("^[a-f0-9]{64}$"))) { "内置扩展包摘要格式无效" }
        val preview = stageZip(input, displayName)
        if (!preview.digestSha256.equals(expected, ignoreCase = true)) {
            stagingDir(preview.stagingId).deleteRecursively()
            error("内置扩展包校验失败，摘要不匹配")
        }
        return preview
    }

    fun stageMarkdown(input: InputStream, displayName: String): StagedPluginPreview {
        val id = UUID.randomUUID().toString()
        val dir = stagingDir(id)
        try {
            val mdFile = File(dir, "SKILL.md")
            val digest = copyBoundedWithSha(input, mdFile, PluginManifest.MAX_MARKDOWN_BYTES.toLong())
            val raw = mdFile.readText(Charsets.UTF_8)
            val (manifest, _) = PluginManifest.parseStandaloneSkillMarkdown(displayName, raw)
            val preview = buildPreview(id, PluginSourceKind.MARKDOWN, displayName, digest, manifest)
            val meta = StagedMeta(id, PluginSourceKind.MARKDOWN, displayName, digest, gson.toJson(manifest), preview.expectedPrevGen)
            PluginFileIO.writeAtomic(File(dir, "meta.json"), gson.toJson(meta).toByteArray(Charsets.UTF_8))
            return preview
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    fun inspectStaged(stagingId: String, expectedDigest: String): PluginCodeInspection {
        val dir = stagingDir(stagingId)
        val metaFile = File(dir, "meta.json")
        require(metaFile.exists()) { "暂存安装信息不存在或已过期" }
        val meta = gson.fromJson(metaFile.readText(Charsets.UTF_8), StagedMeta::class.java)
        require(meta.digestSha256 == expectedDigest) { "暂存包摘要不一致，已拒绝读取" }
        return when (meta.sourceKind) {
            PluginSourceKind.ZIP -> {
                val zipFile = File(dir, "package.zip")
                require(zipFile.exists()) { "暂存 ZIP 不存在" }
                PluginCodeInspector.inspectZip(zipFile)
            }
            PluginSourceKind.MARKDOWN -> {
                val mdFile = File(dir, "SKILL.md")
                require(mdFile.exists()) { "暂存 Markdown 不存在" }
                val raw = mdFile.readBytes()
                val truncated = raw.size > PluginCodeInspector.MAX_FILE_BYTES
                val shown = if (truncated) raw.copyOf(PluginCodeInspector.MAX_FILE_BYTES) else raw
                PluginCodeInspection(
                    files = listOf(InspectedPluginFile("skills/SKILL.md", shown.size, String(shown, Charsets.UTF_8), truncated)),
                    skippedPaths = emptyList(),
                    totalBytes = shown.size,
                    truncated = truncated,
                    oversizeForClipboard = truncated || shown.size > PluginCodeInspector.CLIPBOARD_SAFE_BYTES,
                )
            }
        }
    }

    private fun extractZipTo(zipFile: File, cdEntries: List<CdEntry>, targetDir: File) {
        var total = 0L
        val canonicalRoot = targetDir.canonicalPath + File.separator
        targetDir.mkdirs()
        ZipFile(zipFile).use { zf ->
            for (cd in cdEntries) {
                val outFile = File(targetDir, cd.normalizedPath)
                require(outFile.canonicalPath.startsWith(canonicalRoot)) { "解压目标越界：${cd.normalizedPath}" }
                outFile.parentFile?.mkdirs()
                val ze = zf.getEntry(cd.rawName) ?: error("插件 ZIP 条目缺失：${cd.normalizedPath}")
                FileOutputStream(outFile).use { out ->
                    zf.getInputStream(ze).use { input ->
                        total += streamWithLimits(input, cd.compressedSize, total) { buf, n -> out.write(buf, 0, n) }
                    }
                    out.fd.sync()
                }
            }
        }
    }

    fun commitInstall(
        stagingId: String,
        expectedDigest: String,
        keepExistingSecrets: Boolean = false,
        keepExistingData: Boolean = true,
        expectedPrevGen: Long? = null,
        riskAccepted: Boolean = false,
    ): InstalledPlugin {
        val dir = stagingDir(stagingId)
        var tmpDir: File? = null
        var finalDir: File? = null
        var committed = false
        var createdSecretScope: String? = null
        try {
            val metaFile = File(dir, "meta.json")
            require(metaFile.exists()) { "暂存安装信息不存在或已过期" }
            val meta = gson.fromJson(metaFile.readText(Charsets.UTF_8), StagedMeta::class.java)
            require(meta.digestSha256 == expectedDigest) { "暂存包摘要不一致，已拒绝安装" }

            val (manifest, cdEntries) = when (meta.sourceKind) {
                PluginSourceKind.ZIP -> {
                    val zipFile = File(dir, "package.zip")
                    require(zipFile.exists()) { "暂存 ZIP 不存在" }
                    val actualDigest = zipFile.inputStream().use {
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = it.read(buf)
                            if (n <= 0) break
                            md.update(buf, 0, n)
                        }
                        md.digest().hexDigest()
                    }
                    require(actualDigest == expectedDigest) { "暂存 ZIP 摘要已被篡改" }
                    validateAndReadManifestFromZip(zipFile)
                }
                PluginSourceKind.MARKDOWN -> {
                    val mdFile = File(dir, "SKILL.md")
                    require(mdFile.exists()) { "暂存 Markdown 不存在" }
                    val rawDigest = mdFile.inputStream().use {
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = it.read(buf)
                            if (n <= 0) break
                            md.update(buf, 0, n)
                        }
                        md.digest().hexDigest()
                    }
                    require(rawDigest == expectedDigest) { "暂存 Markdown 摘要已被篡改" }
                    PluginManifest.parseStandaloneSkillMarkdown(meta.displayName, mdFile.readText(Charsets.UTF_8)).first to emptyList()
                }
            }

            return PluginInstallLocks.withPluginLock(manifest.id) {
                val existing = registry.get(manifest.id)
                val targetPrevGen = expectedPrevGen ?: meta.expectedPrevGen
                if (expectedPrevGen != null || meta.expectedPrevGen != null) {
                    check(existing?.installGen == targetPrevGen) { "插件安装代次已变化，请重新预览确认" }
                }
                val diff = PluginPermissionDiff.between(
                    old = existing?.approvedPermissions,
                    new = manifest.permissions,
                    oldTools = existing?.manifest?.tools?.map { it.name }.orEmpty(),
                    newTools = manifest.tools.map { it.name },
                )
                if (diff.requiresRiskConsent) {
                    require(riskAccepted) { "该插件包含高风险权限，请先勾选风险确认后再安装" }
                }
                val newGen = (existing?.installGen ?: 0L) + 1L
                val nextSecretGen = (existing?.secretGen ?: 0L) + 1L
                val nextSecretSlot = UUID.randomUUID().toString()
                val nextSecretScope = "${manifest.id}#$nextSecretSlot"
                val oldSecretScope = existing?.secretScope()
                val pluginRoot = File(rootDir, PluginFileIO.safeDirName(manifest.id))
                val versionDirName = "v_${newGen}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
                tmpDir = File(pluginRoot, "${versionDirName}_tmp")
                finalDir = File(pluginRoot, versionDirName)
                tmpDir!!.deleteRecursively()
                finalDir!!.deleteRecursively()

                when (meta.sourceKind) {
                    PluginSourceKind.ZIP -> extractZipTo(File(dir, "package.zip"), cdEntries, tmpDir!!)
                    PluginSourceKind.MARKDOWN -> {
                        val (_, normalized) = PluginManifest.parseStandaloneSkillMarkdown(
                            meta.displayName,
                            File(dir, "SKILL.md").readText(Charsets.UTF_8),
                        )
                        PluginFileIO.writeAtomic(File(tmpDir, "manifest.json"), gson.toJson(manifest).toByteArray(Charsets.UTF_8))
                        PluginFileIO.writeAtomic(File(tmpDir, "skills/SKILL.md"), normalized.toByteArray(Charsets.UTF_8))
                    }
                }
                check(tmpDir!!.renameTo(finalDir!!)) { "无法原子切换插件版本目录" }
                tmpDir = null

                // When keeping secrets on upgrade, copy ONLY fields whose origin binding did not expand/change.
                if (existing != null && keepExistingSecrets && vault != null && oldSecretScope != null) {
                    val oldDomains = existing.approvedPermissions.network.domains.map { it.lowercase(Locale.ROOT) }.toSet()
                    val newDomains = manifest.permissions.network.domains.map { it.lowercase(Locale.ROOT) }.toSet()
                    val oldLocal = existing.approvedPermissions.network.allowedLocalEndpoints.map { it.lowercase(Locale.ROOT) }.toSet()
                    val newLocal = manifest.permissions.network.allowedLocalEndpoints.map { it.lowercase(Locale.ROOT) }.toSet()
                    val lanExpanded = manifest.permissions.network.allowLan && !existing.approvedPermissions.network.allowLan
                    val oldSecrets = existing.manifest.configFields.filter { it.secret }.associateBy { it.key }
                    val inheritableKeys = manifest.configFields.filter { newField ->
                        if (!newField.secret) return@filter false
                        val oldField = oldSecrets[newField.key] ?: return@filter false
                        when {
                            oldField.allowedOrigin.isNotEmpty() ->
                                newField.allowedOrigin.isNotEmpty() && oldField.allowedOrigin.equals(newField.allowedOrigin, ignoreCase = true)
                            newField.allowedOrigin.isEmpty() ->
                                !lanExpanded && oldDomains.containsAll(newDomains) && oldLocal.containsAll(newLocal)
                            else -> false
                        }
                    }.map { it.key }.toSet()
                    if (inheritableKeys.isNotEmpty()) {
                        vault.copyAllowedSecrets(oldSecretScope, nextSecretScope, inheritableKeys)
                        createdSecretScope = nextSecretScope
                    }
                }

                val installed = InstalledPlugin(
                    id = manifest.id,
                    sourceKind = meta.sourceKind,
                    installGen = newGen,
                    enabled = existing?.enabled ?: true,
                    digestSha256 = expectedDigest,
                    manifest = manifest,
                    approvedPermissions = manifest.permissions,
                    nonSecretConfig = existing?.nonSecretConfig.orEmpty()
                        .filterKeys { k -> manifest.configFields.any { !it.secret && it.key == k } },
                    skillModeOverrides = existing?.skillModeOverrides.orEmpty()
                        .filterKeys { sid -> manifest.skills.any { it.id == sid } },
                    installedAt = clock(),
                    packageDirName = versionDirName,
                    secretGen = nextSecretGen,
                    secretSlot = nextSecretSlot,
                )
                registry.upsertInstalled(
                    installed,
                    expectedPrevGen = existing?.installGen,
                    revokeBindingsOnExpand = existing != null && diff.expandedPermissions,
                    beforeCommit = beforePointerCommit,
                )
                committed = true

                if (existing != null && oldSecretScope != null) {
                    vault?.let { runCatching { it.deletePluginSecrets(oldSecretScope) } }
                }
                if (existing != null && !keepExistingData) {
                    runCatching { PluginStore.clearPluginData(rootDir, manifest.id) }
                }
                // Clean up older immutable version directories and staging area after commit.
                pluginRoot.listFiles()?.forEach { child ->
                    if (child.isDirectory && child.name.startsWith("v_") && child.name != versionDirName) {
                        child.deleteRecursively()
                    }
                }
                dir.deleteRecursively()
                PluginLifecycleBus.onPluginRevoked(manifest.id)
                installed
            }
        } catch (e: Exception) {
            if (!committed) {
                tmpDir?.deleteRecursively()
                finalDir?.deleteRecursively()
                createdSecretScope?.let { s -> vault?.let { runCatching { it.deletePluginSecrets(s) } } }
            }
            dir.deleteRecursively()
            throw e
        }
    }
}

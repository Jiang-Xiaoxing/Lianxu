package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val IMAGE_GEN_SIZE_PRESETS = listOf(
    "默认" to "",
    "1:1" to "1024x1024",
    "3:4" to "768x1024",
    "4:3" to "1024x768",
    "2K" to "2K",
)

private val IMAGE_GEN_COUNT_PRESETS = listOf(1, 2, 4)

private val IMAGE_GEN_REF_MODES = listOf(
    "自动" to ImageGenService.REF_MODE_AUTO,
    "JSON" to ImageGenService.REF_MODE_JSON,
    "Multipart" to ImageGenService.REF_MODE_MULTIPART,
)

/** Tab 3 content inside ModelConfigScreen: list of configured image-gen services. */
@Composable
internal fun ImageGenServicesSection(
    services: List<ImageGenService>,
    onAdd: () -> Unit,
    onEdit: (ImageGenService) -> Unit,
) {
    ModelCard {
        services.forEach { svc ->
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(role = Role.Button) { onEdit(svc) }
                    .testTag("image-gen-service-${svc.id}")
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.size(8.dp)
                        .clip(CircleShape)
                        .background(if (svc.verified) ConfigSuccess else Muted),
                )
                Text(
                    svc.name,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    svc.modelId,
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ModelCardDivider()
        }
        ModelAddRow("添加画图服务", "config-add-image") { onAdd() }
    }
}

/** Minimal editor for one open image-generation service with explicit 4-state key semantics. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImageGenServiceEditorScreen(
    existing: ImageGenService?,
    account: ImageGenAccount,
    client: ImageGenClient = ImageGenClient(),
    onCancelRunningForService: (String) -> Unit,
    onCaptureTargetsForService: ((String) -> List<ImageGenRuntime.CancelTarget>)? = null,
    onCancelCapturedTargets: ((List<ImageGenRuntime.CancelTarget>) -> Unit)? = null,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var baseUrl by remember(existing?.id) { mutableStateOf(existing?.baseUrl.orEmpty()) }
    var apiKey by remember(existing?.id) { mutableStateOf("") }
    var clearKey by remember(existing?.id) { mutableStateOf(false) }
    var revealKey by remember(existing?.id) { mutableStateOf(false) }
    var modelId by remember(existing?.id) { mutableStateOf(existing?.modelId.orEmpty()) }
    var refMode by remember(existing?.id) { mutableStateOf(ImageGenService.normalizeRefMode(existing?.refMode)) }
    var verified by remember(existing?.id) { mutableStateOf(existing?.verified == true) }
    var statusText by remember(existing?.id) { mutableStateOf("") }
    var statusError by remember(existing?.id) { mutableStateOf(false) }
    var busy by remember(existing?.id) { mutableStateOf(false) }
    var models by remember(existing?.id) { mutableStateOf<List<String>>(emptyList()) }
    var pickerOpen by remember(existing?.id) { mutableStateOf(false) }
    var confirmDelete by remember(existing?.id) { mutableStateOf(false) }

    var savedState by remember(existing?.id, existing?.keySlot, existing?.hasKey) {
        mutableStateOf<ImageGenSecretState?>(
            when {
                existing == null || !existing.hasKey -> ImageGenSecretState.Keyless
                else -> null
            },
        )
    }
    LaunchedEffect(existing?.id, existing?.keySlot, existing?.hasKey) {
        if (existing != null && existing.hasKey) {
            savedState = withContext(Dispatchers.IO) { account.secretState(existing) }
        }
    }
    val hasSavedKey = existing?.hasKey == true
    val keyUnavailable = savedState is ImageGenSecretState.Unavailable
    val originChanged = existing != null && hasSavedKey && baseUrl.trim().isNotEmpty() &&
        !ImageGenClient.sameOrigin(existing.baseUrl, baseUrl)

    fun resolveKeyForProbe(): Pair<String?, String?> {
        val entered = apiKey.trim()
        if (entered.isNotEmpty()) return entered to null
        if (clearKey || !hasSavedKey) return "" to null
        if (originChanged) return null to "服务地址已变更，请重新填写 API Key 或清除密钥。"
        return when (val st = savedState) {
            null -> null to "正在读取已保存密钥，请稍候。"
            is ImageGenSecretState.Key -> st.value to null
            is ImageGenSecretState.Keyless -> "" to null
            is ImageGenSecretState.Unavailable -> null to "原 API Key 无法读取，请重新填写或清除密钥。"
        }
    }

    fun probe(fetchList: Boolean) {
        if (busy) return
        val cleanBase = baseUrl.trim().trimEnd('/')
        ImageGenClient.urlError(cleanBase)?.let { statusText = it; statusError = true; return }
        val (key, keyErr) = resolveKeyForProbe()
        if (keyErr != null || key == null) {
            statusText = keyErr ?: "密钥不可用。"
            statusError = true
            return
        }
        busy = true
        statusText = ""
        statusError = false
        scope.launch {
            val probeSvc = ImageGenService(
                id = existing?.id ?: "probe",
                name = name.ifBlank { "probe" },
                baseUrl = cleanBase,
                modelId = modelId.ifBlank { "probe" },
                refMode = refMode,
                hasKey = key.isNotEmpty(),
                legacyEndpoint = existing != null && existing.legacyEndpoint && existing.baseUrl == cleanBase,
            )
            val result = withContext(Dispatchers.IO) { client.fetchModels(probeSvc, key) }
            busy = false
            when (result) {
                is ImageGenModelsResult.Success -> {
                    verified = true
                    models = result.models
                    statusError = false
                    statusText = "已连通"
                    if (fetchList && result.models.isNotEmpty()) pickerOpen = true
                }
                is ImageGenModelsResult.Failure -> {
                    verified = false
                    statusError = true
                    statusText = result.message
                }
            }
        }
    }

    fun save() {
        if (busy) return
        val entered = apiKey.trim()
        val action = when {
            entered.isNotEmpty() -> ImageGenKeyAction.REPLACE
            clearKey -> ImageGenKeyAction.CLEAR
            existing != null && existing.hasKey -> ImageGenKeyAction.KEEP
            else -> ImageGenKeyAction.NONE
        }
        busy = true
        statusText = ""
        statusError = false
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val captured = existing?.let { onCaptureTargetsForService?.invoke(it.id) }
                    val res = account.saveService(
                        id = existing?.id,
                        name = name,
                        baseUrl = baseUrl,
                        modelId = modelId,
                        enteredKey = entered,
                        verified = verified,
                        refMode = refMode,
                        keyAction = action,
                    )
                    res to captured
                }
            }
            busy = false
            outcome.onSuccess { (res, captured) ->
                val (saved, changed) = res
                if (changed) {
                    if (captured != null && onCancelCapturedTargets != null) {
                        onCancelCapturedTargets(captured)
                    } else {
                        onCancelRunningForService(saved.id)
                    }
                }
                onDone()
            }.onFailure { err ->
                statusError = true
                statusText = err.message ?: "保存失败"
            }
        }
    }

    val errorColor = MaterialTheme.colorScheme.error
    val keyPlaceholder = when {
        originChanged && !clearKey -> "地址已变更，请重填或清除"
        keyUnavailable && !clearKey -> "密钥不可用，请重填或清除"
        clearKey || !hasSavedKey -> "留空（免密钥）"
        else -> "已保存密钥，留空保持不变"
    }

    Column(Modifier.fillMaxSize().background(Chrome)) {
        AppTopBar(
            title = if (existing == null) "添加画图服务" else "编辑画图服务",
            onBack = onDone,
            backTag = "image-gen-editor-back",
            extra = {
                TextButton(
                    onClick = { save() },
                    enabled = !busy,
                    modifier = Modifier.testTag("image-gen-save"),
                ) {
                    Text("保存", color = if (busy) Muted else Ink)
                }
            },
        )

        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ModelCard {
                ImageGenInputRow("名称", name, { name = it }, "例如：云端画图", "image-gen-name")
                ModelCardDivider()
                ImageGenInputRow(
                    "服务地址",
                    baseUrl,
                    { baseUrl = it; verified = false },
                    "https://api.example.com/v1",
                    "image-gen-base",
                    keyboardType = KeyboardType.Uri,
                )
                ModelCardDivider()
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("API Key", style = MaterialTheme.typography.labelMedium, color = Muted)
                        BasicTextField(
                            value = apiKey,
                            onValueChange = {
                                apiKey = it
                                if (it.isNotEmpty()) clearKey = false
                                verified = false
                            },
                            singleLine = true,
                            visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink),
                            cursorBrush = SolidColor(Ink),
                            modifier = Modifier.fillMaxWidth().testTag("image-gen-key"),
                            decorationBox = { inner ->
                                if (apiKey.isEmpty()) {
                                    Text(
                                        keyPlaceholder,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if ((originChanged || keyUnavailable) && !clearKey) errorColor else Muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                inner()
                            },
                        )
                    }
                    if (existing != null && hasSavedKey) {
                        TextButton(
                            onClick = {
                                clearKey = !clearKey
                                if (clearKey) apiKey = ""
                                verified = false
                            },
                            modifier = Modifier.testTag("image-gen-key-clear"),
                        ) {
                            Text(
                                if (clearKey) "恢复" else "清除",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (clearKey) GreenText else errorColor,
                            )
                        }
                    }
                    TextButton(onClick = { revealKey = !revealKey }) {
                        Text(if (revealKey) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium, color = Muted)
                    }
                }
                ModelCardDivider()
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("模型 ID", style = MaterialTheme.typography.labelMedium, color = Muted)
                        BasicTextField(
                            value = modelId,
                            onValueChange = { modelId = it; verified = false },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink),
                            cursorBrush = SolidColor(Ink),
                            modifier = Modifier.fillMaxWidth().testTag("image-gen-model"),
                            decorationBox = { inner ->
                                if (modelId.isEmpty()) {
                                    Text("输入或获取模型 ID", style = MaterialTheme.typography.bodyLarge, color = Muted)
                                }
                                inner()
                            },
                        )
                    }
                    TextButton(
                        onClick = { probe(fetchList = true) },
                        enabled = !busy,
                        modifier = Modifier.testTag("image-gen-fetch-models"),
                    ) {
                        Text("获取模型", color = Ink)
                    }
                }
                ModelCardDivider()
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("参考图传输", style = MaterialTheme.typography.labelMedium, color = Muted)
                    ImageGenPillRow(
                        options = IMAGE_GEN_REF_MODES,
                        selected = refMode,
                        tagPrefix = "image-gen-ref-mode-",
                        onSelect = { refMode = it; verified = false },
                    )
                }
            }

            ModelCard {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape).background(
                            when {
                                statusError -> errorColor
                                verified -> ConfigSuccess
                                else -> Muted
                            },
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        statusText.ifBlank { if (verified) "已连通" else "未测试" },
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (statusError) errorColor else if (verified) ConfigSuccess else Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = { probe(fetchList = false) },
                        enabled = !busy,
                        modifier = Modifier.testTag("image-gen-test"),
                    ) {
                        Text("测试连接", color = Ink)
                    }
                }
            }

            if (existing != null) {
                ModelCard {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp)
                            .clickable(role = Role.Button) { confirmDelete = true }
                            .testTag("image-gen-delete")
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Text("删除", style = MaterialTheme.typography.bodyLarge, color = errorColor)
                    }
                }
            }
        }
    }

    if (pickerOpen) {
        ModalBottomSheet(onDismissRequest = { pickerOpen = false }, containerColor = Paper) {
            LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                items(models) { id ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable { modelId = id; pickerOpen = false }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(id, style = MaterialTheme.typography.bodyLarge, color = Ink)
                    }
                    ModelCardDivider()
                }
            }
        }
    }

    if (confirmDelete && existing != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = Paper,
            title = { Text("删除画图服务", color = Ink) },
            text = { Text("确定删除「${existing.name}」吗？", color = Ink) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        scope.launch(Dispatchers.IO) {
                            val captured = onCaptureTargetsForService?.invoke(existing.id)
                            account.deleteService(existing.id)
                            if (captured != null && onCancelCapturedTargets != null) {
                                onCancelCapturedTargets(captured)
                            } else {
                                onCancelRunningForService(existing.id)
                            }
                            withContext(Dispatchers.Main) { onDone() }
                        }
                    },
                    modifier = Modifier.testTag("image-gen-delete-confirm"),
                ) { Text("删除", color = errorColor) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消", color = Ink) }
            },
        )
    }
}

/** Per-role image generation settings screen (switch, 3 reference slots, size & count). */
@Composable
internal fun RoleImageGenSettingsScreen(vm: AppState) {
    val friendId = vm.activeId
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var binding by remember(friendId) { mutableStateOf(vm.imageGenAccount.roleBinding(friendId)) }
    var serviceReady by remember(friendId) { mutableStateOf(false) }
    var sizeText by remember(friendId) { mutableStateOf(binding.size) }
    var errorText by remember(friendId) { mutableStateOf("") }
    var pickingBusy by remember(friendId) { mutableStateOf(false) }

    LaunchedEffect(friendId, vm.processingRevision) {
        withContext(Dispatchers.IO) {
            val b = vm.imageGenAccount.roleBinding(friendId)
            val svc = vm.imageGenAccount.selectedService()
            val ready = vm.imageGenAccount.isServiceReady(svc)
            withContext(Dispatchers.Main) {
                binding = b
                sizeText = b.size
                serviceReady = ready
            }
        }
    }

    fun persist(
        enabled: Boolean = binding.enabled,
        size: String = sizeText,
        count: Int = binding.count,
        refIds: List<String> = binding.refImageIds,
    ) {
        scope.launch {
            val next = withContext(Dispatchers.IO) {
                val updated = vm.imageGenAccount.updateRoleSettings(
                    friendId = friendId,
                    enabled = enabled,
                    size = size,
                    count = count,
                    refImageIds = refIds,
                )
                if (!enabled) vm.imageGenRuntime.cancelForRole(friendId)
                else vm.imageGenRuntime.syncCancelled()
                updated
            }
            binding = next
        }
    }

    fun flushAndBack() {
        val clean = sizeText.trim().take(40)
        if (clean != binding.size) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    vm.imageGenAccount.updateRoleSettings(friendId = friendId, size = clean)
                }
                vm.back()
            }
        } else {
            vm.back()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null || pickingBusy) return@rememberLauncherForActivityResult
        if (binding.refImageIds.size >= ImageGenRefFiles.MAX_REFS) return@rememberLauncherForActivityResult
        pickingBusy = true
        errorText = ""
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val refId = ImageGenRefFiles.saveFromStream(context, friendId) {
                        context.contentResolver.openInputStream(uri) ?: error("无法读取图片")
                    }
                    vm.imageGenAccount.updateRoleSettings(
                        friendId = friendId,
                        refImageIds = binding.refImageIds + refId,
                    )
                }
            }
            pickingBusy = false
            res.onSuccess { binding = it }
                .onFailure { errorText = it.message ?: "添加参考图失败" }
        }
    }

    BackHandler { flushAndBack() }

    Column(Modifier.fillMaxSize().background(Chrome)) {
        AppTopBar("画图设置", { flushAndBack() }, backTag = "role-image-gen-back")
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ModelCard {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("允许画图", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = Ink)
                    LianxuInkSwitch(
                        checked = binding.enabled,
                        onCheckedChange = { next ->
                            if (next && !serviceReady) {
                                vm.open("models-purposes")
                            } else {
                                persist(enabled = next)
                            }
                        },
                        modifier = Modifier.testTag("role-image-gen-switch"),
                    )
                }
                if (!serviceReady) {
                    ModelCardDivider()
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { vm.open("models-purposes") }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("未配置画图服务", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = Muted)
                        Text("去配置", style = MaterialTheme.typography.labelLarge, color = GreenText)
                    }
                }
            }

            ModelCard {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("参考图", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = Ink)
                        Text(
                            "${binding.refImageIds.size} / ${ImageGenRefFiles.MAX_REFS}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Muted,
                            modifier = Modifier.testTag("role-image-gen-ref-count"),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (slot in 0 until ImageGenRefFiles.MAX_REFS) {
                            val refId = binding.refImageIds.getOrNull(slot)
                            Box(
                                Modifier.weight(1f).aspectRatio(1f),
                            ) {
                                if (refId != null) {
                                    RefThumbTile(
                                        friendId = friendId,
                                        refId = refId,
                                        onRemove = {
                                            persist(refIds = binding.refImageIds.filterNot { it == refId })
                                        },
                                    )
                                } else {
                                    Column(
                                        Modifier.fillMaxSize()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(Chrome)
                                            .border(1.dp, Line, RoundedCornerShape(14.dp))
                                            .clickable(enabled = !pickingBusy, role = Role.Button) {
                                                picker.launch("image/*")
                                            }
                                            .testTag("role-image-gen-add-ref-$slot"),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        ControlIcon("plus", Muted, 20.dp)
                                        Spacer(Modifier.height(4.dp))
                                        Text("添加", style = MaterialTheme.typography.labelMedium, color = Muted)
                                    }
                                }
                            }
                        }
                    }
                    if (errorText.isNotBlank()) {
                        Text(errorText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            ModelCard {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("分辨率", style = MaterialTheme.typography.bodyLarge, color = Ink)
                    ImageGenPillRow(
                        options = IMAGE_GEN_SIZE_PRESETS,
                        selected = sizeText.trim(),
                        tagPrefix = "role-image-gen-size-",
                        onSelect = { nextSize ->
                            sizeText = nextSize
                            persist(size = nextSize)
                        },
                    )
                    BasicTextField(
                        value = sizeText,
                        onValueChange = { next ->
                            sizeText = next.take(40)
                            if (next.trim().length <= 40) {
                                scope.launch {
                                    val snapshot = sizeText.trim()
                                    delay(350L)
                                    if (snapshot == sizeText.trim()) {
                                        withContext(Dispatchers.IO) {
                                            vm.imageGenAccount.updateRoleSettings(friendId = friendId, size = snapshot)
                                        }
                                        binding = binding.copy(size = snapshot)
                                    }
                                }
                            }
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Ink),
                        cursorBrush = SolidColor(Ink),
                        modifier = Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Chrome)
                            .border(0.5.dp, Line, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("role-image-gen-size-input"),
                        decorationBox = { inner ->
                            if (sizeText.isEmpty()) Text("留空默认", style = MaterialTheme.typography.bodyMedium, color = Muted)
                            inner()
                        },
                    )
                }
                ModelCardDivider()
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("生成张数", style = MaterialTheme.typography.bodyLarge, color = Ink)
                    ImageGenPillRow(
                        options = IMAGE_GEN_COUNT_PRESETS.map { "${it} 张" to it.toString() },
                        selected = binding.count.toString(),
                        tagPrefix = "role-image-gen-count-",
                        onSelect = { nextCount ->
                            persist(count = nextCount.toIntOrNull() ?: 1)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RefThumbTile(friendId: String, refId: String, onRemove: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, friendId, refId) {
        value = withContext(Dispatchers.IO) {
            val file = ImageGenRefFiles.fileFor(context, friendId, refId) ?: return@withContext null
            if (!file.isFile) return@withContext null
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            runCatching { BitmapFactory.decodeFile(file.path, opts) }.getOrNull()
        }
    }
    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)).background(Chrome)) {
        bitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "参考图",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            Modifier.align(Alignment.TopEnd)
                .padding(5.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.58f))
                .clickable(role = Role.Button, onClick = onRemove)
                .testTag("role-image-gen-remove-ref-$refId")
                .semantics { contentDescription = "移除参考图" },
            contentAlignment = Alignment.Center,
        ) {
            Text("×", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun ImageGenPillRow(
    options: List<Pair<String, String>>,
    selected: String,
    tagPrefix: String,
    onSelect: (String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (label, value) ->
            val active = selected == value
            val bg = if (active) GreenText else Chrome
            val fg = if (active) MaterialTheme.colorScheme.onPrimary else Ink
            Box(
                Modifier.clip(RoundedCornerShape(999.dp))
                    .background(bg)
                    .border(if (active) 0.dp else 0.5.dp, if (active) Color.Transparent else Line, RoundedCornerShape(999.dp))
                    .clickable(role = Role.Button) { onSelect(value) }
                    .testTag("$tagPrefix${value.ifBlank { "default" }}")
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
            }
        }
    }
}

/** Compact non-blocking status strip + centered confirmation dialog hosted in ImageGenUi (ChatScreen untouched). */
@Composable
internal fun ImageGenStatusStrip(vm: AppState, friendId: String) {
    val allJobs by vm.imageGenRuntime.jobsByRole.collectAsState()
    LaunchedEffect(vm.imageGenRuntime, friendId) {
        withContext(Dispatchers.IO) { vm.imageGenRuntime.refresh() }
    }
    val jobs = allJobs[friendId].orEmpty()
    var dismissedKeys by rememberSaveable(friendId) { mutableStateOf(emptyList<String>()) }
    val awaitingJob = jobs.firstOrNull { it.isAwaitingConfirm && "${it.jobId}:${it.createdAt}" !in dismissedKeys }

    AnimatedVisibility(jobs.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            jobs.forEach { job ->
                when {
                    job.isAwaitingConfirm -> {
                        val key = "${job.jobId}:${job.createdAt}"
                        Row(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(Paper)
                                .border(0.5.dp, Line, RoundedCornerShape(999.dp))
                                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                                .testTag("image-gen-awaiting-${job.jobId}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("待确认画图", style = MaterialTheme.typography.bodySmall, color = Ink)
                            Text(
                                "查看",
                                Modifier.clip(RoundedCornerShape(999.dp))
                                    .clickable(role = Role.Button) {
                                        dismissedKeys = dismissedKeys.filterNot { it == key }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .testTag("image-gen-view-${job.jobId}"),
                                style = MaterialTheme.typography.labelMedium,
                                color = GreenText,
                            )
                        }
                    }
                    !job.isTerminal -> {
                        var now by remember(job.jobId) { mutableLongStateOf(System.currentTimeMillis()) }
                        LaunchedEffect(job.jobId) {
                            while (true) {
                                delay(1000L)
                                now = System.currentTimeMillis()
                            }
                        }
                        val elapsedSec = ((now - job.createdAt).coerceAtLeast(0L) / 1000L).toInt()
                        val timer = "%02d:%02d".format(elapsedSec / 60, elapsedSec % 60)
                        Row(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(Paper)
                                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                                .testTag("image-gen-active-${job.jobId}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("画图中 · $timer", style = MaterialTheme.typography.bodySmall, color = Ink)
                            Text(
                                "取消",
                                Modifier.clip(RoundedCornerShape(999.dp))
                                    .clickable(role = Role.Button) { vm.imageGenRuntime.cancel(job.jobId) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .testTag("image-gen-cancel-${job.jobId}"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    job.state == ImageGenJob.STATE_FAILED -> {
                        Row(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(Paper)
                                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                                .testTag("image-gen-failed-${job.jobId}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                job.errorText.ifBlank { "画图失败" },
                                Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "重试",
                                Modifier.clip(RoundedCornerShape(999.dp))
                                    .clickable(role = Role.Button) { vm.imageGenRuntime.retry(job.jobId) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .testTag("image-gen-retry-${job.jobId}"),
                                style = MaterialTheme.typography.labelMedium,
                                color = GreenText,
                            )
                            Text(
                                "关闭",
                                Modifier.clip(RoundedCornerShape(999.dp))
                                    .clickable(role = Role.Button) { vm.imageGenRuntime.dismissFailed(job.jobId) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .testTag("image-gen-dismiss-${job.jobId}"),
                                style = MaterialTheme.typography.labelMedium,
                                color = Muted,
                            )
                        }
                    }
                }
            }
        }
    }

    awaitingJob?.let { job ->
        val roleName = vm.friends.firstOrNull { it.id == friendId }?.name?.ifBlank { "她" } ?: "她"
        val key = "${job.jobId}:${job.createdAt}"
        ImageGenConfirmDialog(
            roleName = roleName,
            job = job,
            onCollapse = {
                if (key !in dismissedKeys) dismissedKeys = dismissedKeys + key
            },
            onCancel = { vm.imageGenRuntime.cancel(job.jobId) },
            onStart = { prompt, size, count, refs, onError ->
                vm.imageGenRuntime.confirmAndStart(job.jobId, prompt, size, count, refs, onError)
            },
        )
    }
}

@Composable
internal fun ImageGenConfirmDialog(
    roleName: String,
    job: ImageGenJob,
    onCollapse: () -> Unit,
    onCancel: () -> Unit,
    onStart: (prompt: String, size: String, count: Int, refIds: List<String>, onError: (String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    var promptText by remember(job.jobId, job.createdAt) { mutableStateOf(job.prompt) }
    var sizeText by remember(job.jobId, job.createdAt) { mutableStateOf(job.size) }
    var count by remember(job.jobId, job.createdAt) { mutableIntStateOf(job.count.coerceIn(1, 4)) }
    var selectedRefs by remember(job.jobId, job.createdAt) { mutableStateOf(job.refImageIds.toSet()) }
    var errorText by remember(job.jobId, job.createdAt) { mutableStateOf("") }
    var submitting by remember(job.jobId, job.createdAt) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onCollapse,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier.padding(horizontal = 24.dp)
                .widthIn(max = 380.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Paper)
                .border(0.5.dp, Line, RoundedCornerShape(24.dp))
                .padding(horizontal = 20.dp, vertical = 18.dp)
                .testTag("image-gen-confirm-dialog"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${roleName}想画一张图",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    color = Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    Modifier.size(32.dp)
                        .clip(CircleShape)
                        .background(Chrome)
                        .clickable(role = Role.Button, onClick = onCollapse)
                        .testTag("image-gen-confirm-close")
                        .semantics { contentDescription = "收起" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("×", color = Muted, style = MaterialTheme.typography.titleMedium)
                }
            }

            BasicTextField(
                value = promptText,
                onValueChange = { promptText = it.take(1500); errorText = "" },
                minLines = 3,
                maxLines = 6,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Ink),
                cursorBrush = SolidColor(Ink),
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Chrome)
                    .border(0.5.dp, Line, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("image-gen-confirm-prompt"),
                decorationBox = { inner ->
                    if (promptText.isEmpty()) Text("画面描述", style = MaterialTheme.typography.bodyMedium, color = Muted)
                    inner()
                },
            )

            if (job.refImageIds.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    job.refImageIds.forEach { refId ->
                        val checked = refId in selectedRefs
                        val thumb by produceState<Bitmap?>(null, job.friendId, refId) {
                            value = withContext(Dispatchers.IO) {
                                val f = ImageGenRefFiles.fileFor(context, job.friendId, refId) ?: return@withContext null
                                if (!f.isFile) return@withContext null
                                runCatching {
                                    BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 4 })
                                }.getOrNull()
                            }
                        }
                        Box(
                            Modifier.size(58.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Chrome)
                                .border(
                                    width = if (checked) 2.dp else 0.5.dp,
                                    color = if (checked) GreenText else Line,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .alpha(if (checked) 1f else 0.45f)
                                .clickable(role = Role.Checkbox) {
                                    selectedRefs = if (checked) selectedRefs - refId else selectedRefs + refId
                                }
                                .testTag("image-gen-confirm-ref-$refId"),
                        ) {
                            thumb?.let { bmp ->
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "参考图",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            if (checked) {
                                Box(
                                    Modifier.align(Alignment.TopEnd)
                                        .padding(3.dp)
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(GreenText),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("✓", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ImageGenPillRow(
                    options = IMAGE_GEN_SIZE_PRESETS,
                    selected = sizeText.trim(),
                    tagPrefix = "image-gen-confirm-size-",
                    onSelect = { sizeText = it },
                )
                ImageGenPillRow(
                    options = IMAGE_GEN_COUNT_PRESETS.map { "${it} 张" to it.toString() },
                    selected = count.toString(),
                    tagPrefix = "image-gen-confirm-count-",
                    onSelect = { count = it.toIntOrNull() ?: 1 },
                )
            }

            if (errorText.isNotBlank()) {
                Text(errorText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.weight(1f).heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Chrome)
                        .clickable(enabled = !submitting, role = Role.Button, onClick = onCancel)
                        .testTag("image-gen-confirm-cancel"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", style = MaterialTheme.typography.labelLarge, color = Ink)
                }
                Box(
                    Modifier.weight(1f).heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (submitting) Muted else GreenText)
                        .clickable(enabled = !submitting, role = Role.Button) {
                            submitting = true
                            errorText = ""
                            val orderedRefs = job.refImageIds.filter { it in selectedRefs }
                            onStart(promptText, sizeText, count, orderedRefs) { msg ->
                                submitting = false
                                errorText = msg
                            }
                        }
                        .testTag("image-gen-confirm-start"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("开始画", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary)
                }
            }
        }
    }
}

@Composable
private fun ImageGenInputRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    tag: String,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Muted)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink),
            cursorBrush = SolidColor(Ink),
            modifier = Modifier.fillMaxWidth().testTag(tag),
            decorationBox = { inner ->
                if (value.isEmpty()) Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = Muted)
                inner()
            },
        )
    }
}

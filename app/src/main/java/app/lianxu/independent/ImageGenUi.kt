package app.lianxu.independent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tab 3 content inside ModelConfigScreen: list of configured image-gen services. */
@Composable
internal fun ImageGenServicesSection(
    services: List<ImageGenService>,
    onAdd: () -> Unit,
    onEdit: (ImageGenService) -> Unit,
) {
    ModelCard {
        services.forEachIndexed { index, svc ->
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

/** Minimal inline editor for one image-generation service (only 4 core fields). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImageGenServiceEditorScreen(
    existing: ImageGenService?,
    account: ImageGenAccount,
    client: ImageGenClient = ImageGenClient(),
    onCancelRunningForService: (String) -> Unit,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var baseUrl by remember(existing?.id) { mutableStateOf(existing?.baseUrl.orEmpty()) }
    var apiKey by remember(existing?.id) { mutableStateOf("") }
    var revealKey by remember(existing?.id) { mutableStateOf(false) }
    var modelId by remember(existing?.id) { mutableStateOf(existing?.modelId.orEmpty()) }
    var verified by remember(existing?.id) { mutableStateOf(existing?.verified == true) }
    var statusText by remember(existing?.id) { mutableStateOf("") }
    var statusError by remember(existing?.id) { mutableStateOf(false) }
    var busy by remember(existing?.id) { mutableStateOf(false) }
    var models by remember(existing?.id) { mutableStateOf<List<String>>(emptyList()) }
    var pickerOpen by remember(existing?.id) { mutableStateOf(false) }
    var confirmDelete by remember(existing?.id) { mutableStateOf(false) }

    val hasSavedKey = remember(existing?.id) { existing != null && account.secret(existing.id).isNotBlank() }

    fun resolveKey(): String = apiKey.trim().ifEmpty { existing?.let { account.secret(it.id) }.orEmpty() }

    fun probe(fetchList: Boolean) {
        if (busy) return
        val key = resolveKey()
        val cleanBase = baseUrl.trim().trimEnd('/')
        ConfigRules.urlError(cleanBase)?.let { statusText = it; statusError = true; return }
        if (key.isBlank()) { statusText = "请填写 API Key。"; statusError = true; return }
        busy = true
        statusText = ""
        statusError = false
        scope.launch {
            val probeSvc = ImageGenService(existing?.id ?: "probe", name.ifBlank { "probe" }, cleanBase, modelId.ifBlank { "probe" })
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
        busy = true
        statusText = ""
        statusError = false
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    account.saveService(
                        id = existing?.id,
                        name = name,
                        baseUrl = baseUrl,
                        modelId = modelId,
                        enteredKey = apiKey,
                        verified = verified,
                    )
                }
            }
            busy = false
            outcome.onSuccess { (saved, changed) ->
                if (changed) onCancelRunningForService(saved.id)
                onDone()
            }.onFailure { err ->
                statusError = true
                statusText = err.message ?: "保存失败"
            }
        }
    }

    val errorColor = MaterialTheme.colorScheme.error
    Column(Modifier.fillMaxSize().background(Chrome)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDone, modifier = Modifier.testTag("image-gen-editor-back")) {
                Text("返回", color = Ink)
            }
            Text(
                if (existing == null) "添加画图服务" else "编辑画图服务",
                Modifier.weight(1f).padding(horizontal = 8.dp),
                style = MaterialTheme.typography.titleMedium,
                color = Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = { save() },
                enabled = !busy,
                modifier = Modifier.testTag("image-gen-save"),
            ) {
                Text("保存", color = if (busy) Muted else Ink)
            }
        }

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
                    "https://img.example.test/v1",
                    "image-gen-base",
                    keyboardType = KeyboardType.Uri,
                )
                ModelCardDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("API Key", style = MaterialTheme.typography.labelMedium, color = Muted)
                        BasicTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it; verified = false },
                            singleLine = true,
                            visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink),
                            cursorBrush = SolidColor(Ink),
                            modifier = Modifier.fillMaxWidth().testTag("image-gen-key"),
                            decorationBox = { inner ->
                                if (apiKey.isEmpty()) {
                                    Text(
                                        if (hasSavedKey) "已保存密钥，留空保持不变" else "输入 API Key",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = Muted,
                                    )
                                }
                                inner()
                            },
                        )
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
                        onCancelRunningForService(existing.id)
                        scope.launch(Dispatchers.IO) {
                            account.deleteService(existing.id)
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

/** Compact non-blocking async image generation capsule shown inside the chat stream. */
@Composable
internal fun ImageGenStatusStrip(vm: AppState, friendId: String) {
    val allJobs by vm.imageGenRuntime.jobsByRole.collectAsState()
    val jobs = allJobs[friendId].orEmpty()
    AnimatedVisibility(jobs.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            jobs.forEach { job ->
                if (!job.isTerminal) {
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
                } else if (job.state == ImageGenJob.STATE_FAILED) {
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

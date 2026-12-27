package app.lianxu.independent

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed class BilibiliQrPhase {
    data object Loading : BilibiliQrPhase()
    data object Waiting : BilibiliQrPhase()
    data object Scanned : BilibiliQrPhase()
    data object Verifying : BilibiliQrPhase()
    data object Expired : BilibiliQrPhase()
    data class Error(val message: String) : BilibiliQrPhase()
    data object Success : BilibiliQrPhase()
}

/** Owns QR polling generation and cancellation. Never logs QR URLs, keys or credentials. */
internal class BilibiliQrSheetController(
    private val store: Store,
    private val scope: CoroutineScope,
    private val client: BilibiliQrClient,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val onLoggedIn: () -> Unit,
) {
    var phase by mutableStateOf<BilibiliQrPhase>(BilibiliQrPhase.Loading)
    var matrix by mutableStateOf<QrCodeMatrix?>(null)
    private var generation = 0
    private var job: Job? = null
    private var loginToken: BilibiliLoginToken? = null
    private val foreground = MutableStateFlow(false)
    @Volatile private var bgCount = 0L
    private var started = false

    private fun revokeLogin() {
        loginToken?.revoke()
        loginToken = null
    }

    fun onForeground() {
        foreground.value = true
        if (!started) start()
    }

    fun onBackground() {
        bgCount++
        foreground.value = false
    }

    fun start() {
        started = true
        revokeLogin()
        job?.cancel()
        val mine = ++generation
        phase = BilibiliQrPhase.Loading
        matrix = null
        job = scope.launch { run(mine) }
    }

    fun cancel() {
        foreground.value = false
        revokeLogin()
        generation++
        job?.cancel()
        job = null
    }

    fun refresh() = start()

    private suspend fun run(mine: Int) {
        foreground.first { it }
        if (mine != generation) return
        val registry = ToolRegistry(store)
        val snapshot = try {
            withContext(Dispatchers.IO) { registry.bilibiliAuth() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (mine == generation) phase = BilibiliQrPhase.Error("读取插件状态失败，请稍后重试")
            return
        }
        if (mine != generation) return
        if (!snapshot.present || !snapshot.enabled) {
            phase = BilibiliQrPhase.Error("B 站插件未启用，请先开启后再扫码")
            return
        }
        val expectedRev = snapshot.rev
        var code: BilibiliQrCode? = null
        var genRetried = false
        while (code == null) {
            code = try {
                client.generate()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!foreground.value && !genRetried) {
                    genRetried = true
                    foreground.first { it }
                    if (mine != generation) return
                    continue
                }
                if (mine == generation) phase = BilibiliQrPhase.Error("二维码获取失败，请检查网络后重试")
                return
            }
        }
        if (mine != generation) return
        val encoded = try {
            withContext(Dispatchers.Default) { QrCode.encode(code.url) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (mine != generation) return
        if (encoded == null) {
            phase = BilibiliQrPhase.Error("二维码生成失败，请刷新重试")
            return
        }
        matrix = encoded
        val ttlMs = (client.pollIntervalMs * client.maxPolls).coerceAtLeast(1L)
        val deadlineMs = nowMs() + ttlMs
        phase = BilibiliQrPhase.Waiting
        var polls = 0
        var skipDelay = false
        while (polls < client.maxPolls) {
            if (mine != generation) return
            if (nowMs() >= deadlineMs) {
                phase = BilibiliQrPhase.Expired
                return
            }
            if (!skipDelay) {
                val bgBefore = bgCount
                val wentBg = withTimeoutOrNull(client.pollIntervalMs) { foreground.first { !it }; true } == true
                if (wentBg || !foreground.value || bgCount != bgBefore) {
                    foreground.first { it }
                    if (mine != generation) return
                    if (polls >= client.maxPolls || nowMs() >= deadlineMs) {
                        phase = BilibiliQrPhase.Expired
                        return
                    }
                }
            }
            skipDelay = false
            if (!foreground.value) {
                foreground.first { it }
                if (mine != generation) return
                if (polls >= client.maxPolls || nowMs() >= deadlineMs) {
                    phase = BilibiliQrPhase.Expired
                    return
                }
            }
            if (mine != generation) return
            polls++
            val result = try {
                client.poll(code.qrcodeKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!foreground.value) {
                    foreground.first { it }
                    if (mine != generation) return
                    if (polls >= client.maxPolls || nowMs() >= deadlineMs) {
                        phase = BilibiliQrPhase.Expired
                        return
                    }
                    skipDelay = true
                    continue
                }
                if (mine == generation) phase = BilibiliQrPhase.Error("网络未连接，请稍后刷新重试")
                return
            }
            if (mine != generation) return
            when (result) {
                BilibiliQrPollResult.Waiting -> Unit
                BilibiliQrPollResult.Scanned -> phase = BilibiliQrPhase.Scanned
                BilibiliQrPollResult.Expired -> {
                    phase = BilibiliQrPhase.Expired
                    return
                }
                is BilibiliQrPollResult.Error -> {
                    phase = BilibiliQrPhase.Error(result.message)
                    return
                }
                is BilibiliQrPollResult.Success -> {
                    if (!foreground.value) {
                        foreground.first { it }
                        if (mine != generation) return
                    }
                    phase = BilibiliQrPhase.Verifying
                    revokeLogin()
                    val token = BilibiliLoginToken()
                    loginToken = token
                    if (mine != generation) { token.revoke(); return }
                    val nav = client.nav(result.sessdata)
                    if (mine != generation || token.isRevoked()) return
                    when (nav) {
                        is BilibiliNavResult.Ok -> {
                            BilibiliWbiCache.put(store.databaseName, nav.imgKey, nav.subKey)
                            val saved = try {
                                withContext(Dispatchers.IO) {
                                    ToolRegistry(store).saveBilibiliLogin(expectedRev, result.sessdata, nav.name, token)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                false
                            }
                            if (mine != generation) return
                            if (saved) {
                                onLoggedIn()
                                phase = BilibiliQrPhase.Success
                            } else {
                                phase = BilibiliQrPhase.Error("登录状态或插件状态已变化，请关闭后重新扫码")
                            }
                            return
                        }
                        BilibiliNavResult.Expired -> {
                            phase = BilibiliQrPhase.Error("B 站登录已过期，请刷新二维码重新扫码")
                            return
                        }
                        is BilibiliNavResult.Failed -> {
                            phase = BilibiliQrPhase.Error(nav.message)
                            return
                        }
                    }
                }
            }
        }
        if (mine == generation) phase = BilibiliQrPhase.Expired
    }
}

@Composable
internal fun BilibiliQrLoginSheet(
    store: Store,
    onDismiss: () -> Unit,
    onLoggedIn: () -> Unit,
    client: BilibiliQrClient? = null,
) {
    val scope = rememberCoroutineScope()
    val qrClient = client ?: remember { BilibiliQrClient.factory() }
    val latestDismiss by rememberUpdatedState(onDismiss)
    val latestLoggedIn by rememberUpdatedState(onLoggedIn)
    val controller = remember(store, qrClient) {
        BilibiliQrSheetController(store, scope, qrClient) { latestLoggedIn() }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> controller.onForeground()
                Lifecycle.Event.ON_STOP -> controller.onBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.cancel()
        }
    }
    LaunchedEffect(controller.phase) {
        if (controller.phase is BilibiliQrPhase.Success) latestDismiss()
    }
    Dialog(
        onDismissRequest = {
            controller.cancel()
            latestDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = .30f))
                .clickable(remember { MutableInteractionSource() }, null) {
                    controller.cancel()
                    latestDismiss()
                },
        ) {
            BilibiliQrSheetPanel(
                controller,
                { latestDismiss() },
                Modifier.align(Alignment.BottomCenter).clickable(remember { MutableInteractionSource() }, null, onClick = {}),
            )
        }
    }
}

@Composable
private fun BilibiliQrSheetPanel(controller: BilibiliQrSheetController, onClose: () -> Unit, modifier: Modifier) {
    val dark = Paper.luminance() < .5f
    val amber = if (dark) Color(0xFFE2B17A) else Color(0xFF8E5B28)
    val error = MaterialTheme.colorScheme.error
    val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    Surface(modifier.fillMaxWidth(), shape = shape, color = Paper, shadowElevation = 18.dp) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("B 站小号扫码", Modifier.weight(1f), color = Ink, style = MaterialTheme.typography.titleMedium)
                Box(
                    Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button) {
                        controller.cancel()
                        onClose()
                    }.testTag("bilibili-qr-close"),
                    contentAlignment = Alignment.Center,
                ) { Text("✕", color = Ink, fontSize = 17.sp) }
            }
            Spacer(Modifier.height(4.dp))
            BilibiliQrBox(controller, amber)
            Spacer(Modifier.height(12.dp))
            BilibiliQrStatus(controller, amber, error)
            Spacer(Modifier.height(10.dp))
            Text(
                "建议用小号 · 仅本机加密只读、不进备份，退出即清",
                color = Muted,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
    }
}

@Composable
private fun BilibiliQrBox(controller: BilibiliQrSheetController, amber: Color) {
    val phase = controller.phase
    val matrix = controller.matrix
    val showOverlay = phase is BilibiliQrPhase.Expired || phase is BilibiliQrPhase.Error
    Box(
        Modifier.size(246.dp).clip(RoundedCornerShape(16.dp)).background(Color.White)
            .semantics(mergeDescendants = true) { contentDescription = "B 站登录二维码" }.testTag("bilibili-qr-image"),
        contentAlignment = Alignment.Center,
    ) {
        if (matrix != null) {
            Canvas(Modifier.fillMaxSize()) {
                drawRect(Color.White)
                val cells = matrix.size
                val cell = size.minDimension / cells
                for (row in 0 until cells) for (col in 0 until cells) {
                    if (matrix[row, col]) {
                        drawRect(
                            Color.Black,
                            topLeft = Offset(col * cell, row * cell),
                            size = Size(cell + 0.35f, cell + 0.35f),
                        )
                    }
                }
            }
        }
        if (showOverlay) {
            Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = .88f)), contentAlignment = Alignment.Center) {
                when (phase) {
                    BilibiliQrPhase.Loading -> Text("正在生成二维码…", color = Muted, style = MaterialTheme.typography.bodySmall)
                    BilibiliQrPhase.Expired -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("二维码已过期", color = Ink, style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(10.dp))
                        QrRefreshButton(controller, amber)
                    }
                    is BilibiliQrPhase.Error -> Text("二维码不可用", color = Ink, style = MaterialTheme.typography.titleSmall)
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun QrRefreshButton(controller: BilibiliQrSheetController, amber: Color) {
    Box(
        Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(amber.copy(alpha = .16f))
            .clickable(role = Role.Button) { controller.refresh() }.testTag("bilibili-qr-refresh")
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("刷新二维码", color = Ink, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun BilibiliQrStatus(controller: BilibiliQrSheetController, amber: Color, error: Color) {
    val phase = controller.phase
    when (phase) {
        BilibiliQrPhase.Waiting -> Text(
            "用 B 站扫一扫 · 同手机可截屏相册扫码",
            color = Ink, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            modifier = Modifier.testTag("bilibili-qr-status"),
        )
        BilibiliQrPhase.Scanned -> Text(
            "已扫码，请在 B 站 App 上点确认",
            color = amber, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            modifier = Modifier.testTag("bilibili-qr-status"),
        )
        BilibiliQrPhase.Verifying -> Text(
            "正在确认登录…",
            color = amber, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            modifier = Modifier.testTag("bilibili-qr-status"),
        )
        BilibiliQrPhase.Loading -> Text(
            "正在生成二维码…", color = Muted, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("bilibili-qr-status"),
        )
        BilibiliQrPhase.Expired -> Text(
            "二维码已过期，请点击上方刷新", color = error, style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center, modifier = Modifier.testTag("bilibili-qr-status"),
        )
        is BilibiliQrPhase.Error -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                phase.message, color = error, style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, modifier = Modifier.testTag("bilibili-qr-status"),
            )
            Spacer(Modifier.height(8.dp))
            QrRefreshButton(controller, amber)
        }
        BilibiliQrPhase.Success -> Text(
            "登录成功", color = GreenText, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("bilibili-qr-status"),
        )
    }
}

package app.lianxu.independent

import android.Manifest
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Shared gallery-save + legacy storage-permission controller used by bubble long-press and fullscreen viewer. */
internal class ChatMediaSaveController(
    private val context: Context,
    private val friendId: String,
    private val vm: AppState,
    private val scope: CoroutineScope,
    private val mediaSaver: suspend (Context, ChatImageRef, ImageSource) -> Any?,
    private val hasPermission: (Context) -> Boolean,
    private val onNotice: (String) -> Unit,
    private val requestPermission: (ChatImageRef, ((String) -> Unit)?) -> Unit,
) {
    fun save(ref: ChatImageRef, onResult: ((String) -> Unit)? = null) {
        if (hasPermission(context)) saveNow(ref, onResult)
        else requestPermission(ref, onResult)
    }

    internal fun saveNow(ref: ChatImageRef, onResult: ((String) -> Unit)? = null) {
        scope.launch {
            val label = try {
                mediaSaver(context, ref, vm.processing.read { db -> ChatImages.source(db, ref) })
                "已保存到相册"
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                "没有相册写入权限"
            } catch (_: Exception) {
                "保存失败，请重试"
            }
            if (onResult != null) onResult(label) else onNotice(label)
        }
    }
}

@Composable
internal fun rememberChatMediaSaveController(
    context: Context,
    friendId: String,
    vm: AppState,
    scope: CoroutineScope,
    onNotice: (String) -> Unit,
): ChatMediaSaveController {
    val mediaSaver = LocalChatMediaSaver.current
    val hasPermission = LocalChatMediaPermissionCheck.current
    val currentNotice by rememberUpdatedState(onNotice)
    var pending by remember(friendId) { mutableStateOf<Pair<ChatImageRef, ((String) -> Unit)?>?>(null) }
    lateinit var controller: ChatMediaSaveController
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val req = pending
        pending = null
        if (req != null && req.first.friendId == friendId) {
            if (granted) controller.saveNow(req.first, req.second)
            else {
                val msg = "未授予存储权限，无法保存到相册"
                if (req.second != null) req.second!!.invoke(msg) else currentNotice(msg)
            }
        }
    }
    controller = remember(context, friendId, vm, scope, mediaSaver, hasPermission) {
        ChatMediaSaveController(
            context = context,
            friendId = friendId,
            vm = vm,
            scope = scope,
            mediaSaver = mediaSaver,
            hasPermission = hasPermission,
            onNotice = { currentNotice(it) },
            requestPermission = { ref, cb ->
                pending = ref to cb
                launcher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            },
        )
    }
    return controller
}

package app.lianxu.independent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable internal fun LocalUpdateNotice(vm:AppState, onOverlayChange:(Boolean)->Unit={}, onChecked:()->Unit={}){

    val repository=remember(vm){LocalUpdateRepository(vm.processing.store)}
    val checked by rememberUpdatedState(onChecked)
    val scope=rememberCoroutineScope()
    var note by remember{mutableStateOf<LocalReleaseNote?>(null)}
    var saving by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    LaunchedEffect(vm) {
        try {
            note = repository.pending(vm.releaseCheck.installed.versionCode)
            vm.releaseCheck.startup(localNoticePending = note != null)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { vm.releaseCheck.startup(localNoticePending = true) }
        checked()
    }
    fun close(after:()->Unit={}){val current=note?:return;if(saving)return;if(error.isNotBlank()){note=null;after();return};saving=true;scope.launch{try{repository.acknowledge(current.code);note=null;after()}catch(e:CancellationException){throw e}catch(_:Exception){error="阅读记录未保存。再次关闭可继续使用，下次启动仍会提醒。"}finally{saving=false}}}
    if (note == null || vm.friends.isEmpty()) {
        val dialog = vm.releaseCheck.dialog
        LaunchedEffect(dialog != null) { onOverlayChange(dialog != null) }
        dialog?.let { NewReleaseDialog(it, vm.releaseCheck) }
        return
    }
    val showing = note != null
    LaunchedEffect(showing) { onOverlayChange(showing) }
    note?.let { release ->
        BackupSheet("${release.title} 更新了","",{close()},Modifier.testTag("update-notice"),badge="v${release.version}",footer={
            BackupActions({close{vm.open("settings-updates")}},"知道了","update-acknowledge",enabled=!saving,
                cancelLabel="查看完整更新",cancelEnabled=!saving){close()}
        }) {
            SheetPanel {
                NumberedUpdates(UpdatesPresentation.noticeSummary(release),"notice")
                if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            }
        }
    }
}

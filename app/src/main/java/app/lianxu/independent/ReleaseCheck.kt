package app.lianxu.independent

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class UpdateReminder(val laterUntil: Long = 0, val skippedCode: Long = 0) {
    fun permits(code: Long, now: Long) = code > skippedCode && now >= laterUntil
}
internal enum class ReleaseStatus { Idle, Checking, Available, Latest, Offline }

/** Calls and UI state transitions are confined to the view model's main scope. */
internal class ReleaseCheck(
    private val scope: CoroutineScope,
    val installed: InstalledBuild,
    private val fetch: suspend () -> ReleaseManifest,
    private val readReminder: () -> UpdateReminder,
    private val saveReminder: (UpdateReminder) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    var status by mutableStateOf(ReleaseStatus.Idle)
        private set
    var available by mutableStateOf<ReleaseManifest?>(null)
        private set
    var dialog by mutableStateOf<ReleaseManifest?>(null)
        private set
    private var reminder = UpdateReminder()
    private var started = false
    private var busy = false
    private var manual = false

    fun startup(localNoticePending: Boolean) {
        if (started) return
        started = true
        check(allowAutomaticDialog = !localNoticePending)
    }

    fun manualCheck() {
        started = true
        available?.let { dialog = it; return }
        manual = true
        status = ReleaseStatus.Checking
        check(allowAutomaticDialog = false)
    }

    private fun check(allowAutomaticDialog: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (release, saved) = withContext(io) { fetch() to readReminder() }
                reminder = saved
                if (release.code > installed.versionCode) {
                    available = release
                    status = ReleaseStatus.Available
                    if (manual || allowAutomaticDialog && saved.permits(release.code, now())) dialog = release
                } else if (manual) status = ReleaseStatus.Latest
            } catch (_: IOException) {
                if (manual) status = ReleaseStatus.Offline
            } finally {
                busy = false
                manual = false
            }
        }
    }

    fun later() {
        if (dialog == null) return
        dismiss(reminder.copy(laterUntil = now() + 24L * 60 * 60 * 1000))
    }

    fun skip() {
        val release = dialog ?: return
        dismiss(reminder.copy(skippedCode = maxOf(release.code, reminder.skippedCode)))
    }

    private fun dismiss(value: UpdateReminder) {
        reminder = value
        saveReminder(value)
        dialog = null
    }

    fun downloadOpened() { dialog = null }

    companion object {
        fun forApp(context: Context, store: Store, scope: CoroutineScope): ReleaseCheck {
            val prefs by lazy { context.getSharedPreferences("release-check-" + store.databaseName, Context.MODE_PRIVATE) }
            return ReleaseCheck(scope, InstalledBuild.read(context), AppServices.releaseFeed,
                { UpdateReminder(prefs.getLong("laterUntil", 0), prefs.getLong("skippedVersionCode", 0)) },
                { reminder ->
                    prefs.edit {
                        putLong("laterUntil", reminder.laterUntil)
                        putLong("skippedVersionCode", reminder.skippedCode)
                    }
                })
        }
    }
}

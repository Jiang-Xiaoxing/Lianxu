package app.lianxu.independent

import android.content.ActivityNotFoundException
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

@Composable internal fun NewReleaseDialog(release: ReleaseManifest, check: ReleaseCheck) {
    val uri = LocalUriHandler.current
    var failed by remember(release.url) { mutableStateOf(false) }
    Dialog(onDismissRequest = check::later) {
        Surface(
            modifier = Modifier.widthIn(max = 390.dp).fillMaxWidth().testTag("new-release-dialog"),
            shape = RoundedCornerShape(22.dp), color = Paper,
            border = androidx.compose.foundation.BorderStroke(.5.dp, Line)
        ) {
            Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 20.dp, bottom = 8.dp)) {
                Text("恋叙", style = BrandStyle, color = Ink)
                Text("有新版本 v" + release.version + " 可以更新", color = Muted,
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Line)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    release.highlights.forEach { highlight ->
                        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            Spacer(Modifier.padding(top = 9.dp).size(5.dp).background(ConfigSuccess, CircleShape))
                            Text(highlight, style = MaterialTheme.typography.bodyMedium, color = Ink)
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                SoftButton(onClick = {
                    try {
                        if (ReleaseManifest.allowed(release.url, release.version)) {
                            uri.openUri(release.url)
                            check.downloadOpened()
                        }
                    } catch (_: ActivityNotFoundException) { failed = true }
                      catch (_: IllegalArgumentException) { failed = true }
                      catch (_: SecurityException) { failed = true }
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("release-download"),
                    shape = RoundedCornerShape(13.dp)) {
                    Text("下载新版", fontWeight = FontWeight.SemiBold)
                }
                if (failed) Text("暂时无法打开浏览器。", color = Muted, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    SoftTextButton(onClick = check::later, modifier = Modifier.testTag("release-later")) { Text("稍后再说", color = Muted, fontSize = 13.sp) }
                    Spacer(Modifier.width(1.dp).height(12.dp).background(Line))
                    SoftTextButton(onClick = check::skip, modifier = Modifier.testTag("release-skip")) { Text("跳过此版本", color = Muted, fontSize = 13.sp) }
                }
            }
        }
    }
}

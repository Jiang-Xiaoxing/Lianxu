package app.lianxu.independent

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

private val SettingsPaper:androidx.compose.ui.graphics.Color @Composable get()=Chrome
private val SettingsInk:androidx.compose.ui.graphics.Color @Composable get()=Ink
private val SettingsMuted:androidx.compose.ui.graphics.Color @Composable get()=Muted

@Composable internal fun SettingsDirectory(vm:AppState,models:ModelConfigState=viewModel(),onQizhiRowBounds:(androidx.compose.ui.geometry.Rect)->Unit={},revealQizhiRowKey:Int=0) {
    val store=vm.processing.store
    val scrollState=rememberScrollState()
    LaunchedEffect(revealQizhiRowKey) {
        if (revealQizhiRowKey > 0) {
            snapshotFlow { scrollState.maxValue }.first { it > 0 }
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    var seconds by remember { mutableIntStateOf(ReplyDelay.DEFAULT) }
    var editing by remember { mutableStateOf(false) }
    var thinkingDisplay by remember { mutableStateOf(ThinkingDisplay.DEFAULT) }
    var thinkingOpen by remember { mutableStateOf(false) }
    var worldBookCount by remember { mutableIntStateOf(0) }
    val thinkingRevision by ThinkingDisplay.revision.collectAsState()
    LaunchedEffect(store) { seconds=ReplyDelay.seconds(store) }
    LaunchedEffect(store,thinkingRevision) { thinkingDisplay=ThinkingDisplay.current(store) }
    LaunchedEffect(vm,vm.worldBookRevision) { worldBookCount=vm.worldBooks.list().size }
    if(editing)ReplyDelaySheet(seconds,{editing=false}) { value ->
        if(store.savePreference(ReplyDelay.KEY,value.toString())==-1L)throw android.database.SQLException("保存失败")
        seconds=value
        editing=false
    }
    if(thinkingOpen)ThinkingDisplaySheet(thinkingDisplay,{thinkingOpen=false}) { value ->
        ThinkingDisplay.save(store,value)
        thinkingDisplay=value
        thinkingOpen=false
    }
    LaunchedEffect(models,models.vaultVersion){models.loadDirectory()}
    val summary=modelDirectorySummary(models.loaded,models.readError,models.configs,models.defaultId)
    Column(Modifier.fillMaxSize().background(SettingsPaper).verticalScroll(scrollState).padding(UiSpace.page).testTag("settings-home"),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        SectionLabel("聊天与陪伴")
        DirectoryGroup {
            DirectoryRow("model","大模型配置",tag="settings-models",descriptionTag="settings-model-summary",value=summary){vm.open("models")}
            DirectoryDivider()
            DirectoryRow("purposes","模型用途",tag="settings-purposes"){vm.open("models-purposes")}
            DirectoryDivider()
            DirectoryRow("nodes","记忆与向量",tag="settings-memory-hub",
                value=if(vm.friends.isEmpty())"暂无角色" else "${vm.friends.size} 位角色"){vm.open("settings-memory-hub")}
            DirectoryDivider()
            DirectoryRow("memory","记忆规则",tag="settings-memory-rules"){vm.open("settings-memory")}
            DirectoryDivider()
            DirectoryRow("book","世界书",tag="settings-worldbook",value=if(worldBookCount>0)"$worldBookCount 本" else ""){vm.open("worldbook-list")}
            DirectoryDivider()
            DirectoryRow("delay","回复延迟",tag="settings-reply-delay",value=if(seconds==0)"立刻回复" else "${seconds} 秒"){editing=true}
            DirectoryDivider()
            DirectoryRow("thinking","思考显示",tag="settings-thinking-display",value=thinkingDisplay.label){thinkingOpen=true}
            DirectoryDivider()
            DirectoryRow("tools","扩展包",tag="settings-toolbox"){vm.open("toolbox")}
        }
        SettingsPluginSlotsSection(vm)
        SectionLabel("帮助与数据")
        DirectoryGroup {
            DirectoryRow("qizhi","栖枝",description="有问必答",tag="settings-qizhi-steward",
                descriptionTag="settings-qizhi-description",onBounds=onQizhiRowBounds){vm.open("qizhi-steward")}
            DirectoryDivider()
            DirectoryRow("archive","备份与诊断",tag="settings-role-archive"){vm.open("role-archive")}
        }
        SectionLabel("应用")
        DirectoryGroup {
            val check = vm.releaseCheck
            val value = when (check.status) {
                ReleaseStatus.Idle -> "v" + check.installed.versionName
                ReleaseStatus.Checking -> "检查中…"
                ReleaseStatus.Available -> ""
                ReleaseStatus.Latest -> "已是最新"
                ReleaseStatus.Offline -> "暂连不上"
            }
            DirectoryRow("check-release", "检查更新", tag = "settings-check-release", value = value,
                enabled = check.status != ReleaseStatus.Checking,
                versionBadge = check.available?.let { "新版本 v" + it.version }, onClick = check::manualCheck)
            DirectoryDivider()
            DirectoryRow("updates","更新说明",tag="settings-updates"){vm.open("settings-updates")}
            DirectoryDivider()
            DirectoryRow("about","关于恋叙",tag="settings-info"){vm.open("settings-info")}
        }
    }
}

internal fun modelDirectorySummary(loaded:Boolean,readError:Boolean,configs:List<ModelConfig>,defaultId:String):String=when{
    readError->"请查看"
    !loaded->""
    configs.isEmpty()->"未配置"
    else->configs.firstOrNull{it.id==defaultId}?.name?:"未选择"
}

@Composable internal fun DirectoryGroup(content:@Composable ColumnScope.()->Unit){
    val shape=RoundedCornerShape(UiSpace.radius)
    Column(Modifier.fillMaxWidth().clip(shape).background(Paper).border(.5.dp,Line,shape),content=content)
}

@Composable internal fun DirectoryDivider(){
    HorizontalDivider(Modifier.padding(start=64.dp,end=14.dp),thickness=.5.dp,color=Line)
}

/**
 * 设置目录与所属子页的行：整行可点、不画导航尾箭头，当前值靠右。
 * 2026-12-12 全局 UI 整理·批次一按批准稿统一标题、行高与次级信息。
 * 角色资料等页面在批准稿里保留尾箭头，用 chevron=true 打开。
 */
@Composable internal fun DirectoryRow(icon:String,title:String,description:String="",tag:String,descriptionTag:String="",value:String="",
    enabled:Boolean=true, versionBadge:String?=null, badgeColor:androidx.compose.ui.graphics.Color=ConfigSuccess,
    valueColor:androidx.compose.ui.graphics.Color=SettingsMuted, valueTabular:Boolean=false,
    chevron:Boolean=false, onBounds:((androidx.compose.ui.geometry.Rect)->Unit)?=null, onClick:()->Unit) {
    val hasDescription = description.isNotBlank()
    val summaryTag = if (descriptionTag.isEmpty()) Modifier else Modifier.testTag(descriptionTag)
    val boundsModifier = if (onBounds == null) Modifier else Modifier.onGloballyPositioned { onBounds(it.boundsInRoot()) }
    Row(Modifier.fillMaxWidth().heightIn(min=if (hasDescription) 66.dp else 56.dp).then(boundsModifier).clickable(enabled=enabled,role=Role.Button,onClick=onClick).testTag(tag).padding(horizontal=16.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
        DirectoryBadge(icon);Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(title,color=SettingsInk,style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.Medium)
            if (hasDescription) Text(description,summaryTag,style=MaterialTheme.typography.bodySmall,color=SettingsMuted,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
        if (versionBadge != null) Text(versionBadge,
            Modifier.widthIn(max=140.dp).background(badgeColor.copy(alpha=.12f),RoundedCornerShape(50)).padding(horizontal=9.dp,vertical=3.dp),
            color=badgeColor,style=MaterialTheme.typography.labelMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
        if(value.isNotEmpty()) Text(value,Modifier.widthIn(max=150.dp).then(if (hasDescription) Modifier else summaryTag).padding(start=8.dp),
            color=valueColor,style=if(valueTabular)MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings="tnum") else MaterialTheme.typography.bodyMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
        if (chevron) { Spacer(Modifier.width(10.dp)); Text("›",color=SettingsMuted,fontSize=19.sp) }
    }
}

@Composable private fun SettingsPage(title:String,onBack:()->Unit,content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxSize().background(SettingsPaper)) {
        AppTopBar(title,onBack,"settings-back","返回设置")
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),verticalArrangement=Arrangement.spacedBy(16.dp),content=content)
    }
}

@Composable internal fun DataAndVersion(onBack:()->Unit) {
    val context=LocalContext.current
    val build=remember(context){runCatching{InstalledBuild.read(context)}.getOrNull()}
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    var qqCopied by remember { mutableStateOf(false) }
    LaunchedEffect(qqCopied) {
        if (qqCopied) {
            delay(2000)
            qqCopied = false
        }
    }
    SettingsPage("关于恋叙",onBack) {
        Column(Modifier.fillMaxWidth().testTag("settings-info-page").padding(vertical=24.dp),
            horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("恋叙", style=BrandStyle, color=Ink)
            Text("安静陪伴，数据留在自己手里",style=MaterialTheme.typography.bodySmall,color=Muted)
            Text("启动时会自动检查是否有新版本。",style=MaterialTheme.typography.bodySmall,color=Muted)
            Text(build?.versionLabel ?: "暂时无法读取", Modifier.testTag("settings-version")
                .background(MaterialTheme.colorScheme.surfaceContainer,RoundedCornerShape(50)).padding(horizontal=12.dp,vertical=4.dp),
                style=MaterialTheme.typography.labelMedium,color=Ink)
        }
        Column(Modifier.fillMaxWidth().background(Paper,RoundedCornerShape(18.dp)).padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("隐私与存储",style=MaterialTheme.typography.labelSmall,color=Muted)
            Text("角色、聊天、记忆与加密后的 API 密钥均保存在本机，不会自动上传。卸载应用会清除数据，换手机前请先做好备份。",style=MaterialTheme.typography.bodyMedium,color=Ink)
        }
        DirectoryGroup {
            InformationRow("作者", AppInformation.AUTHOR)
            InformationRow(
                "交流反馈 QQ 群",
                if (qqCopied) "${AppInformation.QQ_GROUP} · 已复制" else "${AppInformation.QQ_GROUP} · 复制",
                tag = "settings-qq-group",
            ) {
                runCatching {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("恋叙交流反馈 QQ 群", AppInformation.QQ_GROUP))
                }
                qqCopied = true
            }
            InformationRow("开源许可", AppInformation.LICENSE)
            InformationRow("项目源码", "›") { uri.openUri(AppInformation.REPOSITORY) }
            InformationRow("查看许可", "›") { uri.openUri(AppInformation.LICENSE_URL) }
            InformationRow("第三方致谢", "›", last=true) { uri.openUri(AppInformation.NOTICES_URL) }
        }
    }
}

@Composable internal fun UpdatesScreen(onBack:()->Unit){
    val context=LocalContext.current
    val build=remember(context){runCatching{InstalledBuild.read(context)}.getOrNull()}
    SettingsPage("更新说明",onBack){
        UpdatesContent(build)
    }
}

/** Independent role directory entered from Settings -> 记忆与向量. */
@Composable internal fun MemoryRoleDirectoryScreen(vm: AppState) {
    val friends = vm.friends
    val vectorStates by vm.vectorBackfillStates.collectAsState()
    var memoryCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(friends.map { it.id }, vm.processingRevision) {
        val counts = mutableMapOf<String, Int>()
        friends.forEach { friend ->
            counts[friend.id] = runCatching { vm.processing.memories(friend.id).count { it.visibleInMemoryUi() } }.getOrDefault(0)
            vm.refreshVectorStatus(friend.id)
        }
        memoryCounts = counts
    }
    Column(
        Modifier.fillMaxSize().background(SettingsPaper).testTag("settings-memory-hub-page")
    ) {
        AppTopBar("记忆与向量", { vm.back() }, "settings-back", "返回设置")
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (friends.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = Paper,
                    border = BorderStroke(.5.dp, Line),
                    modifier = Modifier.fillMaxWidth().testTag("settings-memory-hub-empty")
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("还没有角色", style = MaterialTheme.typography.titleMedium, color = SettingsInk)
                        Text(
                            "创建角色后，就可以直接在这里查看她的记忆列表、记忆星图与本地向量建档。",
                            style = MaterialTheme.typography.bodySmall,
                            color = SettingsMuted
                        )
                        Spacer(Modifier.height(2.dp))
                        PrimaryAction("创建角色", modifier = Modifier.testTag("settings-memory-hub-create")) {
                            vm.open("create")
                        }
                    }
                }
            } else {
                Text(
                    "选择一位角色，查看她的记忆列表、星图与本地向量",
                    Modifier.padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = SettingsMuted
                )
                friends.forEach { friend ->
                    val count = memoryCounts[friend.id]
                    val vectorState = vectorStates[friend.id]
                    val shape = RoundedCornerShape(18.dp)
                    Surface(
                        shape = shape,
                        color = Paper,
                        border = BorderStroke(.5.dp, Line),
                        modifier = Modifier.fillMaxWidth().clip(shape)
                            .clickable(role = Role.Button) { vm.open("processing-role", friend.id) }
                            .testTag("settings-memory-role-${friend.id}")
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Avatar(friend, 44)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    friend.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = SettingsInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val subtitle = buildAnnotatedString {
                                    when {
                                        count == null -> append("读取中…")
                                        count == 0 -> append("还没有记下什么")
                                        else -> {
                                            append("${vectorCount(count)} 条记忆")
                                            if (vectorState != null) {
                                                append(" · ")
                                                when {
                                                    vectorState.running -> withStyle(SpanStyle(color = GreenText, fontWeight = FontWeight.Medium)) {
                                                        append("向量补建中 ${vectorPercent(vectorState.indexed, vectorState.indexable)}%")
                                                    }
                                                    !vectorState.configured -> append("未配置向量")
                                                    vectorState.indexable > 0 && vectorState.indexed >= vectorState.indexable ->
                                                        withStyle(SpanStyle(color = GreenText, fontWeight = FontWeight.Medium)) {
                                                            append("向量已全部建档")
                                                        }
                                                    vectorState.indexable > 0 ->
                                                        append("向量 ${vectorCount(vectorState.indexed)} / ${vectorCount(vectorState.indexable)}")
                                                    else -> append("暂无可建档向量")
                                                }
                                            }
                                        }
                                    }
                                }
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SettingsMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text("›", color = SettingsMuted, fontSize = 19.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun InformationRow(title:String,value:String,last:Boolean=false,tag:String="",open:(()->Unit)?=null) {
    Row(Modifier.fillMaxWidth()
        .then(if(open==null) Modifier else Modifier.clickable(role=Role.Button,onClick=open))
        .then(if(tag.isEmpty()) Modifier else Modifier.testTag(tag))
        .heightIn(min=UiSpace.action).padding(horizontal=16.dp), verticalAlignment=Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium,color=Ink)
        Text(value,style=MaterialTheme.typography.bodyMedium,color=Muted)
    }
    if (!last) HorizontalDivider(Modifier.padding(horizontal=16.dp), thickness=.5.dp, color=Line)
}

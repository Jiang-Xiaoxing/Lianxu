package app.lianxu.independent

import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import android.os.Bundle
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale

class MainActivity:ComponentActivity(){
    private var notificationIntent by mutableStateOf<android.content.Intent?>(null)
    private fun consumeNotification(value:android.content.Intent):android.content.Intent? {
        val request=android.content.Intent(value)
        value.removeExtra(CompanionNotifications.ROLE);value.removeExtra(CompanionNotifications.MESSAGE)
        if(value.data?.scheme=="lianxu")value.data=null
        return request.takeIf{!it.getStringExtra(CompanionNotifications.ROLE).isNullOrBlank()&&it.getLongExtra(CompanionNotifications.MESSAGE,0)>0}
    }
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);DiagnosticEnvironment.attach(this);notificationIntent=consumeNotification(intent);enableEdgeToEdge();setContent{LianxuTheme{
        val vm:AppState=viewModel()
        LaunchedEffect(vm.ready,notificationIntent){if(vm.ready){notificationIntent?.let{i->val role=i.getStringExtra(CompanionNotifications.ROLE);val id=i.getLongExtra(CompanionNotifications.MESSAGE,0);if(role!=null&&id>0)vm.notificationOpen(role,id)};notificationIntent=null}}
        Lianxu(vm)
    }}}
    override fun onStart(){super.onStart();OnDemandBrowser.attach(this)}
    override fun onStop(){OnDemandBrowser.detach(this);super.onStop()}
    override fun onDestroy(){OnDemandBrowser.detach(this);DiagnosticEnvironment.detach(this);super.onDestroy()}
    override fun onNewIntent(intent:android.content.Intent){super.onNewIntent(intent);notificationIntent=consumeNotification(intent)}
}
@Composable fun Lianxu(vm:AppState=viewModel()){
    val context=LocalContext.current
    val qizhiPrefs=remember(context){QizhiPreferences(context)}
    var creationDraft by rememberSaveable(stateSaver=RoleCreationDraftSaver){mutableStateOf(RoleCreationDraft())}
    var creationConfigOpen by rememberSaveable{mutableStateOf(false)}
    var guideCreated by rememberSaveable{mutableStateOf(false)}
    var updateOverlay by remember{mutableStateOf(false)}
    var updateChecked by remember{mutableStateOf(false)}
    var spotlightSeen by remember{mutableStateOf(qizhiPrefs.spotlightSeen())}
    var spotlightStep by rememberSaveable{mutableIntStateOf(0)}
    var tab2Rect by remember{mutableStateOf<Rect?>(null)}
    var qizhiRowRect by remember{mutableStateOf<Rect?>(null)}
    var qizhiSettingsRect by remember{mutableStateOf<Rect?>(null)}
    var qizhiPrimaryRect by remember{mutableStateOf<Rect?>(null)}
    var qizhiReadiness by remember{mutableStateOf<QizhiReadiness?>(null)}
    var modelAddRect by remember{mutableStateOf<Rect?>(null)}
    var modelSpotlightTriggerTick by remember{mutableIntStateOf(0)}
    var spotlightRevealTick by remember{mutableIntStateOf(0)}
    fun updateCreation(value:RoleCreationDraft){
        val changed=value.creationId!=creationDraft.creationId||value.text!=creationDraft.text
        if(changed)vm.creationPolisher.cancel()
        creationDraft=if(changed)value.copy(polished=null,usePolished=false)else value
    }
    if (vm.ready && vm.page !in setOf("models","models-purposes")) SideEffect {
        ProcessDiagnostics.view(if(vm.page!="home") vm.page else when(vm.tab) {
            1 -> "contacts"; 2 -> "settings"; 3 -> "profile"; else -> "home"
        })
    }
    val guidedCreate=vm.page=="create-guide"
    val warmPage=guidedCreate
    val activity=LocalActivity.current as? ComponentActivity
    if(warmPage && activity!=null){
        DisposableEffect(activity.window){
            val clear=android.graphics.Color.TRANSPARENT
            val light=SystemBarStyle.light(clear,clear)
            activity.enableEdgeToEdge(statusBarStyle=light,navigationBarStyle=light)
            onDispose { activity.enableEdgeToEdge() }
        }
    }
    LaunchedEffect(vm.page){if(vm.page=="home"){creationConfigOpen=false}}
    LaunchedEffect(vm.page,vm.friends.size){
        if(vm.page=="chat"&&guideCreated){creationDraft=RoleCreationDraft();guideCreated=false;creationConfigOpen=false}
    }
    fun markSpotlightSeen(){
        qizhiPrefs.saveSpotlightSeen(true)
        if(!spotlightSeen)spotlightSeen=true
        if(spotlightStep!=0)spotlightStep=0
        if(spotlightRevealTick!=0)spotlightRevealTick=0
    }
    LaunchedEffect(vm.ready,vm.startupFailed,vm.page,updateOverlay,updateChecked,spotlightSeen){
        if(vm.ready&&!vm.startupFailed&&vm.page=="home"&&!spotlightSeen&&updateChecked&&!updateOverlay&&spotlightStep==0){
            spotlightStep=1
        }
    }
    LaunchedEffect(vm.page){
        when {
            vm.page=="qizhi-steward" && !spotlightSeen && spotlightStep in 1..2 -> {
                spotlightStep=3
            }
            vm.page=="qizhi-steward" && !spotlightSeen && spotlightStep==0 -> {
                markSpotlightSeen()
            }
            spotlightStep==3 && vm.page !in setOf("qizhi-steward","models","models-purposes") -> {
                markSpotlightSeen()
            }
            spotlightStep==4 && vm.page !in setOf("models","models-purposes") -> {
                markSpotlightSeen()
            }
        }
    }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val chatState=rememberSaveableStateHolder()
    var rememberedChatIds by rememberSaveable(stateSaver=listSaver<List<String>,String>(save={it},restore={it.toList()})){mutableStateOf(emptyList<String>())}
    LaunchedEffect(vm.ready,vm.friends.map{vm.chatSlot(it.id)},vm.page,vm.activeId){if(vm.ready){
        val live=vm.friends.map{vm.chatSlot(it.id)}.toSet()
        val known=rememberedChatIds.toSet()+(if(vm.page=="chat")setOf(vm.chatSlot(vm.activeId))else emptySet())
        (known-live).forEach{chatState.removeState("chat-$it")}
        rememberedChatIds=known.intersect(live).toList()
    }}
    // Role generation belongs to the ViewModel; backgrounding only pauses its animation.
    DisposableEffect(lifecycle, vm) {
        vm.chatHostLifecycle = lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) vm.foreground()
            if (event == Lifecycle.Event.ON_STOP) {
                if (vm.page == "chat") vm.leaveChat(vm.activeId)
                if (activity?.isChangingConfigurations != true) vm.qizhiSession.cancelInFlight()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (vm.chatHostLifecycle === lifecycle) vm.chatHostLifecycle = null
        }
    }
    if(vm.page=="chat") DisposableEffect(lifecycle,vm.activeId){
        val role=vm.activeId
        var visible=false
        fun record(show:Boolean){if(show!=visible){visible=show;if(show)CompanionRuntime.foreground(role) else CompanionRuntime.leave(role)}}
        val observer=LifecycleEventObserver{_,_->record(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))}
        lifecycle.addObserver(observer);record(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        onDispose{lifecycle.removeObserver(observer);record(false)}
    }
    BackHandler(vm.page!="home"&&!guidedCreate){vm.back()}
    BackHandler(enabled = spotlightStep != 0 && !updateOverlay){markSpotlightSeen()}
    val notice:@Composable ()->Unit={
        if(vm.startupFailed)Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(start=12.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically){
            Text(vm.error,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onErrorContainer)
            SoftTextButton(onClick=vm::retryStartup){Text("重试")}
        }else if(vm.error.isNotEmpty())Text(vm.error,Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onErrorContainer)
    }
    CompositionLocalProvider(LocalRoleAvatars provides vm.roleAvatars){
        Box(Modifier.fillMaxSize()){
            Surface(Modifier.fillMaxSize(),color=if(warmPage)FirstEncounterPaper else Chrome){Column(if(warmPage) Modifier else Modifier.safeDrawingPadding().imePadding()){
                if(!warmPage)notice()
                if(!vm.ready){if(!vm.startupFailed)Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){CircularProgressIndicator()}}
                else SoftPage(vm.page to vm.activeId,{from,to->if(vm.goingBack || to.first=="home")-1 else if(from.first==to.first)0 else 1}){route->
                    if(route.second!=vm.activeId && route.first!="home")return@SoftPage
                    when(route.first){
                    "home"->Home(vm,onTabRect={index,rect->if(index==2)tab2Rect=rect},onQizhiRowRect={qizhiRowRect=it},revealQizhiRowKey=spotlightRevealTick)
                    "chat"->chatState.SaveableStateProvider("chat-${vm.chatSlot(vm.activeId)}"){Chat(vm)}
                    "theater"->if(vm.page=="theater")key(route.second){TheaterScreen(vm)}
                    "keepsake"->KeepsakeBookScreen(vm)
                    "role-keepsake"->key(route.second){KeepsakeBookScreen(vm, route.second)}
                    "worldbook-list"->WorldBookListScreen(vm)
                    "worldbook-detail"->key(route.second){WorldBookDetailScreen(vm, route.second)}
                    "worldbook-entry"->key(route.second,vm.editingWorldBookEntry?.id){WorldBookEntryEditScreen(vm, route.second)}
                    "role-worldbooks"->key(route.second){RoleWorldBookLinkScreen(vm, route.second)}
                    "card-import"->CharacterCardImportScreen(vm)
                    "card-export"->key(route.second){CharacterCardExportScreen(vm, route.second)}
                    "detail"->Detail(vm)
                    "role-card"->key(route.second){RoleCardScreen(vm)}
                    "role-prompts"->RolePromptsScreen(vm)
                    "role-learning","role-relationship"->key(route.second,route.first){InnerWorldScreen(vm, route.first)}
                    "processing-role"->key(route.second){MemoryHubScreen(vm, route.second)}
                    "role-companion"->CompanionSettingsScreen(vm)
                    "toolbox"->ToolboxScreen(vm)
                    "role-voice"->BreezeRoleSettings(vm)
                    "role-image-gen"->RoleImageGenSettingsScreen(vm)
                    "toolbox-stickers"->StickerLibrary(vm)
                    "toolbox-network"->NetworkPage(vm)
                    "toolbox-plugin"->ExternalToolPage(vm,route.second)
                    "toolbox-open-plugin"->key(route.second){PluginDetailScreen(vm,route.second)}
                    "toolbox-image"->ToolboxImageScreen(vm)
                    "toolbox-video"->ToolboxVideoScreen(vm)
                    "toolbox-theater"->ToolboxTheaterScreen(vm)
                    "toolbox-memory"->ToolboxMemoryScreen(vm)
                    "toolbox-contact"->ToolboxContactScreen(vm)
                    "create-guide"->RoleCreationGuide(creationDraft,{updateCreation(it)},vm.busy,saved=vm.savedCreationId==creationDraft.creationId,
                        notice=notice,polisher=vm.creationPolisher,onConfigure={vm.creationPolisher.cancel();creationConfigOpen=true;vm.open("models")},
                        onExit={vm.back()},onCreate={draft->guideCreated=true;vm.createCompanion(draft.name,draft.definition,draft.expression,draft.opening,draft.extra,draft.relationship,draft.creationId)})
                    "create"->Create(vm)
                    "role-archive"->RoleArchiveScreen(vm)
                    "search"->RoleSearch(vm)
                    "search-detail"->GeneratedRoleDetail(vm)
                    "models"->ModelConfigScreen(initialTab=if(vm.modelsVectorReturnPending) 1 else if(vm.voiceGuideNotice!=null) 2 else 0,voiceGuideNotice=vm.voiceGuideNotice,
                        onBack={if(creationConfigOpen){creationConfigOpen=false;vm.open("create-guide")}else vm.back()},
                        saveForPurpose=if(creationConfigOpen)ModelPurpose.CHAT else null,
                        initialEditConfigId=if(creationConfigOpen)null else vm.modelsTargetConfigId,
                        initialPurpose=if(creationConfigOpen)null else vm.modelsTargetPurpose,
                        returnToChatOnDone=!creationConfigOpen && !vm.modelsReturnChatId.isNullOrBlank(),
                        onInitialHandled={vm.clearModelsTarget()},
                        onSpotlightTargetBounds={modelAddRect=it},
                        spotlightTriggerTick=modelSpotlightTriggerTick,
                        onOpenVectorBackfill={if(vm.modelsVectorReturnPending)vm.back() else vm.open("settings-memory-hub")},
                        imageGenAccount=vm.imageGenAccount,
                        onCancelImageGenService={vm.imageGenRuntime.cancelForService(it)},
                        onCaptureImageGenTargets={vm.imageGenRuntime.captureActiveTargetsForService(it)},
                        onCancelImageGenTargets={vm.imageGenRuntime.cancelCapturedAfterCommit(it)},
                    )
                    "models-purposes"->ModelConfigScreen(
                        onBack={vm.back()},
                        startAtPurposes=true,
                        onSpotlightTargetBounds={modelAddRect=it},
                        spotlightTriggerTick=modelSpotlightTriggerTick,
                        onOpenVectorBackfill={if(vm.modelsVectorReturnPending)vm.back() else vm.open("settings-memory-hub")},
                        imageGenAccount=vm.imageGenAccount,
                        onCancelImageGenService={vm.imageGenRuntime.cancelForService(it)},
                        onCaptureImageGenTargets={vm.imageGenRuntime.captureActiveTargetsForService(it)},
                        onCancelImageGenTargets={vm.imageGenRuntime.cancelCapturedAfterCommit(it)},
                    )
                    "settings-memory-hub"->MemoryRoleDirectoryScreen(vm)
                    "settings-memory"->MemoryRulesScreen(vm)
                    "settings-info"->DataAndVersion({vm.back()})
                    "settings-updates"->UpdatesScreen({vm.back()})
                    "qizhi-steward"->QizhiStewardScreen(
                        vm,
                        onSettingsBounds={qizhiSettingsRect=it},
                        onPrimaryBounds={qizhiPrimaryRect=it},
                        onReadinessChanged={qizhiReadiness=it},
                        onPrimaryActionInvoked={if(spotlightStep==3&&!spotlightSeen)spotlightStep=4},
                    )
                    "qizhi-settings"->QizhiSettingsScreen(vm)
                    "qizhi-memory"->QizhiMemoryScreen(vm)
                    }
                }
            }}
            if(vm.ready) LocalUpdateNotice(vm,onOverlayChange={updateOverlay=it},onChecked={updateChecked=true})
            val spotlightVisible = spotlightStep != 0 && vm.ready && !vm.startupFailed && !updateOverlay && when (spotlightStep) {
                1, 2 -> vm.page == "home"
                3 -> vm.page == "qizhi-steward" && qizhiReadiness != null
                4 -> vm.page in setOf("models", "models-purposes")
                else -> false
            }
            if (spotlightVisible) {
                val readyAtStep3 = spotlightStep == 3 && qizhiReadiness == QizhiReadiness.READY
                val totalSteps = if (readyAtStep3) 3 else 4
                val targetRect = when (spotlightStep) {
                    1 -> tab2Rect
                    2 -> qizhiRowRect
                    3 -> if (readyAtStep3) qizhiSettingsRect else qizhiPrimaryRect
                    else -> modelAddRect
                }
                QizhiSpotlightOverlay(
                    step = spotlightStep,
                    targetRect = targetRect,
                    totalSteps = totalSteps,
                    readyAtStep3 = readyAtStep3,
                    onPrimary = {
                        when (spotlightStep) {
                            1 -> { spotlightStep = 2; spotlightRevealTick++; vm.tab = 2 }
                            2 -> { spotlightStep = 3; qizhiReadiness = null; vm.open("qizhi-steward") }
                            3 -> if (readyAtStep3) {
                                markSpotlightSeen()
                            } else {
                                spotlightStep = 4
                                modelAddRect = null
                                vm.open(if (qizhiReadiness == QizhiReadiness.NEEDS_PURPOSE) "models-purposes" else "models")
                            }
                            else -> {
                                modelSpotlightTriggerTick++
                                markSpotlightSeen()
                            }
                        }
                    },
                    onDone = { markSpotlightSeen() },
                    onSkip = { markSpotlightSeen() },
                )
            }
        }
    }
}
@Composable private fun AddRoleSheet(close:()->Unit,search:()->Unit,create:()->Unit,importCard:()->Unit) {
    val focus = remember { FocusRequester() }
    val density = LocalDensity.current
    val darkMenu = Paper.luminance() < .4f
    val popBg = if (darkMenu) MaterialTheme.colorScheme.surfaceContainer else Paper
    val iconTint = if (darkMenu) GreenText else Color(0xFF5C4D40)
    val marginPx = with(density) { 12.dp.roundToPx() }
    val gapPx = with(density) { 2.dp.roundToPx() }
    val padStartPx = with(density) { 10.dp.roundToPx() }
    val padEndPx = with(density) { 10.dp.roundToPx() }
    val padTopPx = with(density) { 2.dp.roundToPx() }
    val padBottomPx = with(density) { 12.dp.roundToPx() }
    val tipWidthPx = with(density) { 12.dp.toPx() }
    val tipHeightPx = with(density) { 6.dp.toPx() }
    val cornerPx = with(density) { 14.dp.toPx() }
    val tipRadiusPx = with(density) { 1.5.dp.toPx() }
    var tipCenterPx by remember { mutableFloatStateOf(Float.NaN) }
    var cardWidthPx by remember { mutableFloatStateOf(1f) }
    val reduceMotion = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val anim = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) anim.snapTo(1f)
        else anim.animateTo(1f, tween(160, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)))
    }
    val positionProvider = remember(marginPx, gapPx, padStartPx, padEndPx, padTopPx, padBottomPx, tipWidthPx, cornerPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val cardW = (popupContentSize.width - padStartPx - padEndPx).coerceAtLeast(1)
                val cardH = (popupContentSize.height - padTopPx - padBottomPx).coerceAtLeast(1)
                val desiredRight = anchorBounds.right.coerceAtMost(windowSize.width - marginPx)
                val maxLeft = (windowSize.width - marginPx - cardW).coerceAtLeast(marginPx)
                val cardX = (desiredRight - cardW).coerceIn(marginPx, maxLeft)
                val maxTop = (windowSize.height - marginPx - cardH).coerceAtLeast(marginPx)
                val cardY = (anchorBounds.bottom + gapPx).coerceIn(marginPx, maxTop)
                val minTip = cornerPx + tipWidthPx / 2f
                val maxTip = (cardW - cornerPx - tipWidthPx / 2f).coerceAtLeast(minTip)
                tipCenterPx = (anchorBounds.center.x - cardX).toFloat().coerceIn(minTip, maxTip)
                cardWidthPx = cardW.toFloat()
                return IntOffset(cardX - padStartPx, cardY - padTopPx)
            }
        }
    }
    val bubbleShape = remember(tipCenterPx, tipWidthPx, tipHeightPx, cornerPx, tipRadiusPx) {
        GenericShape { size, _ ->
            val w = size.width
            val h = size.height
            val t = tipHeightPx.coerceAtMost(h * 0.25f)
            val r = cornerPx.coerceAtMost(minOf(w / 2f, (h - t) / 2f))
            val halfW = tipWidthPx / 2f
            val minTip = r + halfW
            val maxTip = (w - r - halfW).coerceAtLeast(minTip)
            val cx = (if (tipCenterPx.isNaN()) (w - r - halfW) else tipCenterPx).coerceIn(minTip, maxTip)
            val tipRound = tipRadiusPx.coerceAtMost(halfW * 0.45f)
            moveTo(r, t)
            lineTo(cx - halfW, t)
            lineTo(cx - tipRound, tipRound)
            quadraticTo(cx, 0f, cx + tipRound, tipRound)
            lineTo(cx + halfW, t)
            lineTo(w - r, t)
            arcTo(Rect(w - 2f * r, t, w, t + 2f * r), -90f, 90f, false)
            lineTo(w, h - r)
            arcTo(Rect(w - 2f * r, h - 2f * r, w, h), 0f, 90f, false)
            lineTo(r, h)
            arcTo(Rect(0f, h - 2f * r, 2f * r, h), 90f, 90f, false)
            lineTo(0f, t + r)
            arcTo(Rect(0f, t, 2f * r, t + 2f * r), 180f, 90f, false)
            this.close()
        }
    }
    val tipFraction = (if (tipCenterPx.isNaN()) 0.85f else (tipCenterPx / cardWidthPx)).coerceIn(0.1f, 0.95f)
    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = close,
        properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
    ) {
        LaunchedEffect(focus) { focus.requestFocus() }
        Box(Modifier.padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 12.dp)) {
            Surface(
                shape = bubbleShape,
                color = popBg,
                shadowElevation = 8.dp,
                border = BorderStroke(.5.dp, Line),
                modifier = Modifier
                    .testTag("add-role-sheet")
                    .graphicsLayer {
                        val p = anim.value
                        val scale = 0.92f + 0.08f * p
                        scaleX = scale
                        scaleY = scale
                        alpha = p.coerceIn(0f, 1f)
                        transformOrigin = TransformOrigin(tipFraction, 0f)
                    }
                    .focusRequester(focus)
                    .focusable()
                    .onPreviewKeyEvent {
                        if (it.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) {
                            if (it.nativeKeyEvent.action == android.view.KeyEvent.ACTION_UP) close()
                            true
                        } else false
                    },
            ) {
                Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 160.dp, max = 280.dp).padding(top = 11.dp, bottom = 5.dp)) {
                    AddRolePopoverRow("search", "寻找角色", "add-role-search", iconTint, search)
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = .5.dp, color = Line.copy(alpha = .65f))
                    AddRolePopoverRow("edit", "创建角色", "add-role-create", iconTint, create)
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = .5.dp, color = Line.copy(alpha = .65f))
                    AddRolePopoverRow("import-file", "导入角色卡", "add-role-import", iconTint, importCard)
                }
            }
        }
    }
}

@Composable private fun AddRolePopoverRow(icon: String, label: String, tag: String, iconTint: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ControlIcon(icon, iconTint, 18.dp)
        Spacer(Modifier.width(11.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = Ink, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
    }
}

@Composable private fun Home(vm:AppState,onTabRect:(Int,Rect)->Unit={_,_->},onQizhiRowRect:(Rect)->Unit={},revealQizhiRowKey:Int=0){
    var menu by remember{mutableStateOf(false)}
    var removal by remember{mutableStateOf<BackupRepository.RoleDeletion?>(null)}
    var removing by remember{mutableStateOf(false)}
    var removalError by remember{mutableStateOf("")}
    val scope=rememberCoroutineScope()
    fun askDelete(friend:Friend){if(!removing){removing=true;removalError="";scope.launch{try{removal=vm.previewRoleDeletion(friend.id)}catch(_:Exception){removalError="角色资料读取失败，请重试。"}finally{removing=false}}}}
    removal?.let{plan->AlertDialog(
        onDismissRequest={if(!removing)removal=null},
        title={Text("删除「${plan.name}」？")},
        text={Text("将从聊天和通讯录同时移除这个角色，并永久删除其聊天、记忆（含历史与候选）、关系记录、提示词和已保存资源。进行中的回复和后台任务会停止。\n\n无法在应用内撤销，建议先导出备份。其他角色和全局模型配置保留。",Modifier.verticalScroll(rememberScrollState()))},
        confirmButton={SoftTextButton(onClick={if(!removing){removing=true;scope.launch{try{vm.deleteRole(plan,true);removal=null}catch(_:Exception){removal=null;removalError="角色删除未完成，请重新选择后重试。"}finally{removing=false}}}},enabled=!removing,modifier=Modifier.testTag("role-delete-confirm")){Text(if(removing)"正在删除…"else"删除角色",color=MaterialTheme.colorScheme.error)}},
        dismissButton={SoftTextButton(onClick={removal=null},enabled=!removing,modifier=Modifier.testTag("role-delete-cancel")){Text("取消")}}
    )}
    val labels=listOf("聊天","通讯录","设置","我的")
    val time=remember{SimpleDateFormat("HH:mm",Locale.getDefault())}
    Column(Modifier.fillMaxSize()){
        if(removalError.isNotEmpty())Text(removalError,Modifier.padding(UiSpace.page).testTag("role-delete-error"),color=MaterialTheme.colorScheme.error)
        if(vm.tab!=3) Row(Modifier.fillMaxWidth().heightIn(min=80.dp).background(Chrome).padding(start=24.dp,end=12.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){
            Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically){
                Text(labels[vm.tab].let{if(vm.tab==0)"恋叙" else it},Modifier.testTag("home-title"),style=BrandStyle)
                if(vm.tab==0){Spacer(Modifier.width(2.dp));CompanionBirds(Modifier.weight(1f,fill=false).widthIn(max=104.dp))}
            }
            if(vm.tab==1) {
                val shape=androidx.compose.foundation.shape.CircleShape
                Box(Modifier.heightIn(min=48.dp).clip(shape).clickable(role=Role.Button){vm.open("create")}
                    .testTag("contacts-create").semantics{contentDescription="创建新角色"},contentAlignment=Alignment.Center) {
                    Row(Modifier.background(SelectedBackground,shape).padding(horizontal=14.dp,vertical=8.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                        ControlIcon("plus",GreenText,16.dp)
                        Text("新建",style=MaterialTheme.typography.labelLarge,color=Ink)
                    }
                }
            }
            if(vm.tab==0)Box{
                val darkMenu=Paper.luminance()<.4f
                val iconTint=if(darkMenu) Ink else Color(0xFF4A3E33)
                SoftIconButton(onClick={menu=true},modifier=Modifier.size(UiSpace.action).testTag("add-menu").semantics{contentDescription="添加角色"}){
                    ControlIcon("plus",iconTint,20.dp)
                }
                val launchCardImport = rememberCardImportLauncher(vm) { removalError = it }
                if(menu) AddRoleSheet(
                    close={menu=false},
                    search={menu=false;vm.startSearch()},
                    create={menu=false;vm.open("create")},
                    importCard={menu=false;removalError="";launchCardImport()}
                )
            }
        }
        Box(Modifier.weight(1f).background(Paper)){SoftPage(vm.tab){tab->when(tab){
            0->LazyColumn(Modifier.fillMaxSize().testTag("chat-list")){
                item{SectionLabel("最近对话",Modifier.padding(horizontal=UiSpace.page,vertical=8.dp))}
                if(vm.friends.isEmpty())item{EmptyRoles("roles-empty-chat"){vm.open("create-guide")}}
                items(vm.friends,key={it.id}){friend->val message=vm.messages.lastOrNull{it.friendId==friend.id&&!it.deleted};FriendRow(friend,message?.searchText?:"开始聊天",message?.let{time.format(Date(it.created))}.orEmpty(),!removing,{askDelete(friend)},unread=vm.unreadCounts[friend.id] ?: 0,typing=vm.isReplying(friend.id)){vm.open("chat",friend.id)}}
            }
            1->LazyColumn(Modifier.fillMaxSize().background(Chrome).testTag("contacts-list"),
                contentPadding=PaddingValues(start=UiSpace.page,end=UiSpace.page,bottom=16.dp)){
                item{SectionLabel("全部角色 · ${vm.friends.size} 位",Modifier.padding(vertical=10.dp))}
                items(vm.friends.size,key={vm.friends[it].id}){index->
                    val friend=vm.friends[index]
                    val top=if(index==0)18.dp else 0.dp
                    val bottom=if(index==vm.friends.lastIndex)18.dp else 0.dp
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(top,top,bottom,bottom)).background(Paper)){
                        FriendRow(friend,friend.bio,"",!removing,{askDelete(friend)}){vm.open("detail",friend.id)}
                    }
                }
                if(vm.friends.isEmpty()) item { EmptyRoles("roles-empty-contacts"){ vm.open("create-guide") } }
            }
            2->SettingsDirectory(vm,onQizhiRowBounds=onQizhiRowRect,revealQizhiRowKey=revealQizhiRowKey)
            3->Profile(vm)
        }}}
        HorizontalDivider(color=Line,thickness=.5.dp)
        NavigationBar(containerColor=Chrome,tonalElevation=0.dp,windowInsets=WindowInsets(0,0,0,0)){labels.forEachIndexed{index,label->
            NavigationBarItem(selected=index==vm.tab,onClick={vm.tab=index},icon={
                Box {
                    NavigationIcon(index,index==vm.tab)
                    if (index == 0) UnreadBadge(vm.totalUnreadCount,true,Modifier.align(Alignment.TopEnd).offset(8.dp,(-4).dp).testTag("tab-unread-0"))
                }
            },label={Text(label,style=MaterialTheme.typography.labelMedium,maxLines=1)},modifier=Modifier.testTag("tab-$index").then(if(index==2)Modifier.onGloballyPositioned{coords->onTabRect(index,coords.boundsInRoot())}else Modifier),colors=NavigationBarItemDefaults.colors(selectedIconColor=GreenText,selectedTextColor=GreenText,indicatorColor=SelectedBackground,unselectedIconColor=Muted,unselectedTextColor=Muted))
        }}
    }
}
@Composable private fun UnreadBadge(count: Int, tab: Boolean, modifier: Modifier) {
    if (count <= 0) return
    val size = if (tab) 17.dp else 19.dp
    val shape = RoundedCornerShape(50)
    val color = if (Paper.luminance() < .5f) Color(0xFFD9695B) else Color(0xFFC85245)
    Box(modifier.heightIn(min=size).widthIn(min=size).background(color,shape)
        .border(1.5.dp,if(tab) Chrome else Paper,shape)
        .semantics { contentDescription = "${count}条未读消息" }
        .padding(horizontal=3.dp), contentAlignment=Alignment.Center) {
        Text(if(count >= 100) "99+" else count.toString(),color=Color(0xFFFFFDF9),
            fontSize=if(tab) 10.sp else 11.sp,lineHeight=if(tab) 12.sp else 14.sp,fontWeight=FontWeight.SemiBold)
    }
}

@Composable private fun EmptyRoles(tag:String,onCreate:()->Unit){
    Column(Modifier.fillMaxWidth().padding(horizontal=28.dp,vertical=40.dp).testTag(tag),verticalArrangement=Arrangement.spacedBy(14.dp)){
        Text("从认识一个人开始",style=MaterialTheme.typography.titleLarge)
        Text("创建属于你的角色，聊天、记忆和关系会在这里慢慢留下。",style=MaterialTheme.typography.bodyMedium,color=Muted)
        PrimaryAction("创建角色",onClick=onCreate)
    }
}
@Composable private fun FriendRow(friend:Friend,subtitle:String,meta:String,deleteEnabled:Boolean,onDelete:()->Unit,subtitleLines:Int=1,typing:Boolean=false,unread:Int=0,onClick:()->Unit){
    var actions by remember(friend.id){mutableStateOf(false)}
    val more = "${friend.name}的更多操作（Shift+F10）"
    val openMenu: (() -> Unit)? = if (deleteEnabled) ({ actions = true }) else null
    Row(Modifier.fillMaxWidth().testTag("friend-row-${friend.id}")
        .onPreviewKeyEvent { event ->
            val native = event.nativeKeyEvent
            val menuKey = native.keyCode == android.view.KeyEvent.KEYCODE_MENU ||
                (native.keyCode == android.view.KeyEvent.KEYCODE_F10 && native.isShiftPressed)
            if (menuKey && openMenu != null) {
                if (native.action == android.view.KeyEvent.ACTION_UP && !native.isCanceled) openMenu()
                true
            } else false
        }.combinedClickable(onLongClickLabel=more,onLongClick=openMenu,onClick=onClick)
        .padding(horizontal=UiSpace.page,vertical=16.dp),verticalAlignment=Alignment.CenterVertically){
        Box {
            Avatar(friend,52)
            UnreadBadge(unread,false,Modifier.align(Alignment.TopEnd).offset(5.dp,(-4).dp).testTag("unread-badge-${friend.id}"))
        }
        Spacer(Modifier.width(14.dp));Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)){
            Row(verticalAlignment=Alignment.CenterVertically){
                Box(Modifier.weight(1f)) {
                    if (typing) TypingLabel(Modifier.testTag("replying-label")) else Text(friend.name,style=MaterialTheme.typography.titleSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
                }
                if(meta.isNotEmpty())Text(meta,style=MaterialTheme.typography.labelSmall,color=Muted)
            }
            Text(subtitle,style=MaterialTheme.typography.bodyMedium,color=if(unread>0) Ink.copy(alpha=.88f) else Muted,maxLines=subtitleLines,overflow=TextOverflow.Ellipsis)
        }
        Box{
            // The zero-width anchor keeps the menu aligned to the end of this particular row.
            DropdownMenu(actions,{actions=false}){DropdownMenuItem(text={Text("删除角色",color=MaterialTheme.colorScheme.error)},onClick={actions=false;onDelete()},modifier=Modifier.testTag("role-delete-${friend.id}"))}
        }
    };HorizontalDivider(Modifier.padding(start=86.dp,end=UiSpace.page),color=Line,thickness=.5.dp)
}
@Composable private fun RoleDetailOverflowMenu(friendId:String,onExport:()->Unit){
    var menuOpen by remember(friendId){mutableStateOf(false)}
    Box{
        Box(
            Modifier.size(44.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .clickable(role=Role.Button){menuOpen=true}
                .testTag("role-detail-more"),
            contentAlignment=Alignment.Center,
        ){
            Text("···",style=MaterialTheme.typography.titleMedium,color=Ink,fontWeight=androidx.compose.ui.text.font.FontWeight.Bold)
        }
        DropdownMenu(expanded=menuOpen,onDismissRequest={menuOpen=false}){
            DropdownMenuItem(
                text={Text("导出角色卡",color=Ink)},
                onClick={menuOpen=false;onExport()},
                modifier=Modifier.testTag("role-card-export-open"),
            )
        }
    }
}

@Composable private fun RoleCompanionTiles(friend:Friend,vm:AppState){
    val dark=Paper.luminance()<.5f
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
        RoleCompanionTile(
            icon="heart",
            label="内心世界",
            bg=if(dark)Color(0xFF3A2926) else Color(0xFFF6E9E6),
            fg=if(dark)Color(0xFFE6A297) else Color(0xFFA9584C),
            tag="role-inner-world-open",
            modifier=Modifier.weight(1f),
        ){vm.open("role-relationship",friend.id)}
        RoleCompanionTile(
            icon="nodes",
            label="记忆星图",
            bg=if(dark)Color(0xFF383024) else Color(0xFFF6EFE1),
            fg=if(dark)Color(0xFFE0B982) else Color(0xFF946932),
            tag="role-memory-open",
            modifier=Modifier.weight(1f),
        ){vm.open("processing-role",friend.id)}
        RoleCompanionTile(
            icon="memory",
            label="纪念册",
            bg=if(dark)Color(0xFF322B37) else Color(0xFFF0EBF5),
            fg=if(dark)Color(0xFFCBB4DA) else Color(0xFF705882),
            tag="role-keepsake-open",
            modifier=Modifier.weight(1f),
        ){vm.open("role-keepsake",friend.id)}
    }
}

@Composable private fun RoleCompanionTile(
    icon:String,
    label:String,
    bg:Color,
    fg:Color,
    tag:String,
    modifier:Modifier=Modifier,
    onClick:()->Unit,
){
    val shape=RoundedCornerShape(18.dp)
    Column(
        modifier.clip(shape).background(Paper).border(.5.dp,Line,shape)
            .clickable(role=Role.Button,onClick=onClick)
            .testTag(tag)
            .padding(vertical=14.dp,horizontal=8.dp),
        horizontalAlignment=Alignment.CenterHorizontally,
        verticalArrangement=Arrangement.spacedBy(8.dp),
    ){
        Box(
            Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(bg),
            contentAlignment=Alignment.Center,
        ){
            ControlIcon(icon,fg,20.dp)
        }
        Text(
            label,
            style=MaterialTheme.typography.titleSmall,
            color=Ink,
            maxLines=1,
            overflow=TextOverflow.Ellipsis,
        )
    }
}

@Composable private fun Detail(vm:AppState){
    val friend=vm.friends.find{it.id==vm.activeId}?:return
    val breezeAccount=rememberBreezeAccount()
    Column(Modifier.fillMaxSize().background(Chrome)){
        Header("角色资料",{vm.back()},extra={
            RoleDetailOverflowMenu(friend.id){vm.open("card-export",friend.id)}
        })
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(UiSpace.page),verticalArrangement=Arrangement.spacedBy(20.dp)){
            var showAvatarPicker by rememberSaveable(friend.id) { mutableStateOf(false) }
            val hasAvatar=vm.roleAvatars[friend.id]!=null
            val context=androidx.compose.ui.platform.LocalContext.current
            val pickAvatar=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()){uri->
                if(uri==null)return@rememberLauncherForActivityResult
                val bytes=context.contentResolver.openInputStream(uri)?.use{it.readBytes()}
                if(bytes==null||bytes.isEmpty()){return@rememberLauncherForActivityResult}
                val mime=context.contentResolver.getType(uri)?:"image/jpeg"
                vm.setRoleAvatar(friend.id,mime,bytes)
            }
            if (showAvatarPicker) AvatarPickerSheet(
                hasAvatar = hasAvatar, onDismiss = { showAvatarPicker = false },
                onPreset = { vm.setRoleAvatar(friend.id, "image/webp", it) },
                onAlbum = { pickAvatar.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onReset = { vm.clearRoleAvatar(friend.id) }
            )
            val card=vm.roleCards[friend.id]?:RoleCard()
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper).border(.5.dp,Line,RoundedCornerShape(UiSpace.radius)).padding(18.dp),verticalArrangement=Arrangement.spacedBy(14.dp)){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)){
                    // 点头像本身就能换头像，旁边不再放绿色文字链接。
                    Box(Modifier.clickable(role=androidx.compose.ui.semantics.Role.Button,enabled=!vm.busy){showAvatarPicker=true}.testTag("role-avatar").semantics{contentDescription=if(hasAvatar)"更换头像"else"给她选张头像"}){Avatar(friend,60)}
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                        Text(friend.name,style=MaterialTheme.typography.titleLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
                        if(card.identity.isNotBlank())Text(card.identity,style=MaterialTheme.typography.bodySmall,color=Muted,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                    Box(Modifier.heightIn(min=40.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainer).clickable(role=androidx.compose.ui.semantics.Role.Button){vm.open("role-card",friend.id)}.testTag("role-card-edit").padding(horizontal=14.dp,vertical=8.dp),contentAlignment=Alignment.Center){
                        Text("编辑名片",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                    }
                }
                HorizontalDivider(color=Line,thickness=.5.dp)
                val bioText=if(card.summary.isNotBlank())card.summary else friend.bio
                var bioExpanded by rememberSaveable(friend.id,bioText) { mutableStateOf(false) }
                var bioOverflow by remember(friend.id,bioText) { mutableStateOf(false) }
                var bioCollapsedLines by remember(friend.id,bioText) { mutableStateOf(true) }
                var bioFullPx by remember(friend.id,bioText) { mutableIntStateOf(0) }
                var bioCollapsedPx by remember(friend.id,bioText) { mutableIntStateOf(0) }
                val reducedMotion=rememberReducedMotion()
                val density=androidx.compose.ui.platform.LocalDensity.current
                LaunchedEffect(bioExpanded,bioFullPx,bioCollapsedPx,reducedMotion){
                    if(bioExpanded || reducedMotion || (bioFullPx in 1..bioCollapsedPx)) bioCollapsedLines = !bioExpanded
                }
                @Composable fun bioBody(){
                    if(bioText.isBlank())return
                    val toggleable=bioExpanded||bioOverflow
                    val bioInteraction=remember{MutableInteractionSource()}
                    val toggleBio={
                        val next=!bioExpanded
                        if(next)bioCollapsedLines=false
                        bioExpanded=next
                    }
                    val chevronAngle by animateFloatAsState(
                        targetValue=if(bioExpanded)180f else 0f,
                        animationSpec=if(reducedMotion)androidx.compose.animation.core.snap() else tween(240,easing=CubicBezierEasing(.23f,1f,.32f,1f)),
                        label="简介展开箭头",
                    )
                    val targetPx=if(bioExpanded && bioFullPx>0)bioFullPx else bioCollapsedPx
                    val targetHeight=with(density){ targetPx.toDp() }
                    val animHeight by androidx.compose.animation.core.animateDpAsState(
                        targetValue=targetHeight,
                        animationSpec=if(reducedMotion)androidx.compose.animation.core.snap() else tween(240,easing=CubicBezierEasing(.23f,1f,.32f,1f)),
                        finishedListener={ if(!bioExpanded) bioCollapsedLines = true },
                        label="简介高度幕布",
                    )
                    val constrainBox=bioCollapsedPx>0 && (!bioCollapsedLines || bioExpanded)
                    Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
                        Box(
                            Modifier.fillMaxWidth()
                                .then(if(constrainBox)Modifier.height(animHeight) else Modifier)
                                .clipToBounds()
                                .testTag("role-bio-box")
                                .then(if(toggleable)Modifier.clickable(bioInteraction,indication=null,role=Role.Button,onClick=toggleBio) else Modifier),
                            contentAlignment=Alignment.TopStart,
                        ){
                            Text(
                                bioText,
                                Modifier.fillMaxWidth()
                                    .then(if(constrainBox)Modifier.wrapContentHeight(align=Alignment.Top,unbounded=true) else Modifier)
                                    .testTag("role-bio"),
                                style=MaterialTheme.typography.bodyLarge,
                                maxLines=if(bioCollapsedLines && !bioExpanded)3 else Int.MAX_VALUE,
                                overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                onTextLayout={ layout ->
                                    if(!bioExpanded && bioCollapsedLines){
                                        bioOverflow=layout.hasVisualOverflow
                                        bioCollapsedPx=layout.size.height
                                    } else {
                                        bioFullPx=layout.size.height
                                        if(layout.lineCount>3){
                                            bioOverflow=true
                                            bioCollapsedPx=kotlin.math.ceil(layout.getLineBottom(2)).toInt()
                                        } else {
                                            bioCollapsedPx=layout.size.height
                                        }
                                    }
                                },
                            )
                        }
                        if(toggleable){
                            Row(
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .clickable(role=Role.Button,onClick=toggleBio)
                                    .testTag("role-bio-expand")
                                    .padding(horizontal=2.dp,vertical=2.dp),
                                verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(4.dp),
                            ){
                                val chevronColor=Muted
                                Text(if(bioExpanded)"收起" else "展开全文",fontSize=13.sp,color=chevronColor,maxLines=1)
                                Canvas(Modifier.size(13.dp).graphicsLayer{rotationZ=chevronAngle}){
                                    val stroke=1.35.dp.toPx()
                                    val path=Path().apply{
                                        moveTo(size.width*.22f,size.height*.36f)
                                        lineTo(size.width*.50f,size.height*.66f)
                                        lineTo(size.width*.78f,size.height*.36f)
                                    }
                                    drawPath(path,chevronColor,style=Stroke(stroke,cap=StrokeCap.Round,join=StrokeJoin.Round))
                                }
                            }
                        }
                    }
                }
                if(card.isEmpty){
                    bioBody()
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal=14.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                        Text("还没整理名片，不发给 AI、只给自己看",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=Muted)
                        Box(Modifier.heightIn(min=40.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.primary).clickable(role=androidx.compose.ui.semantics.Role.Button){vm.open("role-card",friend.id)}.testTag("role-card-organize").padding(horizontal=14.dp,vertical=8.dp),contentAlignment=Alignment.Center){
                            Text("整理成名片",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onPrimary)
                        }
                    }
                }else{
                    bioBody()
                    if(card.tags.isNotEmpty())FlowRow(Modifier.fillMaxWidth().testTag("role-card-tags"),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                        card.tags.forEachIndexed{index,tag->
                            RoleCardTagPill(tag, card.resolvedTone(index))
                        }
                    }
                }
            }
            var contactSummary by remember(friend.id) { mutableStateOf(NextContactSummary.disabled()) }
            var worldBookBoundCount by remember(friend.id) { mutableIntStateOf(0) }
            var voiceEnabled by remember(friend.id) { mutableStateOf(false) }
            var imageGenSummary by remember(friend.id) { mutableStateOf("") }
            LaunchedEffect(vm, friend.id, vm.page, vm.processingRevision, vm.worldBookRevision) {
                val enabled = (vm.companion.contactPolicies()[friend.id] ?: "disabled") == "enabled"
                val queued = if (enabled) vm.queuedContacts(friend.id) else emptyList()
                val wake = if (enabled) vm.wakeDue(friend.id) else 0L
                contactSummary = NextContactSummary.from(enabled, queued, wake, AppServices.companionClock(), ZoneId.systemDefault())
                worldBookBoundCount = vm.worldBooks.linkIds(friend.id).size
                voiceEnabled = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { breezeAccount.enabled(friend.id) }
                imageGenSummary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val b = vm.imageGenAccount.roleBinding(friend.id)
                    val parts = buildList {
                        if (b.enabled) add("已开启")
                        if (b.refImageIds.isNotEmpty()) add("${b.refImageIds.size} 张参考图")
                    }
                    parts.joinToString(" · ")
                }
            }
            RoleCompanionTiles(friend, vm)
            DirectoryGroup {
                DirectoryRow("edit","角色设定",tag="role-prompts-open",chevron=true){vm.open("role-prompts",friend.id)}
                DirectoryDivider()
                DirectoryRow("book","世界书",tag="role-worldbooks-open",value=if(worldBookBoundCount>0)"$worldBookBoundCount 本" else "",chevron=true){vm.open("role-worldbooks",friend.id)}
                DirectoryDivider()
                DirectoryRow("voice","语音",tag="role-voice-open",value=if(voiceEnabled)"已开启" else "",chevron=true){vm.open("role-voice",friend.id)}
                DirectoryDivider()
                DirectoryRow("design","画图",tag="role-image-gen-open",value=imageGenSummary,chevron=true){vm.open("role-image-gen",friend.id)}
                DirectoryDivider()
                DirectoryRow("bell","主动联系",tag="role-companion-open",
                    value=contactSummary.detailValue,
                    valueColor=if(contactSummary.enabled)ContactAccent else Muted,
                    valueTabular=contactSummary.hasSchedule,
                    chevron=true){vm.open("role-companion",friend.id)}
            }
            RolePluginSlotsSection(vm,friend)
            PrimaryAction("发消息",modifier=Modifier.fillMaxWidth()){vm.open("chat",friend.id)}
        }
    }
}
@Composable private fun Create(vm:AppState){
    var name by rememberSaveable{mutableStateOf("")};var bio by rememberSaveable{mutableStateOf("")};var prompt by rememberSaveable{mutableStateOf("")};var expression by rememberSaveable{mutableStateOf("")};var opening by rememberSaveable{mutableStateOf("")}
    val creationId=rememberSaveable{java.util.UUID.randomUUID().toString()}
    val saved=vm.savedCreationId==creationId
    fun leave(){if(!vm.busy&&vm.savedCreationId!=creationId)vm.back()}
    BackHandler{leave()}
    Column(Modifier.fillMaxSize().background(Chrome)){
        AppTopBar("创建角色",{leave()},enabled=!vm.busy&&!saved)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(UiSpace.page),verticalArrangement=Arrangement.spacedBy(UiSpace.group)){
            Row(Modifier.fillMaxWidth().testTag("creation-preview").background(Paper,backupPanel).padding(18.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)){
                val title=name.trim()
                Box(Modifier.size(54.dp).background(SelectedBackground,androidx.compose.foundation.shape.CircleShape),contentAlignment=Alignment.Center){
                    Text(if(title.isEmpty())"她" else String(Character.toChars(title.codePointBefore(title.length))),style=MaterialTheme.typography.headlineSmall,color=GreenText)
                }
                Column{
                    Text(title.ifEmpty{"她的名字"},fontFamily=androidx.compose.ui.text.font.FontFamily.Serif,style=MaterialTheme.typography.headlineSmall)
                    Text(bio.ifBlank{"写下她的故事"},maxLines=2,overflow=TextOverflow.Ellipsis,color=Muted,style=MaterialTheme.typography.bodySmall)
                }
            }
            SheetPanel {
                AppField(name,{name=creationText(it,30)},"她的名字（必填）","friend-name",singleLine=true,enabled=!vm.busy&&!saved)
                AppField(bio,{bio=creationText(it,8000)},"角色设定（必填）","friend-bio",minLines=3,enabled=!vm.busy&&!saved)
            }
            CreationSection("说话方式",expression){AppField(expression,{expression=creationText(it,8000)},"说话方式（可选）","friend-expression",minLines=2,enabled=!vm.busy&&!saved)}
            CreationSection("初见开场白",opening){AppField(opening,{opening=creationText(it,8000)},"开场白（可选）","friend-opening",minLines=2,enabled=!vm.busy&&!saved)}
            CreationSection("自定义提示词",prompt){AppField(prompt,{prompt=creationText(it,4000)},"自定义提示词（可选）","friend-prompt",minLines=3,enabled=!vm.busy&&!saved)}
            PrimaryAction(if(saved)"打开已创建的角色"else"创建角色",enabled=!vm.busy,modifier=Modifier.align(Alignment.End).testTag("create-friend")){vm.createCompanion(name,bio,expression,opening,prompt,creationId=creationId)}
        }
    }
}

@Composable private fun CreationSection(title:String,summary:String,field:@Composable ()->Unit){
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(Paper,backupPanel)){
        Row(Modifier.fillMaxWidth().heightIn(min=56.dp).clickable{expanded=!expanded}.padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
            Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
            // 未展开时把当前值放在行尾，和批准稿的「随意自然 / 选填」同一位置。
            Text(summary.lineSequence().firstOrNull().orEmpty().ifBlank{"选填"},
                Modifier.widthIn(max=140.dp).padding(end=8.dp),maxLines=1,overflow=TextOverflow.Ellipsis,color=Muted,style=MaterialTheme.typography.bodyMedium)
            ControlIcon(if(expanded)"up" else "chevron",Muted,18.dp)
        }
        androidx.compose.animation.AnimatedVisibility(expanded){Box(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp)){field()}}
    }
}

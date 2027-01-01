package app.lianxu.independent

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

@Composable internal fun Profile(vm: AppState) {
    val avatarPicker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri!=null) vm.setUserAvatar(uri)
    }
    var showAvatarPicker by rememberSaveable { mutableStateOf(false) }
    val pickAvatar = { showAvatarPicker = true }
    if (showAvatarPicker) AvatarPickerSheet(
        hasAvatar = vm.userAvatar != null, onDismiss = { showAvatarPicker = false },
        onPreset = vm::setUserAvatarBytes,
        onAlbum = { avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onReset = vm::clearUserAvatar
    )
    val window = androidx.compose.ui.platform.LocalWindowInfo.current
    val compact = with(androidx.compose.ui.platform.LocalDensity.current) { window.containerSize.height.toDp() < 780.dp }
    var name by rememberSaveable { mutableStateOf(vm.persona.name) }
    var address by rememberSaveable { mutableStateOf(vm.persona.address) }
    var intro by rememberSaveable { mutableStateOf(vm.persona.introduction) }
    var birthday by rememberSaveable { mutableStateOf(vm.persona.birthday) }
    var showBirthdayDialog by rememberSaveable { mutableStateOf(false) }
    var savedPulse by remember { mutableIntStateOf(0) }
    var showSaved by remember { mutableStateOf(false) }
    var initialized by remember { mutableStateOf(false) }
    var dirty by remember { mutableStateOf(false) }
    var editGen by remember { mutableLongStateOf(0L) }
    var lastDispatched by remember { mutableStateOf(vm.persona) }
    LaunchedEffect(vm.persona) {
        if (!dirty && editGen == 0L) {
            name = vm.persona.name; address = vm.persona.address; intro = vm.persona.introduction; birthday = vm.persona.birthday
            lastDispatched = vm.persona
        }
        initialized = true
    }
    val currentDraft by rememberUpdatedState(UserPersona(name, address, intro, birthday))
    fun markEdited() {
        dirty = true
        editGen = vm.nextPersonaDraftGeneration()
    }
    fun flushIfDirty() {
        val candidate = currentDraft
        if (dirty && candidate.valid()) {
            val gen = editGen
            lastDispatched = candidate
            dirty = false
            vm.savePersonaQuiet(candidate, gen)
        }
    }
    LaunchedEffect(name, address, intro, birthday, editGen) {
        if (!initialized || editGen == 0L) return@LaunchedEffect
        val candidate = UserPersona(name, address, intro, birthday)
        if (!dirty && candidate == lastDispatched) return@LaunchedEffect
        kotlinx.coroutines.delay(450)
        if (candidate.valid()) {
            val gen = editGen
            lastDispatched = candidate
            dirty = false
            vm.savePersonaQuiet(candidate, gen) { savedPulse++ }
        }
    }
    if (showBirthdayDialog) {
        BirthdayPickerDialog(
            initial = birthday,
            onDismiss = { showBirthdayDialog = false },
            onConfirm = { next ->
                showBirthdayDialog = false
                if (next != birthday) { birthday = next; markEdited() }
            },
        )
    }
    LaunchedEffect(savedPulse) {
        if (savedPulse > 0) {
            showSaved = true
            kotlinx.coroutines.delay(1200)
            showSaved = false
        }
    }
    DisposableEffect(Unit) {
        onDispose { flushIfDirty() }
    }
    Column(Modifier.fillMaxSize().background(Chrome)) {
        Row(Modifier.fillMaxWidth().heightIn(min=64.dp).padding(start=24.dp,end=20.dp),verticalAlignment=Alignment.CenterVertically) {
            Text("我的",Modifier.weight(1f).testTag("home-title"),style=BrandStyle)
            androidx.compose.animation.AnimatedVisibility(
                visible = showSaved,
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(160)),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(240)),
            ) {
                Text("已保存", Modifier.testTag("profile-autosaved"), style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        }
        ProfileBody(
            vm, compact, name, address, birthday, intro,
            { val next = it.replace(Regex("[\\r\\n]+"), "").take(80); if (next != name) { name = next; markEdited() } },
            { val next = it.replace(Regex("[\\r\\n]+"), "").take(80); if (next != address) { address = next; markEdited() } },
            { showBirthdayDialog = true },
            { val next = it.take(4000); if (next != intro) { intro = next; markEdited() } },
            pickAvatar,
        )
    }
}

@Composable private fun ProfileBody(vm:AppState,compact:Boolean,name:String,address:String,birthday:String,intro:String,
    changeName:(String)->Unit,changeAddress:(String)->Unit,openBirthday:()->Unit,changeIntro:(String)->Unit,pickAvatar:()->Unit) {
    Column(Modifier.fillMaxSize().background(Chrome).verticalScroll(rememberScrollState())
        .padding(horizontal=26.dp, vertical=12.dp)) {
        // 批准稿把头像居中、相机标记压在右下角，输入内容和头像分开。
        Box(Modifier.fillMaxWidth().padding(top=8.dp), contentAlignment=Alignment.Center) {
            Box {
                SelfAvatar(vm.userAvatar,88,"profile-avatar",Modifier.clip(RoundedCornerShape(30.dp))
                    .border(.8.dp,Line,RoundedCornerShape(30.dp)).clickable(enabled=!vm.busy,
                    role=Role.Button,onClickLabel="选择本人头像",onClick=pickAvatar))
                Box(Modifier.align(Alignment.BottomEnd).size(26.dp).background(Paper,CircleShape)
                    .border(1.dp,Line,CircleShape),contentAlignment=Alignment.Center) {
                    ControlIcon("photo-camera",GreenText,15.dp)
                }
            }
        }
        Spacer(Modifier.height(if(compact) 14.dp else 20.dp))
        Text("聊天中的你",Modifier.padding(start=4.dp,bottom=8.dp),style=MaterialTheme.typography.labelLarge,color=Muted)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)
            .border(.5.dp,Line,RoundedCornerShape(UiSpace.radius)).padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(16.dp)) {
            ProfileInput("我的名字","","nickname",name,changeName,compact)
            ProfileInput("希望被怎样称呼","","persona-address",address,changeAddress,compact)
            BirthdayFieldRow(value = birthday, fieldTag = "persona-birthday", ageTag = "persona-birthday-age", onClick = openBirthday)
            ProfileInput("自我介绍","写一点关于你的事，让角色更了解你。","persona-introduction",intro,
                changeIntro, compact, multiline=true)
        }
        Spacer(Modifier.height(18.dp))
        Surface(shape=RoundedCornerShape(20.dp),color=Paper) {
            DirectoryRow("memory","纪念册",tag="profile-keepsake",value="${vm.friends.size} 位角色",chevron=true){vm.open("keepsake")}
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 标签在上、带边框的输入框，和设置与模型页同一套表单语言。 */
@Composable private fun ProfileInput(label:String,hint:String,tag:String,value:String,
    change:(String)->Unit,compact:Boolean,multiline:Boolean=false) {
    val style=MaterialTheme.typography.bodyMedium.copy(color=Ink)
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(label,style=MaterialTheme.typography.labelLarge,color=Ink)
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).border(.5.dp,Line,RoundedCornerShape(14.dp))
            .background(Paper).padding(horizontal=14.dp,vertical=12.dp)) {
            BasicTextField(value,change,modifier=Modifier.fillMaxWidth().testTag(tag).semantics{contentDescription=label},
                textStyle=style,singleLine=!multiline,minLines=if(multiline && compact)3 else if(multiline)4 else 1,
                maxLines=if(multiline)8 else 1,cursorBrush=SolidColor(GreenText),
                keyboardOptions=KeyboardOptions(imeAction=if(multiline)ImeAction.Default else ImeAction.Next),
                decorationBox={inner->Box(Modifier.fillMaxWidth().heightIn(min=if(multiline)64.dp else 24.dp),
                    contentAlignment=Alignment.TopStart){
                    if(value.isEmpty() && hint.isNotEmpty()) Text(hint,style=style,color=Muted)
                    inner()
                }})
        }
        if(multiline) Text("${value.length} / 4000",Modifier.align(Alignment.End),style=MaterialTheme.typography.labelSmall,color=Muted)
    }
}

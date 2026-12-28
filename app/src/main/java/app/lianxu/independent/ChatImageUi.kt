package app.lianxu.independent

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable internal fun ChatPicture(bytes:ByteArray,modifier:Modifier=Modifier,description:String="图片",contentScale:ContentScale=ContentScale.Fit)=ChatSourcePicture(remember(bytes){ImageSource(bytes)},modifier,description,contentScale)
@Composable internal fun ChatSourcePicture(source:ImageSource,modifier:Modifier=Modifier,description:String="图片",contentScale:ContentScale=ContentScale.Fit,video:Boolean=false){
    val bitmap by produceState<android.graphics.Bitmap?>(null,source,video){value=withContext(Dispatchers.IO){runCatching{if(video)ChatVideos.thumbnail(source)else ImagePixels.preview(source,512)}.getOrNull()}}
    if(video)Box(modifier,contentAlignment=Alignment.Center){
        if(bitmap!=null)Image(bitmap!!.asImageBitmap(),description,Modifier.fillMaxSize(),contentScale=contentScale)
        else Text("视频",style=MaterialTheme.typography.labelSmall,color=Muted)
    }else bitmap?.let{Image(it.asImageBitmap(),description,modifier,contentScale=contentScale)}
}

private fun formatPendingSize(bytes:Long):String=when{
    bytes>=1_000_000L->String.format(java.util.Locale.ROOT,"%.1f MB",bytes/1_000_000.0)
    bytes>=1_000L->"${bytes/1_000L} KB"
    else->"$bytes B"
}

@Composable internal fun PendingPicture(image:PendingChatImage,expanded:Boolean,onExpand:()->Unit,onView:()->Unit,onRemove:()->Unit,sendOriginal:Boolean=false,onToggleOriginal:()->Unit={}){
    val video=VideoPolicy.isVideo(image.mime);val kind=if(video)"视频"else"图片"
    val size by animateDpAsState(if(expanded)88.dp else 34.dp,tween(if(expanded)350 else 300,easing=CubicBezierEasing(.0f,.0f,.2f,1f)),label="pending-picture-size")
    val bytes=image.source.size
    val tooLarge=bytes>ImagePolicy.ORIGINAL_LIMIT.toLong()
    val selected=sendOriginal&&!tooLarge
    val dark=Paper.luminance()<0.5f
    val amber=Color(if(dark)0xFFE2B17A else 0xFF8E5B28)
    val outer=Modifier.fillMaxWidth().padding(start=56.dp,top=8.dp,bottom=4.dp).testTag(if(expanded)"pending-picture-expanded"else"pending-picture-collapsed")
    val thumb=@Composable{
        Box(Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp)){
            ChatSourcePicture(image.source,Modifier.size(size).clip(RoundedCornerShape(8.dp)).border(1.dp,Paper,RoundedCornerShape(8.dp)).clickable(role=Role.Button){if(expanded)onView()else onExpand()}.testTag("pending-picture"),"待发送$kind，点击${if(expanded)"放大"else"展开"}",ContentScale.Crop,video)
            if(expanded)SoftIconButton(onClick=onRemove,modifier=Modifier.align(Alignment.TopEnd).offset(16.dp,(-16).dp).size(48.dp).testTag("remove-picture").semantics{contentDescription="移除待发送图片"}){
                Box(Modifier.size(22.dp).clip(RoundedCornerShape(50)).background(Ink),contentAlignment=Alignment.Center){Text("×",color=Paper,style=MaterialTheme.typography.labelLarge)}
            }
        }
    }
    if(expanded&&!video){
        Row(outer,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
            thumb()
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)){
                val shape=RoundedCornerShape(50)
                Row(Modifier.clip(shape).background(if(selected)SentBubble else Color.Transparent).border(1.dp,if(selected)GreenText else Line,shape)
                    .clickable(enabled=!tooLarge,role=Role.Checkbox,onClick=onToggleOriginal)
                    .testTag("pending-image-original-toggle").padding(horizontal=10.dp,vertical=6.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    Box(Modifier.size(16.dp).border(1.5.dp,if(selected)GreenText else Muted,androidx.compose.foundation.shape.CircleShape).background(if(selected)GreenText else Color.Transparent,androidx.compose.foundation.shape.CircleShape),contentAlignment=Alignment.Center){
                        if(selected)Text("✓",color=Paper,fontSize=10.sp,lineHeight=10.sp)
                    }
                    Text(if(tooLarge)"原图超 20 MB 不可直发" else "发原图（${formatPendingSize(bytes)}）",color=if(tooLarge)Muted else if(selected)GreenText else Ink,style=MaterialTheme.typography.labelMedium)
                }
                Text(
                    when{
                        tooLarge->"将自动高清轻压缩发送，本机完整保留原图"
                        selected->"本次将发送原字节（含原图信息），上传较慢且较耗流量"
                        else->"默认高清轻压缩发送（约 1–2 MB），本机留原图"
                    },
                    color=if(selected)amber else Muted,style=MaterialTheme.typography.bodySmall.copy(fontSize=11.5.sp,lineHeight=15.sp)
                )
            }
        }
    } else if(expanded){
        Column(outer){thumb()}
    } else {
        Row(outer,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
            thumb()
            if(!video)Text(when{tooLarge->"高清压缩";selected->"原图";else->"高清压缩"},color=if(selected)amber else Muted,style=MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable internal fun PendingImageStrip(
    images: List<PendingChatImage>,
    onRemove: (Int) -> Unit,
    onView: (PendingChatImage) -> Unit,
    onAdd: () -> Unit,
) {
    if (images.isEmpty()) return
    val hasVideo = images.any { VideoPolicy.isVideo(it.mime) }
    val canAdd = !hasVideo && images.size < ChatPhotoDrawerRules.MAX_IMAGES
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(start = 54.dp, end = 12.dp, top = 6.dp, bottom = 4.dp)
            .testTag("pending-image-strip"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        images.forEachIndexed { index, image ->
            PendingStripItem(image, index, onRemove, onView)
        }
        if (canAdd) PendingStripAdd(onAdd)
    }
}

@Composable private fun PendingStripItem(
    image: PendingChatImage,
    index: Int,
    onRemove: (Int) -> Unit,
    onView: (PendingChatImage) -> Unit,
) {
    val video = VideoPolicy.isVideo(image.mime)
    val size = ChatPhotoDrawerRules.formatSize(image.source.size)
    Box(Modifier.size(64.dp)) {
        Box(
            Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp))
                .background(Line.copy(alpha = .25f))
                .clickable(role = Role.Button) { onView(image) }
                .testTag("pending-image-$index"),
        ) {
            ChatSourcePicture(image.source, Modifier.fillMaxSize(), if (video) "待发送视频" else "待发送图片", ContentScale.Crop, video)
        }
        Box(
            Modifier.align(Alignment.BottomStart).padding(4.dp).clip(RoundedCornerShape(4.dp))
                .background(Color.Black.copy(alpha = .58f)).padding(horizontal = 4.dp, vertical = 1.dp),
        ) {
            Text(size, color = Color.White, fontSize = 9.sp, lineHeight = 10.sp, maxLines = 1)
        }
        Box(
            Modifier.align(Alignment.TopEnd).size(24.dp).clip(CircleShape)
                .clickable(role = Role.Button) { onRemove(index) }
                .testTag("pending-image-remove-$index"),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(17.dp).clip(CircleShape).background(Color.Black.copy(alpha = .58f)), contentAlignment = Alignment.Center) {
                Text("×", color = Color.White, fontSize = 12.sp, lineHeight = 12.sp)
            }
        }
    }
}

@Composable private fun PendingStripAdd(onAdd: () -> Unit) {
    val line = Muted.copy(alpha = .55f)
    Box(
        Modifier.size(64.dp).clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onAdd)
            .testTag("pending-image-add"),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawRoundRect(
                color = line,
                cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                style = Stroke(1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 6f))),
            )
        }
        Text("＋", color = Muted, fontSize = 22.sp, lineHeight = 24.sp)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable internal fun MessagePicture(vm:AppState,ref:ChatImageRef,onControl:(()->Unit)?=null,onView:(ImageSource)->Unit){
    val video=VideoPolicy.isVideo(ref.mime);val kind=if(video)"视频"else"图片"
    val loaded by produceState<Result<android.graphics.Bitmap>?>(null,ref){value=runCatching{vm.processing.read{db->synchronized(ImagePixels.thumbnailGate){if(video)ChatVideos.cachedThumbnail(db.path,ref){ChatVideos.thumbnail(ChatImages.source(db,ref))}else ImagePixels.preview(ChatImages.source(db,ref),512)}}}}
    val bitmap=loaded?.getOrNull();val scope=rememberCoroutineScope();var opening by remember(ref){mutableStateOf(false)};var failed by remember(ref){mutableStateOf(false)}
    // Size the placeholder from stored metadata, before IO. Avoid aspectRatio's unconstrained
    // fallback when a fixed width and a tall bitmap cannot both satisfy the parent's height.
    BoxWithConstraints(Modifier.widthIn(max=180.dp)){
        val sourceRatio=ref.width.coerceAtLeast(1).toFloat()/ref.height.coerceAtLeast(1)
        val ratio=sourceRatio.coerceIn(2f/3f,3f);val edge=minOf(maxWidth,180.dp)
        Box(Modifier.size(edge*minOf(1f,ratio),edge/maxOf(1f,ratio)).clip(RoundedCornerShape(12.dp)).testTag("message-image-frame-${ref.messageId}"),contentAlignment=Alignment.Center){
            if(bitmap!=null)Image(bitmap.asImageBitmap(),"消息$kind，点击${if(video)"播放"else"放大"}，长按打开更多操作",Modifier.fillMaxSize().bubbleActions(LocalBubbleMessage.current?.text.orEmpty(),if(video)"video" else "image",fallback=onControl,click={if(!opening){opening=true;scope.launch{try{val result=runCatching{vm.processing.read{db->ChatImages.source(db,ref)}};result.onSuccess(onView).onFailure{failed=true}}finally{opening=false}}}}).testTag("message-image-${ref.messageId}"),contentScale=if(sourceRatio==ratio)ContentScale.Fit else ContentScale.Crop,alignment=Alignment.TopStart)
            else Text(if(loaded==null)"正在读取$kind…"else"${kind}暂时无法读取",Modifier.testTag(if(loaded==null)"message-image-loading-${ref.messageId}"else"message-image-failed-${ref.messageId}"),style=MaterialTheme.typography.bodySmall,color=Muted,maxLines=3,overflow=TextOverflow.Ellipsis)
            if(failed)Text("原图暂时无法读取，保存文件仍保留",Modifier.align(Alignment.BottomCenter),style=MaterialTheme.typography.bodySmall,color=Muted,maxLines=3,overflow=TextOverflow.Ellipsis)
        }
    }
}

@Composable internal fun ChatPictureViewer(bytes:ByteArray,onClose:()->Unit)=ChatSourceViewer(remember(bytes){ImageSource(bytes)},onClose=onClose)
@Composable internal fun ChatSourceViewer(source:ImageSource,onSave:(((String)->Unit)->Unit)?=null,onClose:()->Unit){
    var scale by remember(source){mutableFloatStateOf(1f)};var x by remember(source){mutableFloatStateOf(0f)};var y by remember(source){mutableFloatStateOf(0f)}
    var viewport by remember{mutableStateOf(IntSize.Zero)}
    var toast by remember(source){mutableStateOf<Pair<Long,String>?>(null)}
    val scope=rememberCoroutineScope()
    var zoomJob by remember(source){mutableStateOf<Job?>(null)}
    LaunchedEffect(toast){if(toast!=null){delay(1500);toast=null}}
    val info=remember(source){ChatImages.inspect(source)}
    val fit=if(viewport.width>0&&viewport.height>0)minOf(viewport.width.toFloat()/info.displayWidth,viewport.height.toFloat()/info.displayHeight)else 1f
    val factor=fit*scale
    val left=(viewport.width-info.displayWidth*factor)/2+x;val top=(viewport.height-info.displayHeight*factor)/2+y
    val visible=RectF((-left/factor).coerceIn(0f,info.displayWidth.toFloat()),(-top/factor).coerceIn(0f,info.displayHeight.toFloat()),((viewport.width-left)/factor).coerceIn(0f,info.displayWidth.toFloat()),((viewport.height-top)/factor).coerceIn(0f,info.displayHeight.toFloat()))
    val preview by produceState<android.graphics.Bitmap?>(null,source){value=withContext(Dispatchers.IO){runCatching{ImagePixels.preview(source,1024)}.getOrNull()}}
    val region by produceState<Result<ImagePixels.ViewRegion>?>(null,source,viewport,scale,x,y){
        if(viewport.width>0&&visible.width()>0&&visible.height()>0){delay(100);val next=withContext(Dispatchers.IO){runCatching{ImagePixels.viewRegion(source,info,visible)}};ensureActive();value=next}
    }
    fun clampOffset(nextScale:Float,rawX:Float,rawY:Float):Pair<Float,Float>{
        val maxX=maxOf(0f,(info.displayWidth*fit*nextScale-viewport.width)/2f)
        val maxY=maxOf(0f,(info.displayHeight*fit*nextScale-viewport.height)/2f)
        return rawX.coerceIn(-maxX,maxX) to rawY.coerceIn(-maxY,maxY)
    }
    Dialog(onDismissRequest=onClose,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
        Surface(Modifier.fillMaxSize().testTag("image-viewer"),color=Color.Black){
            Box(Modifier.fillMaxSize().clipToBounds()){
                Canvas(Modifier.fillMaxSize().onSizeChanged{viewport=it}
                    .semantics{contentDescription="图片，轻点关闭，双击或双指缩放和拖动"}
                    .pointerInput(source,viewport){
                        detectTapGestures(
                            onTap={onClose()},
                            onDoubleTap={tap->
                                zoomJob?.cancel()
                                val startScale=scale;val startX=x;val startY=y
                                val targetScale=if(startScale>1.05f)1f else 2.2f.coerceIn(1f,maxOf(5f,1f/fit))
                                val (targetX,targetY)=if(targetScale<=1.01f)0f to 0f else {
                                    val change=targetScale/startScale
                                    clampOffset(targetScale,(startX-(tap.x-size.width/2f))*change+(tap.x-size.width/2f),(startY-(tap.y-size.height/2f))*change+(tap.y-size.height/2f))
                                }
                                zoomJob=scope.launch{
                                    val anim=Animatable(0f)
                                    anim.animateTo(1f,tween(210)){
                                        val t=value
                                        scale=startScale+(targetScale-startScale)*t
                                        x=startX+(targetX-startX)*t
                                        y=startY+(targetY-startY)*t
                                    }
                                }
                            },
                        )
                    }
                    .pointerInput(source,viewport){
                        detectTransformGestures{centroid,pan,zoom,_->
                            if(zoom!=1f||scale>1.01f){
                                zoomJob?.cancel()
                                val next=(scale*zoom).coerceIn(1f,maxOf(5f,1f/fit));val change=next/scale
                                val rawX=(x-(centroid.x-size.width/2f))*change+(centroid.x-size.width/2f)+pan.x
                                val rawY=(y-(centroid.y-size.height/2f))*change+(centroid.y-size.height/2f)+pan.y
                                val (cx,cy)=clampOffset(next,rawX,rawY)
                                scale=next;x=cx;y=cy
                            }
                        }
                    }){
                    fun paint(bitmap:android.graphics.Bitmap,r:RectF){drawImage(bitmap.asImageBitmap(),dstOffset=IntOffset((left+r.left*factor).roundToInt(),(top+r.top*factor).roundToInt()),dstSize=IntSize(maxOf(1,(r.width()*factor).roundToInt()),maxOf(1,(r.height()*factor).roundToInt())))}
                    preview?.let{paint(it,RectF(0f,0f,info.displayWidth.toFloat(),info.displayHeight.toFloat()))}
                    region?.getOrNull()?.let{paint(it.bitmap,it.display)}
                }
                if(region?.isFailure==true)Text("此原图区域无法读取，原文件仍保留",modifier=Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp),style=MaterialTheme.typography.bodySmall,color=Color.White.copy(alpha=0.82f))
                toast?.let{(_,msg)->
                    Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom=72.dp).clip(RoundedCornerShape(999.dp)).background(Color(0xCC1C1C1E)).padding(horizontal=16.dp,vertical=8.dp).testTag("image-viewer-toast")){
                        Text(msg,color=Color.White,style=MaterialTheme.typography.bodySmall)
                    }
                }
                if(onSave!=null){
                    Box(
                        Modifier.align(Alignment.BottomEnd)
                            .navigationBarsPadding()
                            .padding(18.dp)
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(Color(0x88141416))
                            .border(0.8.dp,Color.White.copy(alpha=0.18f),CircleShape)
                            .clickable(role=Role.Button){onSave{msg->toast=System.nanoTime() to msg}}
                            .semantics{contentDescription="保存到相册"}
                            .testTag("image-viewer-save"),
                        contentAlignment=Alignment.Center,
                    ){
                        Canvas(Modifier.size(18.dp)){
                            val stroke=1.8.dp.toPx();val w=Color.White
                            drawLine(w,Offset(size.width/2f,size.height*0.14f),Offset(size.width/2f,size.height*0.68f),stroke,StrokeCap.Round)
                            drawLine(w,Offset(size.width*0.25f,size.height*0.48f),Offset(size.width/2f,size.height*0.72f),stroke,StrokeCap.Round)
                            drawLine(w,Offset(size.width*0.75f,size.height*0.48f),Offset(size.width/2f,size.height*0.72f),stroke,StrokeCap.Round)
                            drawLine(w,Offset(size.width*0.2f,size.height*0.88f),Offset(size.width*0.8f,size.height*0.88f),stroke,StrokeCap.Round)
                        }
                    }
                }
            }
        }
    }
}

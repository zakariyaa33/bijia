package cn.bijia.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.ViewModelProvider
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity:ComponentActivity() {
    private val agent by viewModels<Agent> { ViewModelProvider.AndroidViewModelFactory(application) }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        display(agent)
    }

    override fun onResume() {
        super.onResume()
        agent.refreshDisplayStatus()
    }

    internal fun display(session:Agent) {
        setContent {
            val dark=isSystemInDarkTheme()
            SideEffect {
                WindowCompat.getInsetsController(window,window.decorView).apply {
                    isAppearanceLightStatusBars=!dark
                    isAppearanceLightNavigationBars=!dark
                }
            }
            val colors=if(dark) darkColorScheme(
                primary=Color(0xFFAFBCFF), onPrimary=Color(0xFF191E60),
                secondaryContainer=Color(0xFF313962), onSecondaryContainer=Color(0xFFD8DFFF),
                background=Color(0xFF11131D), surface=Color(0xFF1C1F2D),
                onBackground=Color(0xFFF5F6FF), onSurface=Color(0xFFF5F6FF),
                onSurfaceVariant=Color(0xFFACB2C9), surfaceVariant=Color(0xFF272B3E),
                outline=Color(0xFF525975), outlineVariant=Color(0xFF303548), primaryContainer=Color(0xFF2B3259),
                surfaceContainer=Color(0xFF222638), surfaceTint=Color.Transparent
            ) else lightColorScheme(
                primary=Color(0xFF404CF1), onPrimary=Color.White,
                secondaryContainer=Color(0xFFEBEDFF), onSecondaryContainer=Color(0xFF3944DD),
                background=Color(0xFFF7F8FC), surface=Color.White,
                onBackground=Color(0xFF141726), onSurface=Color(0xFF141726),
                onSurfaceVariant=Color(0xFF656D85), surfaceVariant=Color(0xFFF3F5FA),
                outline=Color(0xFFB6BBCD), outlineVariant=Color(0xFFE6E9F2), primaryContainer=Color(0xFFEDF0FF),
                surfaceContainer=Color.White, surfaceTint=Color.Transparent
            )
            MaterialTheme(colorScheme=colors) { Home(session) }
        }
    }
}

val ink @Composable get()=MaterialTheme.colorScheme.onSurface
val soft @Composable get()=MaterialTheme.colorScheme.onSurfaceVariant
val accent @Composable get()=MaterialTheme.colorScheme.primary
val paper @Composable get()=MaterialTheme.colorScheme.surface
val line @Composable get()=MaterialTheme.colorScheme.outlineVariant
val mist @Composable get()=MaterialTheme.colorScheme.primaryContainer
val ground @Composable get()=MaterialTheme.colorScheme.background
fun round(value:Int)=RoundedCornerShape(value.dp)

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
val numbers=FontFamily(
    Font(R.font.plus_jakarta_sans,weight=FontWeight.Bold,
        variationSettings=FontVariation.Settings(FontVariation.weight(710))),
    Font(R.font.plus_jakarta_sans,weight=FontWeight.ExtraBold,
        variationSettings=FontVariation.Settings(FontVariation.weight(790)))
)

@Composable
fun RoundIcon(icon:ImageVector,label:String, action:()->Unit) {
    IconButton(onClick=action) { Icon(icon,label,Modifier.size(23.dp),tint=ink) }
}

@Composable
fun Brand(size:Int=32) {
    Box(Modifier.size(size.dp).clip(round(size/3)).background(
        Brush.linearGradient(listOf(Color(0xFF6874FF),Color(0xFF3240F7)))),contentAlignment=Alignment.Center) {
        Image(painterResource(R.drawable.ic_tag),null,Modifier.requiredSize((size*1.53f).dp))
    }
}

@Composable
fun Home(a:Agent) {
    if(a.credentialsBusy && a.panel==Panel.None) {
        Box(Modifier.fillMaxSize().background(ground),contentAlignment=Alignment.Center) { Brand(54) }
        return
    }
    val focus=LocalFocusManager.current
    val snack=remember { SnackbarHostState() }
    LaunchedEffect(a.notice) {
        if(a.notice.isNotBlank()) {
            snack.showSnackbar(a.notice,duration=SnackbarDuration.Short)
            a.notice=""
        }
    }
    val welcome=a.lines.isEmpty() && !a.seeingReport
    BackHandler(a.seeingReport) { a.seeingReport=false }
    val dark=isSystemInDarkTheme()
    val top=if(dark) Color(0xFF191C34) else Color(0xFFEDF1FF)
    val halo=if(dark) Color(0xFF303671) else Color(0xFFD5DFFF)
    val base=ground
    Box(Modifier.fillMaxSize().background(base).then(if(!welcome) Modifier else Modifier.drawBehind {
        drawRect(Brush.verticalGradient(listOf(top,base),endY=540.dp.toPx()))
        drawRect(Brush.radialGradient(listOf(halo,halo.copy(alpha=0f)),Offset(size.width*.86f,153.dp.toPx()),266.dp.toPx()))
    }).safeDrawingPadding().imePadding(),contentAlignment=Alignment.TopCenter) {
        Column(Modifier.widthIn(max=680.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp).heightIn(min=60.dp),verticalAlignment=Alignment.CenterVertically) {
                // Reserve the action buttons first, including those that appear after typing.
                Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically) {
                    if(a.seeingReport) {
                        RoundIcon(Icons.Rounded.ChevronLeft,"返回对话"){ a.seeingReport=false }
                        Text("比价报告",fontSize=19.sp,color=ink,fontWeight=FontWeight.Bold)
                    } else {
                        Spacer(Modifier.width(9.dp))
                        Brand(31)
                        Text("拾价",Modifier.padding(start=9.dp),fontSize=21.sp,color=ink,fontWeight=FontWeight.ExtraBold,letterSpacing=1.sp)
                        if(welcome) BoxWithConstraints(Modifier.padding(start=10.dp)) {
                            val openModels={ focus.clearFocus(); a.panel=Panel.Models }
                            val labelWidth=with(LocalDensity.current) { 13.sp.toDp()*4 }
                            if(maxWidth<labelWidth+40.dp) {
                                RoundIcon(Icons.Rounded.Memory,"切换本机模型",openModels)
                            } else {
                                Row(Modifier.clip(round(18)).background(paper.copy(.88f)).clickable(onClick=openModels)
                                    .padding(horizontal=11.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                                    Text("本机模型",color=accent,fontSize=13.sp,fontWeight=FontWeight.SemiBold)
                                    Icon(Icons.Rounded.ExpandMore,"切换本机模型",Modifier.size(16.dp),tint=accent)
                                }
                            }
                        }
                    }
                }
                if(a.steps.isNotEmpty()) RoundIcon(Icons.AutoMirrored.Rounded.ManageSearch,"执行记录"){ a.panel=Panel.Progress }
                if(a.mode!=Mode.Download && (!welcome || a.draft.isNotBlank() || a.image!=null)) {
                    RoundIcon(Icons.Rounded.PostAdd,"新对话") { focus.clearFocus(); a.panel=Panel.Fresh }
                }
                IconButton(onClick={ focus.clearFocus(); a.panel=Panel.Settings }) {
                    Box(Modifier.size(39.dp).background(paper.copy(.82f),CircleShape),contentAlignment=Alignment.Center) {
                        Icon(Icons.Rounded.Tune,"设置",Modifier.size(22.dp),tint=ink)
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    a.seeingReport -> Report(a)
                    welcome -> Welcome(a)
                    else -> Conversation(a)
                }
            }
            if(a.mode==Mode.Download) {
                TextButton({ a.panel=Panel.Models },Modifier.fillMaxWidth()) {
                    Text("正在下载模型 · ${(a.downloadProgress*100).toInt()}%   查看进度")
                }
            } else if(a.mode!=Mode.Idle) LiveTask(a)
            else a.taskOutcome()?.let { outcome ->
                TextButton({ a.panel=Panel.Progress },Modifier.fillMaxWidth().padding(horizontal=14.dp)) {
                    Text(outcome,Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis)
                    Icon(Icons.Rounded.ChevronRight,"查看执行记录",Modifier.size(18.dp))
                }
            }
            if(!welcome) Composer(a)
        }
        SnackbarHost(snack,Modifier.align(Alignment.BottomCenter).padding(bottom=100.dp))
        Dialogs(a)
    }
}

@Composable
fun Thumb(bytes:ByteArray?,modifier:Modifier, fit:Boolean=false) {
    // A different offer must never display the previous offer's image while it decodes.
    var bmp by remember(bytes,fit) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(bytes,fit) {
        bmp=withContext(Dispatchers.Default) {
            bytes?.let { BitmapFactory.decodeByteArray(it,0,it.size,BitmapFactory.Options().apply {
                inSampleSize=if(fit) 1 else 4
            })?.asImageBitmap() }
        }
    }
    bmp?.let { Image(it,"商品或核价截图",modifier,contentScale=if(fit) ContentScale.Fit else ContentScale.Crop) }
}

@Composable
private fun Conversation(a:Agent) {
    val state=rememberLazyListState()
    LaunchedEffect(a.lines.size,a.reportAfter) {
        if(a.lines.isNotEmpty()) state.scrollToItem(a.lines.lastIndex)
    }
    LazyColumn(Modifier.fillMaxSize(),state,contentPadding=PaddingValues(18.dp,15.dp),
        verticalArrangement=Arrangement.spacedBy(18.dp)) {
        itemsIndexed(a.lines) { index,msg ->
            Column(Modifier.fillMaxWidth(),horizontalAlignment=if(msg.mine)Alignment.End else Alignment.Start) {
                if(!msg.mine) Row(verticalAlignment=Alignment.CenterVertically) {
                    Brand(22)
                    Text("拾价",fontWeight=FontWeight.Bold,fontSize=13.sp,color=accent,modifier=Modifier.padding(6.dp))
                }
                if(msg.image.isNotEmpty()) Thumb(a.evidence(msg.image),Modifier.size(118.dp).clip(round(13)).clickable { a.showEvidence(msg.image) })
                SelectionContainer {
                    Text(msg.text,modifier=if(msg.mine) Modifier.padding(start=34.dp).background(Color(0xFF4450EE),RoundedCornerShape(20.dp,20.dp,6.dp,20.dp)).padding(15.dp,10.dp)
                        else Modifier.padding(top=4.dp,end=10.dp),fontSize=16.sp,color=if(msg.mine) Color.White else ink,lineHeight=25.sp)
                }
                if(index==a.reportAfter) Summary(a)
            }
        }
        if(a.lastFailed) item {
            Row {
                TextButton(onClick={ a.retry() }) { Text("重新编辑") }
                TextButton(onClick={ a.panel=Panel.Settings }) { Text("检查比价设置") }
            }
        }
    }
}

// Some idle states are follow-up questions. Never describe an old step as a finished search.
internal fun Agent.taskOutcome():String? {
    if(mode!=Mode.Idle || steps.lastOrNull()?.label!=current) return null
    return when {
        lastFailed -> "本轮未完成 · $current"
        current=="任务已停止" || current.startsWith("本轮结束 · ") -> current
        else -> null
    }
}

@Composable
private fun StepTimer(started:Long) {
    // Step timestamps use wall time. After opening the view, advance on the monotonic clock.
    val origin=remember(started) {
        SystemClock.elapsedRealtime()-(System.currentTimeMillis()-started).coerceAtLeast(0L)
    }
    var seconds by remember(started) { mutableLongStateOf((SystemClock.elapsedRealtime()-origin)/1000) }
    LaunchedEffect(started) {
        while(true) {
            val elapsed=SystemClock.elapsedRealtime()-origin
            seconds=elapsed/1000
            delay(1000-elapsed%1000)
        }
    }
    val duration=if(seconds<60) "$seconds 秒" else "${seconds/60} 分 ${seconds%60} 秒"
    Text("本步已用 $duration",color=accent,fontSize=13.sp)
}

@Composable
internal fun CurrentStep(a:Agent,compact:Boolean) {
    val step=a.steps.lastOrNull()?.takeIf { it.label==a.current }
    Text(a.current.ifBlank { "准备中" },fontSize=if(compact) 14.sp else 16.sp,
        fontWeight=FontWeight.SemiBold,color=ink,maxLines=if(compact) 2 else 4,overflow=TextOverflow.Ellipsis)
    Row(verticalAlignment=Alignment.CenterVertically) {
        when {
            a.paused -> Text("已暂停",color=accent,fontSize=13.sp)
            step!=null -> StepTimer(step.time)
            else -> Text("进行中",color=accent,fontSize=13.sp)
        }
        if(a.mode==Mode.Device && a.offers.isNotEmpty()) {
            Text("  ·  ${a.offers.size} 条报价",color=soft,fontSize=13.sp,maxLines=1)
        }
        if(compact) Icon(Icons.Rounded.ChevronRight,"查看执行记录",Modifier.size(16.dp),tint=accent)
        else if(step!=null) {
            Spacer(Modifier.weight(1f))
            Text(stamp(step.time),color=soft,fontSize=12.sp)
        }
    }
}

@Composable
private fun LiveTask(a:Agent) {
    Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=3.dp).background(mist,round(17))
        .padding(start=14.dp,end=6.dp,top=6.dp,bottom=6.dp),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable { a.panel=Panel.Progress }) {
            CurrentStep(a,compact=true)
        }
        RoundIcon(if(a.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,if(a.paused)"继续" else "暂停"){
            if(a.paused) a.resume() else a.pause()
        }
        RoundIcon(Icons.Rounded.Stop,"停止任务"){ a.stop() }
    }
}

@Composable
internal fun Composer(a:Agent, hero:Boolean=false) {
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){ it?.let(a::pick) }
    val focus=LocalFocusManager.current
    var menu by remember { mutableStateOf(false) }
    val ready=(a.draft.isNotBlank() || a.image!=null) && !a.busyImage && a.mode!=Mode.Download
    val shape=round(if(hero) 26 else 22)
    val frame=if(hero) Modifier else Modifier.padding(horizontal=14.dp,vertical=10.dp)
    Surface(frame.fillMaxWidth().shadow(if(hero) 17.dp else 8.dp,shape,
        ambientColor=Color(0xFF7887DD),spotColor=Color(0xFF7A8BEC)),color=paper,shape=shape,
        border=BorderStroke(1.dp,if(hero) accent.copy(.16f) else line)) {
        // The welcome screen already scrolls. The chat composer can run out of room above the IME.
        val content=if(hero) Modifier else Modifier.verticalScroll(rememberScrollState())
        Column(content.padding(12.dp,if(hero) 14.dp else 7.dp,12.dp,10.dp)) {
            if(a.image!=null) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Thumb(a.image,Modifier.size(56.dp).clip(round(12)))
                    RoundIcon(Icons.Rounded.Close,"移除图片"){ a.image=null }
                    if(a.plan!=null && a.mode==Mode.Idle && a.access.token.isNotEmpty())
                        TextButton(onClick={ focus.clearFocus(); a.supplement() }) { Text("补充到当前报告") }
                }
                Subtle("发送时会把你选的图片交给 GPT，请先遮挡隐私。",Modifier.padding(top=6.dp))
            }
            BasicTextField(value=a.draft,onValueChange={ a.draft=it.take(3000) },modifier=Modifier.fillMaxWidth()
                .padding(horizontal=9.dp,vertical=6.dp).heightIn(min=if(hero) 48.dp else 28.dp),maxLines=4,
                textStyle=TextStyle(color=ink,fontSize=16.sp,lineHeight=22.sp),cursorBrush=SolidColor(accent),
                decorationBox={ field ->
                    if(a.draft.isEmpty()) Text(when {
                        a.busyImage -> "正在处理图片…"
                        a.mode!=Mode.Idle -> "补充条件，调整本次任务…"
                        a.image!=null -> "补充商品要求（可选）"
                        a.lines.isEmpty() -> "输入商品名或型号"
                        else -> "继续追问或修改比价条件"
                    },color=soft.copy(alpha=.88f),fontSize=if(hero) 16.sp else 15.sp)
                    field()
                })
            Row(verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick={ pick.launch("image/*") }) {
                    Box(Modifier.size(39.dp).background(MaterialTheme.colorScheme.surfaceVariant,CircleShape),contentAlignment=Alignment.Center) {
                        Icon(Icons.Rounded.AddPhotoAlternate,"添加商品图片",Modifier.size(21.dp),tint=ink)
                    }
                }
                Spacer(Modifier.width(4.dp))
                BoxWithConstraints(Modifier.weight(1f).padding(end=6.dp)) {
                    val compact=maxWidth<with(LocalDensity.current) { 13.sp.toDp()*4+68.dp }
                    Row(Modifier.clip(round(20)).background(mist)
                        .clickable { menu=true }.padding(if(compact) 6.dp else 12.dp,9.dp),verticalAlignment=Alignment.CenterVertically) {
                        if(!compact) Icon(Icons.Rounded.AutoAwesome,null,Modifier.size(15.dp),tint=accent)
                        Text(a.depth+"比价",Modifier.weight(1f,fill=false).padding(horizontal=if(compact) 4.dp else 6.dp),
                            maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=13.sp,fontWeight=FontWeight.SemiBold,color=accent)
                        Icon(Icons.Rounded.ExpandMore,null,Modifier.size(15.dp),tint=soft)
                    }
                    DropdownMenu(expanded=menu,onDismissRequest={ menu=false }) {
                        listOf("智能" to "根据商品选择深度","快速" to "优先查找少量候选","标准" to "兼顾速度和覆盖面","深度" to "查看更多报价和优惠").forEach { (type,detail) ->
                            DropdownMenuItem(text={ Column { Text(type+"比价"); Text(detail,fontSize=12.sp,color=soft) } },
                                onClick={ a.depth=type; menu=false },trailingIcon={ if(type==a.depth) Icon(Icons.Rounded.Check,null,tint=accent) })
                        }
                    }
                }
                FilledIconButton(onClick={ focus.clearFocus(); a.send() },enabled=ready,modifier=Modifier.size(46.dp),
                    colors=IconButtonDefaults.filledIconButtonColors(containerColor=Color(0xFF3040EB),contentColor=Color.White,
                        disabledContainerColor=Color(0xFF6370FA),disabledContentColor=Color.White)) {
                    Icon(Icons.Rounded.ArrowUpward,"发送",Modifier.size(25.dp))
                }
            }
        }
    }
}

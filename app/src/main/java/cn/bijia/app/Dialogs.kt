package cn.bijia.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.ui.text.input.PasswordVisualTransformation
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.bijia.app.display.PairingReply
import cn.bijia.app.display.validPairCode
import cn.bijia.app.shop.ShopBridge
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed

@Composable
internal fun BoundedDialog(close:()->Unit,content:@Composable ()->Unit) {
    // Home already excludes system bars. Some phones measure the dialog against the
    // entire display even though its actual window starts below the status bar.
    BoxWithConstraints {
        val availableWidth=maxWidth
        val availableHeight=maxHeight
        Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
            Box(Modifier.imePadding().sizeIn(maxWidth=availableWidth,maxHeight=availableHeight)) {
                content()
            }
        }
    }
}

@Composable
private fun Modal(a:Agent,title:String,close:()->Unit={ a.panel=Panel.None },
                  header:(@Composable ()->Unit)?=null,content:@Composable ColumnScope.()->Unit) {
    BoundedDialog(close) {
        Column(Modifier.widthIn(max=560.dp).fillMaxWidth()
            .padding(horizontal=13.dp,vertical=20.dp).clip(round(28))
            .background(paper).padding(start=20.dp,end=20.dp,top=14.dp,bottom=20.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(title,fontSize=20.sp,color=ink,fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f))
                RoundIcon(Icons.Rounded.Close,"关闭",close)
            }
            header?.invoke()
            Column(Modifier.fillMaxWidth().weight(1f,fill=false).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(11.dp),content=content)
        }
    }
}

@Composable
private fun Action(label:String,enabled:Boolean=true,onClick:()->Unit) {
    Button(onClick,Modifier.fillMaxWidth().heightIn(min=50.dp),enabled=enabled,shape=round(16)) { Text(label,fontSize=15.sp,fontWeight=FontWeight.Bold) }
}

@Composable
private fun SettingLink(icon:ImageVector,title:String,detail:String,enabled:Boolean,onClick:()->Unit) {
    Row(Modifier.fillMaxWidth().clip(round(15)).clickable(enabled=enabled,onClick=onClick)
        .padding(vertical=12.dp,horizontal=4.dp),verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).background(mist,round(13)),contentAlignment=Alignment.Center) {
            Icon(icon,null,Modifier.size(21.dp),tint=accent)
        }
        Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
            Text(title,fontSize=16.sp,fontWeight=FontWeight.SemiBold,color=ink)
            Text(detail,fontSize=13.sp,lineHeight=19.sp,color=soft,modifier=Modifier.padding(top=3.dp))
        }
        Icon(Icons.Rounded.ChevronRight,null,Modifier.size(19.dp),tint=soft)
    }
}

@Composable
private fun SimpleSettings(a:Agent,connected:Boolean) {
    val idle=a.mode==Mode.Idle && !a.credentialsBusy
    Modal(a,"比价设置") {
        Column(Modifier.fillMaxWidth().background(mist,round(18)).padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("GPT 和本机模型分工查价",color=ink,fontSize=16.sp,fontWeight=FontWeight.Bold)
            Subtle("GPT 安排搜索，本机模型在副屏操作已登录的商城。每查完一家，GPT 都会比较报价并决定下一步。")
        }
        SettingLink(Icons.Rounded.AutoAwesome,"GPT 连接",
            if(a.access.token.isBlank()) "尚未连接" else a.access.model,idle) {
            a.panel=Panel.Cloud
        }
        HorizontalDivider(color=line)
        SettingLink(Icons.Rounded.PhoneAndroid,"更换本机模型",
            if(a.selectedPack.id in a.availablePacks) a.selectedPack.title else "选择并下载模型",
            idle || a.mode==Mode.Download) {
            a.panel=Panel.Models
        }
        HorizontalDivider(color=line)
        SettingLink(Icons.Rounded.PhonelinkLock,"副屏权限",when(a.displayStatus) {
            DisplayStatus.Unsupported -> "需要 Android 14 或更高版本"
            DisplayStatus.Restricted -> "系统不支持独立副屏"
            DisplayStatus.Missing,DisplayStatus.Stopped,DisplayStatus.Denied -> "需要在本机配对"
            DisplayStatus.Paired -> "已配对，等待连接"
            DisplayStatus.Connecting -> "连接中"
            DisplayStatus.Ready,DisplayStatus.BuiltIn -> if(connected) "已授权" else "需要开启无障碍服务"
        },idle) { a.showPermissions() }
        if(!idle) Subtle("任务结束后可调整设置。")
    }
}

@Composable
private fun NotificationPermission() {
    if(Build.VERSION.SDK_INT<33) return
    val context=LocalContext.current
    val permission=android.Manifest.permission.POST_NOTIFICATIONS
    var allowed by remember { mutableStateOf(context.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED) }
    var declined by remember { mutableStateOf(false) }
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed=granted
        declined=!granted
    }
    if(allowed) return
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Subtle(if(declined) "未开启通知，仍可在拾价中停止任务。" else "可选，在通知栏查看或停止任务。",Modifier.weight(1f))
        if(!declined) TextButton(onClick={ request.launch(permission) }) { Text("允许通知") }
    }
}

// The temporary system code stays in this dialog, never in a saved bundle or chat draft.
@Composable
internal fun PairingCode(enabled:Boolean=true,onSubmit:(String)->Unit) {
    var code by remember { mutableStateOf("") }
    OutlinedTextField(value=code,enabled=enabled,onValueChange={ next ->
        if(next.length<=6 && next.all { it in '0'..'9' }) code=next
    },label={ Text("6 位配对码") },singleLine=true,
        visualTransformation=PasswordVisualTransformation(),
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword,autoCorrectEnabled=false),
        shape=round(14),modifier=Modifier.fillMaxWidth())
    Action("确认配对",enabled=enabled && validPairCode(code)) {
        val entered=code
        code=""
        onSubmit(entered)
    }
}

@Composable
private fun SplitPairing(a:Agent,host:ComponentActivity,onRequest:()->Unit,back:()->Unit) {
    var multiWindow by remember(host) { mutableStateOf(host.isInMultiWindowMode) }
    var confirmed by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    DisposableEffect(host) {
        val windows=androidx.core.util.Consumer<androidx.core.app.MultiWindowModeChangedInfo> { info ->
            multiWindow=info.isInMultiWindowMode
            confirmed=false
        }
        val observer=LifecycleEventObserver { _,event ->
            when(event) {
                Lifecycle.Event.ON_STOP -> {
                    // A full-screen switch can close the system pairing dialog and expire the code.
                    confirmed=false
                    generation++
                }
                Lifecycle.Event.ON_RESUME -> multiWindow=host.isInMultiWindowMode
                else -> Unit
            }
        }
        host.addOnMultiWindowModeChangedListener(windows)
        host.lifecycle.addObserver(observer)
        onDispose {
            host.removeOnMultiWindowModeChangedListener(windows)
            host.lifecycle.removeObserver(observer)
        }
    }
    Column(Modifier.fillMaxWidth().background(mist,round(16)).padding(15.dp),
        verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Label("分屏配对")
        if(!multiWindow) Subtle("没有并排显示？请先将系统设置和拾价手动分屏，或用小窗同时显示。")
        Subtle("在「无线调试」选择用配对码配对设备。保持配对窗口打开，输入新码。请勿从最近任务全屏切回。")
    }
    if(!multiWindow) {
        // Some vendor floating windows don't report Android's multi-window flag.
        Row(Modifier.fillMaxWidth().toggleable(value=confirmed,role=Role.Checkbox,onValueChange={ confirmed=it })
            .heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
            Checkbox(checked=confirmed,onCheckedChange=null)
            Text("我能同时看到配对窗口和拾价",color=ink,fontSize=14.sp,modifier=Modifier.padding(start=9.dp))
        }
    }
    val visible=multiWindow || confirmed
    key(generation,visible) {
        PairingCode(enabled=visible) { code -> onRequest(); a.pairDisplay(code) }
    }
    TextButton(onClick=back) { Text("返回通知配对") }
}

@Composable
private fun WirelessSetup(a:Agent,host:ComponentActivity?,onRequest:()->Unit) {
    if(a.displayStatus==DisplayStatus.Paired) {
        Subtle("已保存配对。请连接 Wi-Fi，确认无线调试已开启，再点重新连接。")
        Action("重新连接") { onRequest(); a.reconnectDisplay() }
        TextButton(onClick={ host?.let { a.openWirelessSettings(it) } }) { Text("打开无线调试") }
        return
    }
    if(host==null) {
        Subtle("请从拾价首页打开副屏权限。")
        return
    }
    var split by rememberSaveable { mutableStateOf(false) }
    if(split) {
        SplitPairing(a,host,onRequest) { split=false }
        return
    }
    val permission=if(Build.VERSION.SDK_INT>=33) android.Manifest.permission.POST_NOTIFICATIONS else null
    var available by remember { mutableStateOf(PairingReply.enabled(host)) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    DisposableEffect(host) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) {
                available=PairingReply.enabled(host)
                if(available) problem=""
            }
        }
        host.lifecycle.addObserver(observer)
        onDispose { host.lifecycle.removeObserver(observer) }
    }
    fun continueWithNotification() {
        available=PairingReply.enabled(host)
        if(available && a.panel==Panel.LocalPermission) {
            onRequest()
            a.openWirelessSettings(host)
        }
    }
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if(granted) continueWithNotification() else {
            available=false
            problem="未获通知权限。再点「开启配对通知」可前往系统设置，也可以选择分屏。"
        }
    }
    Column(Modifier.fillMaxWidth().background(mist,round(16)).padding(15.dp),
        verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Label(if(available) "通知配对" else "先开启配对通知")
        if(!available) Subtle("允许拾价发送通知，才能在系统配对窗口打开时直接回复。")
        Subtle("连接 Wi-Fi，在「开发者选项」打开「无线调试」，选择用配对码配对设备。")
        Subtle("保持弹窗打开，下拉并展开拾价通知，点「输入配对码」回复 6 位数字。请勿从最近任务切回拾价。")
    }
    Subtle("配对会授予拾价系统调试权限。请使用可信网络，配对码不要发到聊天里。")
    if(problem.isNotBlank()) Subtle(problem)
    if(available) Action("打开无线调试") { continueWithNotification() }
    else Action("开启配对通知") {
        when {
            PairingReply.enabled(host) -> continueWithNotification()
            !asked && permission!=null && host.checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED &&
                !host.shouldShowRequestPermissionRationale(permission) -> {
                asked=true
                request.launch(permission)
            }
            !PairingReply.openNotificationSettings(host) -> problem="请在系统设置里开启拾价的通知和「本机副屏配对」通知。"
        }
    }
    OutlinedButton(onClick={
        split=true
        onRequest()
        a.openWirelessSettings(host,split=true)
    },modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),shape=round(16)) { Text("分屏打开设置") }
    if(a.displayStatus==DisplayStatus.Denied) {
        TextButton(onClick={ onRequest(); a.requestDisplayAccess() }) { Text("授权已在运行的 Shizuku") }
    }
}

@Composable
private fun ForgetPairing(a:Agent) {
    if(!a.hasPairing) return
    var confirm by remember { mutableStateOf(false) }
    TextButton(onClick={ confirm=true }) { Text("断开并忘记配对") }
    if(confirm) AlertDialog(
        onDismissRequest={ confirm=false },
        title={ Text("忘记副屏配对？") },
        text={ Text("拾价将清除本机连接记录。若要撤销系统授权，请在无线调试的已配对设备中移除 Shijia。") },
        confirmButton={ TextButton(onClick={ confirm=false; a.forgetDisplay() }) { Text("确认断开") } },
        dismissButton={ TextButton(onClick={ confirm=false }) { Text("取消") } }
    )
}

@Composable
private fun DisplayPermissions(a:Agent,connected:Boolean) {
    val host=LocalContext.current as? ComponentActivity
    val status=a.displayStatus
    val linked=status.usable
    val ready=linked && connected
    val context=LocalContext.current
    var requested by rememberSaveable { mutableStateOf(false) }
    var problem by remember(status,connected) { mutableStateOf("") }
    LaunchedEffect(requested,status,connected,a.sendAfterSave) {
        if((requested || a.sendAfterSave) && ready) host?.lifecycle?.withResumed { a.resumeAfterPermission() }
    }
    Modal(a,"副屏权限",close=a::dismissPermissions) {
        if(status==DisplayStatus.Restricted) {
            Subtle("系统不支持独立副屏，本次不会打开商城或调用 GPT。")
            Action("刷新状态",onClick=a::retryDisplayProbe)
            TextButton(onClick={ a.dismissPermissions(); a.panel=Panel.Manual }) { Text("手动记价") }
            ForgetPairing(a)
            return@Modal
        }
        if(status==DisplayStatus.Unsupported) {
            Subtle("副屏比价需要 Android 14 或更高版本。当前设备仍可手动记价。")
            Action("知道了",onClick=a::dismissPermissions)
            return@Modal
        }
        Subtle("拾价在虚拟副屏操作已登录的淘宝、京东和拼多多。只查价，不加购、不下单。你可以随时停止。")
        if(a.displayMessage.isNotBlank()) Subtle(a.displayMessage)
        if(problem.isNotBlank()) Subtle(problem)
        if(a.notice.isNotBlank()) Subtle(a.notice)
        when {
            linked -> {
                Column(Modifier.fillMaxWidth().background(mist,round(16)).padding(15.dp),
                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Label(if(status==DisplayStatus.BuiltIn) "本机副屏已连接" else "副屏已授权")
                    Subtle(if(connected) "无障碍服务已开启" else "在系统无障碍设置中打开「"+context.getString(R.string.shop_service_label)+"」，允许本机模型搜索商品、切换规格和读取价格。")
                }
                if(connected) Action("完成") {
                    a.resumeAfterPermission()
                    if(a.panel==Panel.LocalPermission) a.dismissPermissions()
                } else Action("去开启无障碍") {
                    requested=true
                    runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        .onFailure { problem="请在系统设置的无障碍服务中找到拾价。" }
                }
                NotificationPermission()
            }
            status==DisplayStatus.Connecting -> {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                    Subtle("正在连接副屏…",Modifier.padding(start=10.dp))
                }
            }
            else -> WirelessSetup(a,host) { requested=true }
        }
        Subtle("商城截图只在本机处理。GPT 会收到最近对话、你选择的图片和商品、规格、店铺、价格等摘要。")
        if(!ready) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                TextButton(onClick=a::dismissPermissions) { Text("暂不开启") }
                if(status!=DisplayStatus.Connecting) TextButton(onClick=a::refreshDisplayStatus) { Text("刷新状态") }
            }
        }
        if(status!=DisplayStatus.Connecting) ForgetPairing(a)
    }
}

@Composable
fun Dialogs(a:Agent) {
    val connected by ShopBridge.connected.collectAsState()
    when(a.panel) {
        Panel.None -> Unit
        Panel.Models -> LocalModels(a)
        Panel.LocalPermission -> DisplayPermissions(a,connected)
        Panel.Settings -> SimpleSettings(a,connected)
        Panel.Cloud -> SettingsScreen(a,remember { ConnectionDraft(a.savedAccess) })
        Panel.Manual -> Modal(a,"记录同款报价"){ Manual(a) }
        Panel.Evidence -> Dialog(onDismissRequest={ a.panel=Panel.None },properties=DialogProperties(
            usePlatformDefaultWidth=false)) {
            var zoom by remember { mutableFloatStateOf(1f) }
            var x by remember { mutableFloatStateOf(0f) }
            var y by remember { mutableFloatStateOf(0f) }
            Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {
                detectTransformGestures { _,pan,factor,_ ->
                    zoom=(zoom*factor).coerceIn(1f,5f)
                    x=(x+pan.x).coerceIn(-size.width*(zoom-1)/2,size.width*(zoom-1)/2)
                    y=(y+pan.y).coerceIn(-size.height*(zoom-1)/2,size.height*(zoom-1)/2)
                }
            }) {
                Thumb(a.evidence(a.enlarged),Modifier.fillMaxSize().graphicsLayer { scaleX=zoom;scaleY=zoom;translationX=x;translationY=y },true)
                IconButton({ a.panel=Panel.None },Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(14.dp).background(Color.Black.copy(alpha=.6f),CircleShape)) {
                    Icon(Icons.Rounded.Close,"关闭",tint=Color.White)
                }
            }
        }
        Panel.Progress -> ProgressDialog(a)
        Panel.Detail -> Modal(a,"报价详情"){ a.selected?.let { Detail(a,it) } }
        Panel.Fresh -> Modal(a,"开始新对话？"){
            Subtle("会停止当前任务，并清除这次对话、报价和截图。已保存的 GPT 连接和本机模型会保留。")
            Action("清除并新建",onClick=a::clear)
        }
        Panel.Verify -> Modal(a,"选择核价平台"){
            val p=a.plan
            Subtle("核对「${p?.query.orEmpty()}」的当前账号价格")
            Action("副屏核对三家平台"){ a.verify(platforms.keys.toList()) }
            platforms.keys.forEach { platform ->
                OutlinedButton(onClick={ a.verify(listOf(platform)) },modifier=Modifier.fillMaxWidth()) { Text("只核对"+platform) }
            }
        }
    }
}

@Composable
private fun ProgressDialog(a:Agent) {
    val running=a.mode!=Mode.Idle && a.mode!=Mode.Download
    val latest=a.steps.lastOrNull()
    val outcome=a.taskOutcome()
    // Keep the current stage and Stop available while the user reads older entries.
    Modal(a,"执行记录",header={
        if(running || latest!=null) {
            Column(Modifier.fillMaxWidth().padding(bottom=12.dp).background(mist,round(16)).padding(14.dp)) {
                if(running) {
                    CurrentStep(a,compact=false)
                    Row(Modifier.padding(top=6.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        if(a.paused) Button(onClick=a::resume) { Text("继续") }
                        else Button(onClick=a::pause) { Text("暂停") }
                        OutlinedButton(onClick=a::stop) { Text("停止任务") }
                    }
                } else {
                    Text(outcome ?: "本轮已结束",fontSize=16.sp,fontWeight=FontWeight.SemiBold,color=ink)
                    latest?.let { Text(stamp(it.time),fontSize=12.sp,color=soft) }
                }
            }
        }
    }) {
        if(!running && latest==null) Subtle("尚未执行任务")
        val inHeader=latest!=null && latest.image.isEmpty() &&
            ((running && latest.label==a.current) || outcome!=null)
        a.steps.asReversed().drop(if(inHeader) 1 else 0).take(80).forEach { s ->
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Subtle(stamp(s.time))
                    Text(s.label,fontSize=14.sp,color=ink)
                }
                if(s.image.isNotEmpty() && a.evidence(s.image)!=null) TextButton({ a.showEvidence(s.image) }) { Text("截图") }
            }
            HorizontalDivider(color=line)
        }
    }
}

@Composable
internal fun Field(value:String,label:String,number:Boolean=false,onChange:(String)->Unit) {
    OutlinedTextField(value,{ onChange(it.take(500)) },label={ Text(label) },singleLine=true,
        keyboardOptions=KeyboardOptions(keyboardType=if(number)KeyboardType.Decimal else KeyboardType.Text),
        shape=round(14),colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=line,unfocusedLabelColor=soft),modifier=Modifier.fillMaxWidth())
}

@Composable
private fun Manual(a:Agent) {
    var platform by remember { mutableStateOf("淘宝") }
    var title by remember { mutableStateOf(a.plan?.query.orEmpty()) }
    var spec by remember { mutableStateOf(a.plan?.spec.orEmpty()) }
    var shop by remember { mutableStateOf("") }
    var price by remember { mutableStateOf("") }
    var count by remember { mutableStateOf("") }
    var unit by remember { mutableStateOf(a.plan?.unit.orEmpty()) }
    var link by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    Subtle("仅录入同款同规格。手动报价会参与比较，并标记为参考价。")
    Segment(platforms.keys.toList(),platform) { platform=it }
    Field(title,"商品名称"){ title=it }
    Field(spec,"规格与版本"){ spec=it }
    Field(shop,"店铺名称"){ shop=it }
    Field(price,"含运费总价（元）",true){ price=it }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val countLabel="总数量（可选）"
        val labelWidth=rememberTextMeasurer().measure(countLabel,MaterialTheme.typography.bodyLarge).size.width
        // OutlinedTextField leaves 16 dp on either side of its unfocused label.
        val fieldWidth=with(LocalDensity.current) { labelWidth.toDp()+32.dp }
        val quantityField:@Composable ()->Unit={ Field(count,countLabel,true){ count=it } }
        val unitField:@Composable ()->Unit={ Field(unit,"单位，如升"){ unit=it } }
        if(maxWidth<fieldWidth*2+8.dp) {
            Column(verticalArrangement=Arrangement.spacedBy(11.dp)) {
                quantityField()
                unitField()
            }
        } else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)){ quantityField() }
            Box(Modifier.weight(1f)){ unitField() }
        }
    }
    Field(note,"优惠说明（可选）"){ note=it }
    Field(link,"商品 HTTPS 链接（可选）"){ link=it }
    val amount=price.toDoubleOrNull()
    val n=count.toDoubleOrNull()
    val linkOk=link.isBlank() || shopLink(platform,link.trim())
    if(!linkOk) Subtle("请核对所选平台与链接域名。")
    val enabled=title.isNotBlank() && price.matches(Regex("[0-9]{1,8}([.][0-9]{1,2})?")) && amount!=null && amount>0 &&
        linkOk && (count.isBlank() || (n!=null && n in 0.000001..1e8 && unit.isNotBlank()))
    Action("加入比价报告",enabled) {
        a.record(Offer(platform,title.trim(),shop.ifBlank { "手动记录" },amount!!,spec.trim(),
            discount=note,source="手动录入",url=link.trim(),unitPrice=n?.let { amount/it },unit=if(n==null)"" else unit.trim(),
            risk="手动录入，未验证个人结算金额"))
    }
}

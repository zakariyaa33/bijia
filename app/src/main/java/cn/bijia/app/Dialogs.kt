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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.bijia.app.shop.ShopBridge
import androidx.activity.ComponentActivity
import androidx.lifecycle.withResumed

@Composable
private fun Modal(a:Agent,title:String,content:@Composable ColumnScope.()->Unit) {
    val close={ a.panel=Panel.None }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Column(Modifier.widthIn(max=560.dp).fillMaxWidth().padding(horizontal=13.dp,vertical=20.dp).clip(round(28))
            .background(paper).padding(start=20.dp,end=20.dp,top=14.dp,bottom=20.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(title,fontSize=20.sp,color=ink,fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f))
                RoundIcon(Icons.Rounded.Close,"关闭",close)
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(11.dp),content=content)
        }
    }
}

@Composable
private fun Action(label:String,enabled:Boolean=true,onClick:()->Unit) {
    Button(onClick,Modifier.fillMaxWidth().heightIn(min=50.dp),enabled=enabled,shape=round(16)) { Text(label,fontSize=15.sp,fontWeight=FontWeight.Bold) }
}

@Composable
fun Dialogs(a:Agent) {
    val connected by ShopBridge.connected.collectAsState()
    val host=LocalContext.current as? ComponentActivity
    val connection=if(a.panel==Panel.Settings || a.panel==Panel.Permission) remember { ConnectionDraft(a.access) } else null
    when(a.panel) {
        Panel.None -> Unit
        Panel.Models -> LocalModels(a)
        Panel.LocalPermission -> Modal(a,"允许拾价操作商城") {
            val context=LocalContext.current
            var requested by remember { mutableStateOf(false) }
            LaunchedEffect(requested,connected) {
                if(requested && connected) host?.lifecycle?.withResumed { a.resumeAfterPermission() }
            }
            Subtle("首次使用时，请在系统无障碍设置里开启「"+context.getString(R.string.shop_service_label)+"」，然后返回拾价。")
            Subtle("拾价会在前台打开淘宝、京东和拼多多，输入搜索词、查看商品并切换规格。仅在本次任务内读取商城页面，截图在手机上分析。不会加购、下单或付款。")
            if(a.access.token.isNotBlank()) Subtle("已配置的 GPT 会收到购买需求、主动添加的图片和整理后的商品报价。")
            Action(if(connected) "继续比价" else "去开启无障碍") {
                if(connected) a.resumeAfterPermission()
                else runCatching {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    requested=true
                }.onFailure { a.notice="请在系统设置的无障碍服务中找到拾价" }
            }
            TextButton(onClick={ a.panel=Panel.None }) { Text("暂不开启") }
        }
        Panel.Settings -> SettingsScreen(a,connected,checkNotNull(connection))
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
        Panel.Progress -> Modal(a,"执行记录"){
            if(a.mode!=Mode.Idle) {
                Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    if(a.paused) Button(onClick=a::resume) { Text("继续") }
                    else Button(onClick=a::pause) { Text("暂停") }
                    OutlinedButton(onClick={ a.stop(); a.panel=Panel.None }) { Text("停止任务") }
                }
            }
            if(a.steps.isEmpty()) Subtle("尚未执行任务")
            a.steps.asReversed().take(80).forEach { s ->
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
        Panel.Detail -> Modal(a,"报价详情"){ a.selected?.let { Detail(a,it) } }
        Panel.Fresh -> Modal(a,"开始新对话？"){
            Subtle("会停止当前任务，并清除这次对话、报价、截图和临时加购授权。已领的券和购物车里的商品不会被移除。")
            Action("清除并新建",onClick=a::clear)
        }
        Panel.Permission -> Modal(a,"允许前台核价"){
            val context=LocalContext.current
            Subtle("启用后，公开报价无法确认个人到手价时，拾价会切到淘宝、京东和拼多多，尝试搜索、滑动并打开同款商品。你可以通过悬浮条暂停、手动接管或结束。")
            Label("读屏与发送范围")
            Subtle("仅在核价任务中读取这三家商城的购物页面。页面文字和原始窗口截图将发送至当前 AI 服务，可能包含姓名、地址、电话和账号优惠。请勿在采集时输入敏感信息。")
            Subtle("登录、验证由你完成。只有另行勾选才会尝试免费领券和加购。不会点击下单或付款。可随时在系统无障碍设置关闭服务。")
            Action(if(connected)"同意并启用" else "同意并打开系统无障碍设置") {
                a.foreground(true)
                a.panel=Panel.Settings
                if(!connected) runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure { a.notice="请在手机设置的无障碍服务中找到拾价" }
            }
            TextButton({ a.foreground(false); a.panel=Panel.Settings }) { Text("不启用") }
        }
        Panel.Verify -> Modal(a,"选择核价平台"){
            val p=a.plan
            Subtle("核对「${p?.query.orEmpty()}」的当前账号价格")
            if(a.access.token.isBlank()) Action("先连接 AI"){ a.panel=Panel.Settings }
            else if(a.access.device==null && (!a.useDevice || !connected)) Action("设置前台核价"){ a.panel=Panel.Permission }
            else {
                if(a.access.device==null) CartPermission(a)
                Action("依次核对三家平台"){ a.verify(platforms.keys.toList()) }
                platforms.keys.forEach { platform ->
                    OutlinedButton(onClick={ a.verify(listOf(platform)) },modifier=Modifier.fillMaxWidth()) { Text("只核对"+platform) }
                }
            }
        }
    }
}

@Composable
internal fun CartPermission(a:Agent) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("允许免费领券和加购",color=ink,fontSize=15.sp)
            Subtle("限本次对话。可选规格、进入单件订单确认页。已领优惠和加购可能保留。")
        }
        Switch(a.extras,{ a.extras=it },enabled=a.mode==Mode.Idle)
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
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)){ Field(count,"总数量（可选）",true){ count=it } }
        Box(Modifier.weight(1f)){ Field(unit,"单位，如升"){ unit=it } }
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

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

import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.TextStyle
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import cn.bijia.app.ai.normalizedSpec
import cn.bijia.app.device.DEVICE_SOURCE
import cn.bijia.app.device.LOCAL_SOURCE
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun stamp(at:Long) = SimpleDateFormat("HH:mm:ss",Locale.CHINA).format(Date(at))
fun openShop(c:Context,platform:String,query:String,link:String="") {
    val pkg=platforms[platform]?:return
    val url=if(shopLink(platform,link)) link else {
        val prefix=when(platform) {
            "淘宝" -> "https://s.taobao.com/search?q="
            "京东" -> "https://so.m.jd.com/ware/search.action?keyword="
            else -> "https://mobile.yangkeduo.com/search_result.html?search_key="
        }
        prefix + Uri.encode(query)
    }
    val uri=Uri.parse(url)
    runCatching { c.startActivity(Intent(Intent.ACTION_VIEW,uri).setPackage(pkg)) }.recoverCatching {
        c.startActivity(Intent(Intent.ACTION_VIEW,uri))
    }.onFailure { Toast.makeText(c,"未找到可以打开链接的应用",Toast.LENGTH_SHORT).show() }
}

@Composable
fun Subtle(text:String,modifier:Modifier=Modifier) {
    Text(text,modifier,color=soft,fontSize=13.sp,lineHeight=20.sp)
}

@Composable
fun Badge(text:String,highlight:Boolean=true) {
    Text(text,fontSize=11.sp,color=if(highlight)accent else soft,fontWeight=FontWeight.SemiBold,
        modifier=Modifier.background(if(highlight) mist else MaterialTheme.colorScheme.surfaceVariant,round(7))
            .padding(horizontal=7.dp,vertical=4.dp))
}

@Composable
fun Label(title:String) {
    Text(title,fontSize=16.sp,color=ink,fontWeight=FontWeight.SemiBold,modifier=Modifier.padding(vertical=5.dp))
}

@Composable
private fun Market(platform:String) {
    val fill=when(platform) {
        "淘宝" -> Color(0xFFFF650D)
        "京东" -> Color(0xFFE52837)
        else -> Color(0xFFD92050)
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.size(25.dp).background(fill,round(8)),contentAlignment=Alignment.Center) {
            Text(when(platform){"淘宝"->"淘"; "京东"->"京"; else->"拼"},
                fontSize=14.sp,fontWeight=FontWeight.Bold,color=Color.White)
        }
        Text(platform,Modifier.padding(start=7.dp),fontSize=14.sp,color=ink,fontWeight=FontWeight.SemiBold)
    }
}

@Composable
private fun Amount(value:String,size:Int=19,tint:Color=accent) {
    Text(value,fontSize=size.sp,letterSpacing=(-.3).sp,color=tint,fontFamily=numbers,
        style=TextStyle(fontFeatureSettings="'tnum' 1"),
        fontWeight=if(size>=28) FontWeight.ExtraBold else FontWeight.Bold)
}

@Composable
fun PricePanel(content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().clip(round(22)).background(paper)
        .border(1.dp,line,round(22)).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
}

internal class ReportGroups(all:List<Offer>, selected:String) {
    val fromDevice = all.any { it.source==DEVICE_SOURCE || it.source==LOCAL_SOURCE }
    val groups = if(fromDevice) all.groupBy { normalizedSpec(it.spec).ifBlank { "未注明规格" } }
        else mapOf("" to all)
    val key = selected.takeIf { it in groups } ?: groups.keys.first()
    val offers = groups.getValue(key)
}

@Composable
private fun SpecPicker(a:Agent, specs:ReportGroups) {
    if(specs.groups.size < 2) return
    var expanded by remember { mutableStateOf(false) }
    fun label(rows:List<Offer>) = rows.first().spec.ifBlank { "未注明规格" } + " · " + rows.size + " 条"
    Box {
        Row(Modifier.fillMaxWidth().clip(round(12)).background(mist).clickable { expanded=true }
            .padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Subtle("同规格比较 · 共 ${specs.groups.size} 种规格")
                Text(label(specs.offers),color=ink,fontWeight=FontWeight.SemiBold,fontSize=14.sp)
            }
            Text("切换",color=accent,fontSize=14.sp)
            Icon(Icons.Rounded.ExpandMore,null,tint=accent,modifier=Modifier.size(18.dp))
        }
        DropdownMenu(expanded=expanded,onDismissRequest={ expanded=false }) {
            specs.groups.forEach { (key,rows) ->
                DropdownMenuItem(
                    text={ Text(label(rows),color=if(key==specs.key) accent else ink) },
                    onClick={ a.reportSpec=key; expanded=false },
                    trailingIcon={ if(key==specs.key) Icon(Icons.Rounded.Check,"当前规格",tint=accent) }
                )
            }
        }
    }
}

@Composable
fun Summary(a:Agent) {
    Spacer(Modifier.height(12.dp))
    PricePanel {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text(a.plan?.query?.ifBlank { "本轮比价" } ?: "本轮比价",Modifier.weight(1f),
                fontWeight=FontWeight.Bold,fontSize=19.sp,color=ink,maxLines=2,overflow=TextOverflow.Ellipsis)
            if(a.activeDepth.isNotEmpty()) Badge(a.activeDepth+"比价")
        }
        HorizontalDivider(color=line)
        val p=a.plan
        val c=LocalContext.current
        val device=a.access.device!=null
        val specs=remember(a.offers,a.reportSpec) { ReportGroups(a.offers,a.reportSpec) }
        SpecPicker(a,specs)
        val unit=recommend(specs.offers).unit
        platforms.keys.forEach { platform ->
            val found=specs.offers.filter { it.platform==platform }
            val verified=found.filter { it.verified }
            val low=verified.ifEmpty { found }.minByOrNull { if(unit.isEmpty()) it.price else requireNotNull(it.unitPrice) }
            val search = { openShop(c,platform,p?.query.orEmpty()) }
            val action=when {
                low!=null -> Modifier.clickable { a.selected=low; a.panel=Panel.Detail }
                device || specs.fromDevice -> Modifier
                else -> Modifier.clickable(onClick=search)
            }
            Row(Modifier.fillMaxWidth().clip(round(10)).then(action).padding(vertical=5.dp),
                verticalAlignment=Alignment.CenterVertically) {
                Market(platform)
                Spacer(Modifier.width(13.dp))
                Text(if(low==null)"无报价" else if(low.verified)"结算最低" else "参考最低",fontSize=12.sp,
                    color=if(low?.verified==true)accent else soft,modifier=Modifier.weight(1f))
                if(low==null && (device || specs.fromDevice)) TextButton(onClick=search) { Text("去搜索") }
                else if(low==null) Text("去搜索",color=soft,fontSize=13.sp)
                else Amount(comparablePrice(low,unit),18,ink)
                Icon(Icons.Rounded.ChevronRight,null,Modifier.size(16.dp),tint=soft)
            }
        }
        if(a.offers.isNotEmpty()) {
            Button({ a.seeingReport=true },Modifier.fillMaxWidth().heightIn(min=48.dp),shape=round(15)) {
                Text("查看完整报告 · ${a.offers.size} 条",fontSize=15.sp,fontWeight=FontWeight.SemiBold)
                Icon(Icons.Rounded.ChevronRight,null,Modifier.size(20.dp))
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            TextButton({
                if(device || a.localMode) a.verify(platforms.keys.toList()) else a.panel=Panel.Verify
            },enabled=a.mode==Mode.Idle && p!=null && p.question.isBlank()) {
                Text(if(device) "副屏补查" else if(a.localMode) "本机补查" else "前台核价")
            }
            TextButton({ a.panel=Panel.Manual },enabled=a.mode==Mode.Idle){ Text("记一笔") }
            if(a.steps.isNotEmpty()) TextButton({ a.panel=Panel.Progress }){ Text("执行记录") }
        }
    }
}

@Composable
private fun Winner(a:Agent,name:String,offer:Offer?,unit:String) {
    Row(Modifier.fillMaxWidth().clip(round(10)).clickable(enabled=offer!=null) { a.selected=offer; a.panel=Panel.Detail }
        .padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name,fontSize=14.sp,fontWeight=FontWeight.SemiBold,color=ink)
            Text(if(offer==null)"暂无符合条件的报价" else offer.platform+" · "+offer.shop,color=soft,fontSize=12.sp,
                maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        if(offer!=null) {
            Column(horizontalAlignment=Alignment.End) {
                Amount(comparablePrice(offer,unit),17,ink)
                Text(if(offer.verified)"结算已核对" else "参考价",fontSize=12.sp,color=soft)
            }
            Icon(Icons.Rounded.ChevronRight,null,Modifier.size(17.dp),tint=soft)
        }
    }
}

private fun comparablePrice(o:Offer,unit:String)=
    if(unit.isBlank()) money(o.price) else unitMoney(requireNotNull(o.unitPrice))+"/"+unit

@Composable
private fun Lowest(a:Agent,o:Offer,unit:String) {
    val price=comparablePrice(o,unit)
    Box(Modifier.fillMaxWidth().clip(round(24)).background(
        Brush.linearGradient(listOf(Color(0xFF2537D9),Color(0xFF5561FC),Color(0xFF7560F7))))
        .clickable { a.selected=o; a.panel=Panel.Detail }) {
        Box(Modifier.matchParentSize(),contentAlignment=Alignment.CenterEnd) {
            Image(painterResource(R.drawable.ic_tag),null,Modifier.offset(x=34.dp,y=17.dp)
                .requiredSize(212.dp).alpha(.13f))
        }
        Column(Modifier.fillMaxWidth().padding(19.dp,16.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("样本最低价",color=Color.White,fontSize=14.sp,fontWeight=FontWeight.Medium)
                Spacer(Modifier.width(8.dp))
                Text(if(o.verified)"结算已核对" else "参考价",color=Color.White,fontSize=11.sp,
                    modifier=Modifier.clip(round(7)).background(Color.White.copy(.18f)).padding(7.dp,3.dp))
                Spacer(Modifier.weight(1f))
                Icon(Icons.Rounded.NorthEast,null,tint=Color.White,modifier=Modifier.size(18.dp))
            }
            Spacer(Modifier.height(5.dp))
            Amount(price,if(price.length<=10) 38 else 26,Color.White)
            Spacer(Modifier.height(9.dp))
            Text(o.platform+"  ·  "+o.shop+if(unit.isBlank())"" else "  ·  总价 "+money(o.price),
                color=Color.White,fontSize=13.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ReportFilter(label:String,active:Boolean,change:()->Unit) {
    Row(Modifier.clip(round(12)).background(if(active) mist else paper).clickable(onClick=change)
        .padding(horizontal=11.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(if(active) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,null,
            tint=if(active) accent else soft,modifier=Modifier.size(15.dp))
        Text(label,Modifier.padding(start=5.dp),color=if(active) accent else soft,fontSize=13.sp)
    }
}

@Composable
fun Report(a:Agent) {
    val specs=remember(a.offers,a.reportSpec) { ReportGroups(a.offers,a.reportSpec) }
    var filter by remember(specs.key) { mutableStateOf("全部") }
    var verified by remember(specs.key) { mutableStateOf(specs.offers.any { it.verified }) }
    var trust by remember(specs.key) { mutableStateOf(false) }
    var lowFirst by remember { mutableStateOf(true) }
    var scoring by remember { mutableStateOf(false) }
    val list=specs.offers.filter { (filter=="全部" || it.platform==filter) && (!verified || it.verified) && (!trust || it.trusted) }
    val picks=recommend(list,verified)
    val ordered=list.sortedBy { if(picks.unit.isNotEmpty()) it.unitPrice else it.price }.let { if(lowFirst) it else it.reversed() }
    LazyColumn(contentPadding=PaddingValues(horizontal=16.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Text(a.plan?.query.orEmpty(),fontSize=23.sp,color=ink,fontWeight=FontWeight.Bold)
            val spec=listOfNotNull(a.plan?.spec,a.plan?.constraints).filter(String::isNotBlank)
            if(spec.isNotEmpty()) Subtle(spec.joinToString(" · "),Modifier.padding(top=3.dp))
        }
        if(specs.groups.size>1) item { SpecPicker(a,specs) }
        picks.cheapest?.let { o -> item { Lowest(a,o,picks.unit) } }
        item {
            Segment(listOf("全部")+platforms.keys,filter) { filter=it }
            Spacer(Modifier.height(7.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                ReportFilter("仅核实结算",verified) { verified=!verified }
                ReportFilter("仅可信渠道",trust) { trust=!trust }
                TextButton({ lowFirst=!lowFirst }) { Text(if(lowFirst)"价格 ↑" else "价格 ↓") }
            }
        }
        if(ordered.isEmpty()) item {
            PricePanel {
                Text("没有符合条件的报价",color=ink)
                TextButton(onClick={ filter="全部"; trust=false; verified=false }) { Text("重置筛选") }
            }
        } else item {
            PricePanel {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Label(if(picks.unit.isBlank()) "按总价比较" else "按单位价比较（${picks.unit}）")
                    Spacer(Modifier.weight(1f))
                    Text("评分规则",Modifier.clip(round(10)).clickable { scoring=!scoring }.padding(6.dp),color=accent,fontSize=13.sp)
                }
                if(scoring) Subtle("价格分 = 70 × 最低价 ÷ 当前价。可核对的自营或官方标识加 18 分，已核实结算加 12 分，有风险提示减 10 分。仅比较本次找到的报价，渠道标识不保证商品真伪。")
                Winner(a,"可信渠道最低价",picks.trusted,picks.unit)
                HorizontalDivider(color=line)
                Winner(a,"综合性价比",picks.value,picks.unit)
                Subtle((if(picks.unit.isEmpty()) "请核对装量和赠品。" else "")+
                    if(list.any { !it.verified }) "含未核实的参考报价，请以结算页为准。" else "仅含已核对的应付金额。")
            }
        }
        item {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Label("报价明细 · ${list.size}")
                Spacer(Modifier.weight(1f))
                TextButton({ a.panel=Panel.Manual },enabled=a.mode==Mode.Idle) { Text("＋ 记一笔") }
            }
        }
        items(ordered) { o ->
            PricePanel {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Market(o.platform)
                    Text(o.shop,fontSize=13.sp,color=soft,maxLines=1,modifier=Modifier.weight(1f),overflow=TextOverflow.Ellipsis)
                    Badge(if(o.verified)"结算已核对" else "参考价",o.verified)
                }
                Text(o.title,fontSize=16.sp,fontWeight=FontWeight.SemiBold,color=ink,maxLines=3,overflow=TextOverflow.Ellipsis)
                if(o.spec.isNotEmpty()) Subtle(o.spec)
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Amount(money(o.price),24)
                    if(o.unitPrice!=null) Subtle("  折合 "+unitMoney(o.unitPrice)+"/"+o.unit)
                }
                if(o.discount.isNotEmpty()) Text(o.discount,fontSize=14.sp,color=ink)
                if(o.risk.isNotEmpty()) Subtle(o.risk)
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton({ a.selected=o; a.panel=Panel.Detail }) { Text("详情与依据") }
                    Spacer(Modifier.weight(1f))
                    Source(o)
                }
            }
        }
    }
}

@Composable
fun Source(o:Offer) {
    val c=LocalContext.current
    val label=if(shopLink(o.platform,o.url))"查看商品来源" else "去${o.platform}搜索"
    FilledTonalButton(onClick={ openShop(c,o.platform,o.title,o.url) },
        colors=ButtonDefaults.filledTonalButtonColors(containerColor=mist,contentColor=accent)) {
        Text(label,fontSize=13.sp)
        Icon(Icons.Rounded.NorthEast,null,Modifier.size(16.dp))
    }
}

@Composable
fun Detail(a:Agent,o:Offer) {
    Row(verticalAlignment=Alignment.CenterVertically) {
        Market(o.platform)
        Text(o.shop,Modifier.padding(start=8.dp).weight(1f),color=soft,fontSize=13.sp)
    }
    Text(o.title,fontWeight=FontWeight.Bold,fontSize=17.sp,color=ink)
    if(o.spec.isNotEmpty()) Subtle(o.spec)
    Amount(money(o.price),30)
    Badge(if(o.verified)"已核对个人结算金额" else "参考报价 · 尚未核实结算",o.verified)
    listOf(
        "原价" to o.original?.let { money(it) }.orEmpty(),
        "单位价格" to o.unitPrice?.let { unitMoney(it)+"/"+o.unit }.orEmpty(),
        "优惠规则" to o.discount,"渠道" to o.trustReason,"风险" to o.risk,
        "依据" to o.note,"来源" to (o.source+" · "+stamp(o.timestamp))
    ).filter { it.second.isNotBlank() }.forEach { (key,value) ->
        Row { Text(key,color=soft,fontSize=13.sp,modifier=Modifier.width(72.dp)); Text(value,color=ink,fontSize=14.sp) }
    }
    if(o.evidence.isNotEmpty() && a.evidence(o.evidence)!=null) TextButton(onClick={ a.showEvidence(o.evidence) }){ Text("查看原始截图") }
    Source(o)
    Promotion(o)
}

@Composable
private fun Promotion(o:Offer) {
    val rules=remember(o) { thresholds(o.discount) }
    var expanded by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf("") }
    var minimum by remember { mutableStateOf(rules.firstOrNull()?.let { priceText(it.minimum/100.0) }.orEmpty()) }
    var deduction by remember { mutableStateOf(rules.firstOrNull()?.let { priceText(it.deduction/100.0) }.orEmpty()) }
    var extra by remember { mutableStateOf("") }
    var shipping by remember { mutableStateOf("") }
    HorizontalDivider(color=line)
    Row(Modifier.fillMaxWidth().clickable { expanded=!expanded },verticalAlignment=Alignment.CenterVertically) {
        Text(if(rules.isNotEmpty())"发现 ${rules.size} 条满减 · 凑单试算" else "凑单试算",Modifier.weight(1f),color=accent,fontWeight=FontWeight.SemiBold)
        Icon(if(expanded)Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,"展开或收起",tint=accent)
    }
    if(!expanded) return
    Subtle("单张满减券试算。请填尚未扣除此券的商品金额，避免重复减免。仅供参考，不会加购或改变排名。")
    if(rules.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        rules.forEach { r ->
            val m=priceText(r.minimum/100.0)
            val d=priceText(r.deduction/100.0)
            FilterChip(selected=minimum==m && deduction==d,onClick={ minimum=m; deduction=d },label={ Text("满${m}减$d") })
        }
    }
    Field(base,"优惠前商品金额（元）",true){ base=it }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)){ Field(minimum,"满多少",true){minimum=it} }
        Box(Modifier.weight(1f)){ Field(deduction,"减多少",true){deduction=it} }
    }
    Field(extra,"凑单品价格（空白按刚好达标）",true){extra=it}
    Field(shipping,"额外运费（默认 0）",true){shipping=it}
    val price=cents(base)?:return
    val coupon=Threshold(cents(minimum)?:return,cents(deduction)?:return)
    val add=if(extra.isBlank()) (coupon.minimum-price).coerceAtLeast(0) else cents(extra)?:return
    val result=coupon.evaluate(price,add,cents(shipping.ifBlank { "0" })?:return)
    if(result==null) Subtle("请检查金额及满减门槛是否满足。")
    else {
        Text("加购 ${money(result.extra/100.0)}，整单预计 ${money(result.total/100.0)}",color=accent,fontWeight=FontWeight.Bold)
        Subtle(when {
            result.saved>0 -> "计入凑单品和额外运费后，预计少付 ${money(result.saved/100.0)}。"
            result.saved==0L -> "两种方案支出相同。"
            else -> "凑单会多付 ${money(-result.saved/100.0)}，建议直接购买。"
        })
    }
}

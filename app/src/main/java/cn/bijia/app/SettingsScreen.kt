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
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.bijia.app.ai.ModelCatalog
import cn.bijia.app.ai.ModelProblem
import cn.bijia.app.ai.ApiProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// Keep the unsaved form only for the lifetime of the settings and permission dialogs.
internal class ConnectionDraft(access: Access) {
    var proxy by mutableStateOf(access.endpoint!=defaultEndpoint)
    var custom by mutableStateOf(if(proxy) access.endpoint else "")
    // Never copy the saved secret into an editable field or saved instance state.
    var useSaved by mutableStateOf(access.token.isNotBlank())
    var token by mutableStateOf("")
    var model by mutableStateOf(access.model)
}

private sealed interface Catalog {
    object Idle:Catalog
    object Loading:Catalog
    data class Available(val ids:List<String>):Catalog
    data class Unavailable(val reason:String,val unauthorized:Boolean=false):Catalog
}

@Composable
internal fun Segment(options:List<String>,current:String,select:(String)->Unit) {
    Row(Modifier.fillMaxWidth().clip(round(15)).background(MaterialTheme.colorScheme.surfaceVariant)
        .padding(4.dp),horizontalArrangement=Arrangement.spacedBy(3.dp)) {
        options.forEach { name ->
            val active=current==name
            Box(Modifier.weight(1f).clip(round(12)).background(if(active) paper else Color.Transparent)
                .clickable { select(name) }.heightIn(min=39.dp).padding(vertical=6.dp),contentAlignment=Alignment.Center) {
                Text(name,fontSize=14.sp,fontWeight=if(active) FontWeight.Bold else FontWeight.Medium,
                    color=if(active) accent else soft)
            }
        }
    }
}

@Composable
private fun SettingsGroup(content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().clip(round(22)).background(paper).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp),content=content)
}

@Composable
private fun Heading(icon:ImageVector,title:String,action:@Composable ()->Unit={}) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Icon(icon,null,Modifier.size(20.dp),tint=accent)
        Text(title,Modifier.padding(start=8.dp).weight(1f),fontSize=16.sp,color=ink,fontWeight=FontWeight.Bold)
        action()
    }
}

@Composable
private fun ModelPicker(ids:List<String>,chosen:String,onSelect:(String)->Unit) {
    var query by remember { mutableStateOf("") }
    val matches=remember(query,ids) { ids.filter { it.contains(query.trim(),ignoreCase=true) } }
    OutlinedTextField(query,{ query=it.take(200) },modifier=Modifier.fillMaxWidth().padding(horizontal=18.dp),
        shape=round(16),singleLine=true,label={ Text("搜索模型") },
        colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=line,unfocusedContainerColor=paper,
            focusedContainerColor=paper),
        leadingIcon={ Icon(Icons.Rounded.Search,null,tint=soft) },
        trailingIcon={ if(query.isNotEmpty()) RoundIcon(Icons.Rounded.Close,"清空搜索"){ query="" } })
    Subtle("共 ${matches.size} 个结果，请选支持识图和联网搜索的模型。",Modifier.padding(21.dp,14.dp))
    val scroll=rememberLazyListState()
    LaunchedEffect(query) { scroll.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal=18.dp).clip(round(20)).background(paper),
        state=scroll,contentPadding=PaddingValues(vertical=5.dp)) {
        if(matches.isEmpty()) item {
            Text("没有匹配的模型",Modifier.padding(20.dp),color=soft)
        }
        items(matches,key={it}) { id ->
            val selected=id==chosen
            Row(Modifier.fillMaxWidth().clickable { onSelect(id) }.heightIn(min=60.dp)
                .padding(horizontal=16.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                Box(Modifier.size(32.dp).background(if(selected) mist else MaterialTheme.colorScheme.surfaceVariant,round(10)),
                    contentAlignment=Alignment.Center) {
                    Icon(Icons.Rounded.AutoAwesome,null,Modifier.size(16.dp),tint=if(selected) accent else soft)
                }
                Text(id,Modifier.weight(1f).padding(horizontal=11.dp),fontSize=15.sp,
                    fontWeight=if(selected) FontWeight.Bold else FontWeight.Medium,color=if(selected) accent else ink)
                if(selected) Icon(Icons.Rounded.CheckCircle,"当前模型",Modifier.size(21.dp),tint=accent)
            }
            if(id!=matches.last()) HorizontalDivider(Modifier.padding(start=59.dp,end=13.dp),color=line)
        }
    }
}

@Composable
internal fun SettingsScreen(a:Agent,connected:Boolean,form:ConnectionDraft) {
    val c=LocalContext.current
    val endpoint=if(form.proxy) form.custom.trim() else defaultEndpoint
    val saved=form.useSaved && a.access.token.isNotBlank() && endpoint==a.access.endpoint
    val key=if(saved) a.access.token else form.token.trim()
    val safeKey=key.isNotBlank() && key.length<=1024 && key.all { it.code in 33..126 } &&
        (!form.proxy || !key.startsWith("sk-"))
    val canFetch=safeKey && secureUrl(endpoint)
    var retry by remember { mutableIntStateOf(0) }
    var choosing by remember(key,endpoint,form.proxy) { mutableStateOf(false) }
    // Each request owns separate state. A slow old connection cannot overwrite the new list.
    var catalog by remember(key,endpoint,form.proxy,retry) {
        mutableStateOf<Catalog>(if(canFetch) Catalog.Loading else Catalog.Idle)
    }
    LaunchedEffect(key,endpoint,form.proxy,retry) {
        if(!canFetch) return@LaunchedEffect
        delay(600)
        catalog=try {
            val ids=ModelCatalog.list(key,endpoint)
            if(ids.isEmpty()) Catalog.Unavailable("当前账号没有返回可选模型。")
            else Catalog.Available(ids)
        } catch(e:CancellationException) {
            throw e
        } catch(e:ModelProblem) {
            Catalog.Unavailable(e.message.orEmpty(),e is ApiProblem && e.status==401)
        } catch(_:Exception) {
            Catalog.Unavailable("暂时无法获取模型列表，请检查连接。")
        }
    }
    val state=catalog
    val ids=(state as? Catalog.Available)?.ids.orEmpty()
    val model=form.model.trim()
    val selected=if(ids.contains(model)) model else null
    val modelValid=selected!=null || (state is Catalog.Unavailable && !state.unauthorized && model!=key && (key.length<12 || !model.contains(key)) &&
        model.matches(Regex("[^\\s\\p{Cc}\\p{Cf}]{1,512}")))
    val idle=a.mode==Mode.Idle && !a.credentialsBusy
    val scroll=rememberScrollState()
    val close:()->Unit={ if(!a.credentialsBusy) { if(choosing) choosing=false else a.panel=Panel.None } }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false,
        decorFitsSystemWindows=false)) {
        val focus=LocalFocusManager.current
        BackHandler(choosing) { choosing=false }
        Box(Modifier.fillMaxSize().background(ground).safeDrawingPadding().imePadding(),contentAlignment=Alignment.TopCenter) {
            Column(Modifier.widthIn(max=630.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().height(64.dp).padding(start=if(choosing)6.dp else 20.dp,end=8.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    if(choosing) RoundIcon(Icons.Rounded.ChevronLeft,"返回设置",close)
                    Text(if(choosing)"选择模型" else "连接与设置",Modifier.weight(1f),fontSize=22.sp,fontWeight=FontWeight.Bold,color=ink)
                    if(!choosing) RoundIcon(Icons.Rounded.Close,"关闭",close)
                }
                if(choosing) {
                    ModelPicker(ids,model) { id -> focus.clearFocus(); form.model=id; choosing=false }
                } else {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(horizontal=16.dp),
                        verticalArrangement=Arrangement.spacedBy(13.dp)) {
                        SettingsGroup {
                            Heading(Icons.Rounded.Key,"AI 连接") {
                                if(!form.proxy) Text("获取密钥 ↗",color=accent,fontSize=13.sp,
                                    modifier=Modifier.clip(round(8)).clickable {
                                        runCatching { c.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://platform.openai.com/api-keys"))) }
                                    }.padding(vertical=5.dp))
                            }
                            Segment(listOf("OpenAI 直连","个人后端"),if(form.proxy) "个人后端" else "OpenAI 直连") {
                                if(form.proxy!=(it=="个人后端")) {
                                    focus.clearFocus()
                                    form.token=""
                                    form.useSaved=false
                                    form.proxy=it=="个人后端"
                                    form.model=if(a.access.endpoint==(if(form.proxy) form.custom.trim() else defaultEndpoint))
                                        a.access.model else defaultModel
                                }
                            }
                            if(form.proxy) {
                                Field(form.custom,"HTTPS Responses 地址") { value ->
                                    if(form.custom!=value) {
                                        form.token=""
                                        form.useSaved=false
                                        form.custom=value
                                        form.model=if(value.trim()==a.access.endpoint) a.access.model else defaultModel
                                    }
                                }
                                if(form.custom.isNotBlank() && !secureUrl(endpoint))
                                    Subtle("请填写完整 HTTPS 地址，去掉用户信息、查询参数和片段。")
                                else Subtle("只填可信后端的令牌，勿填 OpenAI 密钥。")
                            }
                            OutlinedTextField(form.token,{ form.useSaved=false; form.token=it },modifier=Modifier.fillMaxWidth(),
                                label={ Text(when {
                                    saved && form.proxy -> "输入新令牌以替换"
                                    saved -> "输入新 API Key 以替换"
                                    form.proxy -> "后端访问令牌"
                                    else -> "OpenAI API Key"
                                }) },
                                singleLine=true,visualTransformation=PasswordVisualTransformation(),
                                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),
                                shape=round(14),colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=line),
                                trailingIcon={ if(form.token.isNotEmpty()) RoundIcon(Icons.Rounded.Cancel,"清空输入"){ form.token="" } })
                            if(key.isNotBlank() && !safeKey) Text(if(form.proxy && key.startsWith("sk-"))
                                "不能把 OpenAI 密钥交给自定义后端。" else "请检查凭据的长度和空格。",color=MaterialTheme.colorScheme.error,fontSize=13.sp)
                            if(saved) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Icon(Icons.Rounded.Lock,null,Modifier.size(16.dp),tint=accent)
                                    Text("已在本机加密保存",Modifier.padding(start=7.dp),color=accent,fontSize=13.sp)
                                }
                            } else {
                                Subtle(if(form.proxy)"填写后自动获取模型，应用时加密保存到本机。"
                                    else "填写后自动获取模型，应用时在本机加密保存。API 单独计费。")
                            }
                            if(a.savedConnection) {
                                TextButton(onClick={
                                    focus.clearFocus()
                                    form.token=""
                                    form.useSaved=false
                                    a.clearCredentials()
                                },enabled=idle) { Text("清除已保存的凭据") }
                            }
                        }
                        SettingsGroup {
                            Heading(Icons.Rounded.AutoAwesome,if(state is Catalog.Available) "可选模型 · ${ids.size} 个" else "比价模型") {
                                if(canFetch && state!=Catalog.Loading) {
                                    IconButton(onClick={ retry++ },modifier=Modifier.size(34.dp)) {
                                        Icon(Icons.Rounded.Refresh,"刷新模型",Modifier.size(20.dp),tint=accent)
                                    }
                                }
                            }
                            when(state) {
                                Catalog.Idle -> Subtle("填写有效的连接信息后，在这里选择模型。")
                                Catalog.Loading -> Row(verticalAlignment=Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(17.dp),strokeWidth=2.dp)
                                    Subtle("正在获取模型列表…",Modifier.padding(start=10.dp))
                                }
                                is Catalog.Unavailable -> {
                                    Row(verticalAlignment=Alignment.CenterVertically) {
                                        Subtle(state.reason,Modifier.weight(1f))
                                        TextButton(onClick={ retry++ }) { Text("重试") }
                                    }
                                    if(!state.unauthorized) {
                                        Field(form.model,"手动填写模型 ID") { form.model=it }
                                        Subtle("如后端未提供列表，可手动指定支持的模型。")
                                    }
                                }
                                is Catalog.Available -> {
                                    Row(Modifier.fillMaxWidth().clip(round(15)).background(mist)
                                        .semantics { contentDescription="选择模型" }.clickable { focus.clearFocus(); choosing=true }
                                        .heightIn(min=55.dp).padding(15.dp,10.dp),verticalAlignment=Alignment.CenterVertically) {
                                        Text(selected ?: "请选择模型",Modifier.weight(1f),color=accent,
                                            fontSize=16.sp,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                                        Icon(Icons.Rounded.ExpandMore,null,tint=accent)
                                    }
                                    Subtle("列表来自当前账号。比价需要模型支持识图、联网搜索和结构化输出。")
                                }
                            }
                        }
                        SettingsGroup {
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(end=10.dp)) {
                                    Heading(Icons.Rounded.Storefront,"前台核价")
                                    Spacer(Modifier.height(8.dp))
                                    Subtle(when {
                                        !a.useDevice -> "已关闭，仅检索公开报价和上传的图片"
                                        connected -> "已连接，公开报价不足时切换到商城"
                                        else -> "请在系统中开启「拾价 · 前台核价」"
                                    })
                                }
                                Switch(checked=a.useDevice,onCheckedChange={ if(it) a.panel=Panel.Permission else a.foreground(false) })
                            }
                            if(a.useDevice && !connected) TextButton(onClick={ a.panel=Panel.Permission }) { Text("前往系统授权") }
                            if(a.useDevice) CartPermission(a)
                            HorizontalDivider(color=line)
                            TextButton(onClick={ a.panel=Panel.Manual },enabled=idle) { Text("手动记录一条同款报价") }
                        }
                        Subtle("发送后，对话和图片会交给所选 AI 服务分析。商品链接会用于读取对应商城的公开页面。",Modifier.padding(horizontal=6.dp))
                        if(a.mode!=Mode.Idle) Subtle("调整连接前，请先结束当前任务。")
                        Spacer(Modifier.height(3.dp))
                    }
                    if(a.credentialError.isNotEmpty()) Text(a.credentialError,Modifier.fillMaxWidth().padding(18.dp,6.dp),
                        fontSize=14.sp,color=MaterialTheme.colorScheme.error)
                    val send=a.draft.isNotBlank() || a.image!=null
                    Button(onClick={
                        focus.clearFocus()
                        a.configure(Access(key,model,endpoint),send)
                    },enabled=idle && canFetch && modelValid,modifier=Modifier.fillMaxWidth()
                        .padding(horizontal=17.dp,vertical=12.dp).heightIn(min=52.dp),shape=round(17)) {
                        Text(if(send) "应用并发送" else "应用设置",fontWeight=FontWeight.SemiBold,fontSize=16.sp)
                    }
                }
            }
            if(a.credentialsBusy) {
                Box(Modifier.fillMaxSize().background(ground.copy(.65f)).clickable { },
                    contentAlignment=Alignment.Center) { CircularProgressIndicator() }
            }
        }
    }
}

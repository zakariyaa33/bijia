package cn.bijia.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.bijia.app.ai.OpenAi
import cn.bijia.app.device.*
import cn.bijia.app.offline.*
import cn.bijia.app.shop.ShopBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

data class Line(val text:String, val mine:Boolean = false, val image:String="")
data class Step(val label:String, val image:String="", val time:Long=System.currentTimeMillis())
data class Access(val token:String="", val model:String=defaultModel, val endpoint:String=defaultEndpoint,
                  val device:DeviceConfig?=null) {
    fun client() = OpenAi(token, model, endpoint)
    override fun toString() = "Access(redacted)"
}
enum class Mode { Idle, Planning, Web, Device, Side, Local, Download, Answer, Review }
enum class Panel { None, Models, LocalPermission, Settings, Permission, Fresh, Manual, Evidence, Progress, Detail, Verify }

class Agent internal constructor(app:Application, internal val modelStore:ModelStore):AndroidViewModel(app) {
    constructor(app:Application):this(app,ModelStore(app))
    private val prefs = app.getSharedPreferences("preferences",0)
    var access by mutableStateOf(Access(model=prefs.getString("model", defaultModel) ?: defaultModel,
        endpoint=prefs.getString("endpoint",defaultEndpoint) ?: defaultEndpoint))
        private set
    private val credentials=CredentialStore(app)
    private fun installedPacks()=modelPacks.filter { modelStore.bundled(it) || modelStore.installed(it) }.map { it.id }.toSet()
    internal var availablePacks by mutableStateOf(installedPacks())
        private set
    internal var selectedPack by mutableStateOf(
        modelPacks.firstOrNull { it.id==prefs.getString("local_pack",null) && it.id in availablePacks } ?: modelPacks.first())
        private set
    private var useBuiltIn by mutableStateOf(prefs.contains("local_pack"))
    internal val localMode get() = useBuiltIn || access.token.isBlank()
    internal var downloadPack by mutableStateOf<ModelPack?>(null)
        private set
    internal var downloadProgress by mutableFloatStateOf(0f)
        private set
    private var afterPermission:List<String>?=null
    var credentialsBusy by mutableStateOf(false)
        private set
    var savedConnection by mutableStateOf(credentials.exists())
        private set
    var credentialError by mutableStateOf("")
        private set
    var useDevice by mutableStateOf(prefs.getBoolean("foreground",false))
        private set
    var extras by mutableStateOf(false)
    var depth by mutableStateOf("智能")
    var lines = mutableStateListOf<Line>()
    val steps = mutableStateListOf<Step>()
    var draft by mutableStateOf("")
    var selected by mutableStateOf<Offer?>(null)
    var image by mutableStateOf<ByteArray?>(null)
    var enlarged by mutableStateOf("")
    var panel by mutableStateOf(Panel.None)
    var plan by mutableStateOf<Plan?>(null)
    var offers by mutableStateOf(listOf<Offer>())
    internal var reportSpec by mutableStateOf("")
    var mode by mutableStateOf(Mode.Idle)
    var paused by mutableStateOf(false)
    var busyImage by mutableStateOf(false)
    var notice by mutableStateOf("")
    var current by mutableStateOf("")
    var activePlatform by mutableStateOf("")
    var completed by mutableIntStateOf(0)
    var total by mutableIntStateOf(3)
    var lastFailed by mutableStateOf(false)
    var lastInput by mutableStateOf<Line?>(null)
    var seeingReport by mutableStateOf(false)
    var activeDepth by mutableStateOf("")
    var exhausted by mutableStateOf(false)
    var reportAfter by mutableIntStateOf(-1)
    private var inputImage:ByteArray? = null
    private var pending:Plan? = null
    private val shots = linkedMapOf<String, ByteArray>()
    private val gate = Mutex()
    private var work: Job? = null
    private var testedModel:DeviceConfig? = null
    private var photo: Job? = null
    private val busy get() = mode != Mode.Idle

    init {
        if(savedConnection) {
            credentialsBusy=true
            viewModelScope.launch {
                try {
                    val restored=withContext(Dispatchers.IO) { credentials.restore() }
                    if(restored!=null) {
                        access=restored
                        if(restored.device!=null) foreground(false)
                    } else savedConnection=false
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) {
                    credentialError="无法解密已保存的凭据。请重新填写，或清除后重试。"
                    notice=credentialError
                } finally { credentialsBusy=false }
            }
        }
        ShopBridge.onControl = { action ->
            when(action) {
                "pause", "back" -> pause()
                "resume" -> resume()
                "stop" -> stop()
            }
        }
    }

    fun configure(next:Access,sendAfterSave:Boolean) {
        if(credentialsBusy || busy) return
        credentialsBusy=true
        credentialError=""
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    credentials.save(next)
                    // Older releases stored only the endpoint and model in preferences.
                    prefs.edit().remove("endpoint").remove("model").apply()
                }
                if(access.endpoint!=next.endpoint || next.device!=null) foreground(false)
                if(next.device!=testedModel) testedModel=null
                prefs.edit().remove("local_pack").apply()
                useBuiltIn=false
                access=next
                savedConnection=true
                panel=Panel.None
                if(sendAfterSave) send() else notice="连接凭据已在本机加密保存"
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) {
                savedConnection=credentials.exists()
                credentialError="未能加密保存，请检查手机安全设置和存储空间后重试。"
            } finally { credentialsBusy=false }
        }
    }

    fun clearCredentials() {
        if(credentialsBusy || busy) return
        credentialsBusy=true
        credentialError=""
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    credentials.clear()
                    prefs.edit().remove("endpoint").remove("model").apply()
                }
                savedConnection=false
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) {
                savedConnection=credentials.exists()
                credentialError=if(savedConnection) "清除失败，请重试。" else "凭据文件已删除，系统密钥清理未完成。"
            } finally {
                testedModel=null
                access=access.copy(token="",device=null)
                credentialsBusy=false
            }
        }
    }

    fun foreground(on:Boolean) {
        if(on && access.device!=null) return
        useDevice = on
        prefs.edit().putBoolean("foreground",on).apply()
        if(!on) {
            extras=false
            if (mode==Mode.Device) stop()
        }
    }

    fun pick(uri:Uri) {
        photo?.cancel()
        photo=viewModelScope.launch {
            busyImage=true
            try {
                image=withContext(Dispatchers.IO) {
                    val src=ImageDecoder.createSource(getApplication<Application>().contentResolver,uri)
                    val b=ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        val s=info.size
                        require(s.width > 0 && s.height > 0 && maxOf(s.width,s.height) <= 40000)
                        val scale=minOf(1f,1800f/maxOf(s.width,s.height))
                        decoder.setTargetSize((s.width*scale).toInt().coerceAtLeast(1),(s.height*scale).toInt().coerceAtLeast(1))
                        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    try { ByteArrayOutputStream().use { out ->
                        check(b.compress(Bitmap.CompressFormat.JPEG,88,out))
                        out.toByteArray()
                    } } finally { b.recycle() }
                }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { notice="无法读取图片，请换一张图片重试" }
            finally { busyImage=false }
        }
    }

    fun evidence(id:String) = shots[id]
    fun showEvidence(id:String) {
        if (!shots.containsKey(id)) notice="这张图片已从会话缓存移除"
        else { enlarged=id; panel=Panel.Evidence }
    }
    private fun keep(bytes:ByteArray?):String {
        if(bytes==null) return ""
        val id=UUID.randomUUID().toString()
        shots[id]=bytes
        while(shots.size>32 || shots.values.sumOf { it.size.toLong() }>20_000_000L) {
            shots.remove(shots.keys.first())
        }
        return id
    }

    private fun log(label:String, shot:String="") {
        current=label
        if (steps.lastOrNull()?.label!=label || shot.isNotEmpty()) steps.add(Step(label,shot))
        if(steps.size>120) steps.removeAt(0)
    }
    private fun history() = lines.takeLast(20).joinToString("\n") {
        (if(it.mine) "用户 " else "助手 ") + it.text
    }.takeLast(7000)

    fun pause() {
        if (!busy || paused) return
        paused=true
        if(mode==Mode.Device) ShopBridge.pause()
    }
    fun resume() {
        if (!paused) return
        paused=false
        if(mode==Mode.Device) ShopBridge.resume()
    }
    private suspend fun checkpoint() {
        currentCoroutineContext().ensureActive()
        while(paused) delay(150)
    }
    private fun abort() {
        work?.cancel()
        if(mode==Mode.Device) {
            ShopBridge.cancel()
            ShopBridge.returnToApp()
        }
        mode=Mode.Idle
        paused=false
        activePlatform=""
    }
    fun stop() {
        if(!busy) return
        if(mode==Mode.Download) {
            abort()
            downloadPack=null
            notice="已暂停下载，再次点击下载即可继续。"
            return
        }
        abort()
        log("任务已停止")
        lines.add(Line("已停止。已找到的报价仍可查看，已领取的券或购物车变化请在商城内核对。"))
        if(offers.isNotEmpty()) reportAfter=lines.lastIndex
    }
    fun clear() {
        abort()
        photo?.cancel()
        plan=null; pending=null; lines.clear(); offers=emptyList(); steps.clear(); shots.clear()
        reportSpec=""
        image=null; inputImage=null; selected=null; draft=""; panel=Panel.None
        reportAfter=-1; lastFailed=false; lastInput=null; current=""; exhausted=false
        seeingReport=false; extras=false; notice=""
    }
    private fun runTask(initial:Mode, side:Boolean=false, block:suspend ()->Unit) {
        abort()
        lastFailed=false
        mode=initial
        current="准备中"
        work=viewModelScope.launch {
            try {
                gate.withLock {
                    checkpoint()
                    val owner=currentCoroutineContext().job
                    val task=if(side) PriceTaskService.begin(getApplication<Application>(),initial==Mode.Download) {
                        if(owner.isActive) stop()
                    } else null
                    try { block() } finally { task?.close() }
                }
            } catch (e:CancellationException) { throw e }
            catch(e:Exception) {
                if(isActive) {
                    val msg = e.message?.takeUnless(::containsSecret)?.take(190) ?: "连接失败，请核对网络和 AI 设置。"
                    if(initial==Mode.Download) {
                        notice=msg
                        return@launch
                    }
                    lines.add(Line(msg))
                    log(msg)
                    lastFailed=true
                }
            } finally {
                if (isActive) {
                    if(initial==Mode.Download) downloadPack=null
                    mode=Mode.Idle
                    activePlatform=""
                    paused=false
                }
            }
        }
    }

    private fun containsSecret(text:String):Boolean =
        Regex("""\bsk-[A-Za-z0-9_-]{15,}""").containsMatchIn(text) || screenTokenPattern.containsMatchIn(text) ||
            listOfNotNull(access.token,access.device?.cpmToken,access.device?.screenToken)
                .any { it.isNotEmpty() && (text.trim()==it || it.length>=8 && text.contains(it)) }

    private fun selectPack(pack:ModelPack) {
        selectedPack=pack
        useBuiltIn=true
        prefs.edit().putString("local_pack",pack.id).apply()
        panel=Panel.None
        notice="已切换到 ${pack.title}"
    }

    internal fun usePack(pack:ModelPack) {
        if(busy || pack !in modelPacks) return
        notice=""
        if(pack.id in availablePacks) {
            selectPack(pack)
            return
        }
        downloadPack=pack
        downloadProgress=0f
        runTask(Mode.Download,side=true) {
            current="下载 ${pack.title}"
            val owner=currentCoroutineContext().job
            modelStore.install(pack) { bytes ->
                if(owner.isActive) downloadProgress=(bytes.toFloat()/pack.bytes).coerceIn(0f,1f)
            }
            checkpoint()
            availablePacks=installedPacks()
            selectPack(pack)
        }
    }

    internal fun deletePack(pack:ModelPack) {
        if(busy || pack !in modelPacks || modelStore.bundled(pack)) return
        try {
            modelStore.remove(pack)
            availablePacks=installedPacks()
            if(selectedPack==pack) {
                selectedPack=modelPacks.first()
                if(useBuiltIn) prefs.edit().putString("local_pack",selectedPack.id).apply()
            }
            notice="已删除 ${pack.title}"
        } catch(e:IOException) { notice=e.message.orEmpty() }
    }

    private fun localReady(targets:List<String>?):Boolean {
        if(selectedPack.id !in availablePacks) { panel=Panel.Models; return false }
        if(access.device==null && !ShopBridge.connected.value) {
            afterPermission=targets
            panel=Panel.LocalPermission
            return false
        }
        return true
    }

    internal fun resumeAfterPermission() {
        if(panel!=Panel.LocalPermission || !ShopBridge.connected.value || busy) return
        panel=Panel.None
        val which=afterPermission
        afterPermission=null
        if(which==null) send() else verify(which)
    }

    fun send() {
        if (mode==Mode.Download || busyImage || (draft.isBlank() && image==null)) return
        if (containsSecret(draft)) {
            notice="请把密钥填入连接设置，勿通过聊天发送。"
            return
        }
        if(localMode && !localReady(null)) return
        val pic=image
        val text=draft.trim().ifBlank { "请识别这张图里的商品，确认规格并比价。" }
        draft=""; image=null
        if(busy) {
            abort()
            lines.add(Line("原任务已停止，将按新条件重新检查。"))
        }
        seeingReport=false
        val item = Line(text,true,keep(pic))
        lines.add(item)
        lastInput=item
        if (pic!=null || pending==null) inputImage=pic
        val previousPlan=pending ?: plan
        val previousResult=offers
        val device=access.device
        if(localMode) {
            val question=if(pic!=null && text=="请识别这张图里的商品，确认规格并比价。") "" else text
            runLocal(question,pic,platforms.keys.toList(),null)
            return
        }
        runTask(Mode.Planning,side=device!=null) {
            val ai=access.client()
            log(if(inputImage!=null)"正在识别商品和规格" else "正在理解你的要求")
            val context = if(previousPlan!=null) "已有需求 "+previousPlan+"，已有报价 "+previousResult.size+" 条。\n" else ""
            val h=context+history()
            val next=ai.plan(h,inputImage,compareVariants=device!=null)
            checkpoint()
            if (next.intent=="answer" && previousResult.isNotEmpty()) {
                mode=Mode.Answer; log("正在核对报告与优惠条件")
                val reply=ai.answer(h, previousResult)
                checkpoint()
                lines.add(Line(reply)); return@runTask
            }
            if (next.question.isNotBlank() || next.query.isBlank()) {
                pending=next
                lines.add(Line(next.question.ifBlank { "可以补充一下具体型号、规格和购买数量吗？" }))
                return@runTask
            }
            plan=next
            pending=null
            offers=emptyList(); reportSpec=""; reportAfter=-1; exhausted=false; steps.clear()
            activeDepth=if(depth=="智能") next.depth else depth
            lines.add(Line(listOf(next.query,next.spec,next.constraints).filter(String::isNotBlank).distinct().joinToString(" · ")))
            inputImage?.let { b ->
                log("检查图片中是否有同款报价")
                attempt("图片") {
                    val id=keep(b)
                    val found=ai.extract(next,"","",b,"用户截图")
                    checkpoint()
                    offers=mergeOffers(offers,found.map { it.copy(evidence=id,verified=false) })
                }
            }
            inputImage=null
            if(device!=null) {
                collectOnDevice(device,ai,next,platforms.keys.toList())
                return@runTask
            }
            mode=Mode.Web; completed=0; total=platforms.size
            log("检索淘宝、京东、拼多多公开报价")
            coroutineScope {
                platforms.keys.map { platform ->
                    launch {
                        attempt(platform) {
                            checkpoint()
                            val items=ai.search(next,platform,activeDepth)
                            checkpoint()
                            offers=mergeOffers(offers,items.map { it.copy(verified=false) })
                            log(platform+" · "+if(items.isEmpty()) "未找到有来源的公开报价" else "找到 ${items.size} 条公开报价")
                        }
                        completed++
                    }
                }.joinAll()
            }
            checkpoint()
            // Public listings never prove a signed-in subtotal, even with an advertised coupon.
            val missing=platforms.keys.filter { platform -> offers.none { it.platform==platform && it.verified } }
            if(useDevice && ShopBridge.connected.value && missing.isNotEmpty()) {
                scan(ai,next,missing)
            } else if (missing.isNotEmpty()) log("个人结算价尚未核对，可开启前台核价")
            summarize()
        }
    }
    fun supplement() {
        val p=plan ?: return
        val pic=image ?: return
        if (busy) return
        if(access.token.isBlank()) { panel=Panel.Settings; return }
        val ref=keep(pic)
        lines.add(Line("补充同款报价",true,ref))
        image=null; seeingReport=false
        runTask(Mode.Review) {
            log("从截图补充同款报价",ref)
            val found=access.client().extract(p,"","",pic,"用户截图")
            checkpoint()
            val before=offers.size
            offers=mergeOffers(offers,found.map { it.copy(evidence=ref,verified=false) })
            val message=if(offers.size==before) "没有新增报价，请核对截图里是否能看清平台、商品、规格和价格。"
                else "从截图补充了 ${offers.size-before} 条参考报价。"
            lines.add(Line(message)); reportAfter=lines.lastIndex
            log(message,ref)
        }
    }

    private suspend fun attempt(label:String, block:suspend ()->Unit) {
        try { block() }
        catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            checkpoint()
            val msg=e.message?.takeUnless(::containsSecret)?.take(140) ?: "暂时无法读取"
            log("$label · $msg")
        }
    }
    fun retry() {
        lastInput?.let { last ->
            draft=last.text; image=shots[last.image]
            lastFailed=false
        }
    }
    fun verify(which:List<String>) {
        val p=plan?.takeIf { it.query.isNotBlank() && it.question.isEmpty() } ?: return
        if(localMode) {
            if(!busy && localReady(which)) runLocal("",null,which,p)
            return
        }
        if(access.token.isBlank()) { panel=Panel.Settings; return }
        access.device?.let { config ->
            panel=Panel.None; seeingReport=false
            runTask(Mode.Side,side=true) {
                activeDepth=if(depth=="智能") p.depth else depth
                collectOnDevice(config,access.client(),p,which)
            }
            return
        }
        if(!useDevice || !ShopBridge.connected.value) { panel=Panel.Permission; return }
        panel=Panel.None; seeingReport=false
        runTask(Mode.Device) {
            activeDepth=if(depth=="智能") p.depth else depth
            scan(access.client(),p,which)
            summarize()
        }
    }
    private fun runLocal(text:String,picture:ByteArray?,targets:List<String>,existing:Plan?) {
        val pack=selectedPack
        val side=access.device
        val cloud=access.takeIf { it.token.isNotBlank() }?.client()
        inputImage=null
        panel=Panel.None
        seeingReport=false
        runTask(Mode.Local,side=true) {
            if(existing==null) {
                offers=emptyList(); reportSpec=""; reportAfter=-1; exhausted=false; steps.clear()
                plan=null; pending=null
            }
            if(!modelStore.installed(pack)) {
                check(modelStore.bundled(pack)) { "请重新选择模型。" }
                log("首次准备内置模型")
                modelStore.install(pack) { done -> current="首次准备内置模型 · ${done*100/pack.bytes}%" }
            }
            checkpoint()
            val model=OnPhoneModel(pack,modelStore)
            val planner=LocalPlanner(model::infer)
            var foregroundActive=false
            try {
                log("理解商品需求 · ${pack.title}")
                val p=existing ?: cloud?.plan(history(),picture,compareVariants=true) ?: planner.plan(text,picture)
                checkpoint()
                if(p.query.isBlank() || p.question.isNotBlank()) {
                    lines.add(Line(p.question.ifBlank { "请补充商品名或型号。" }))
                    return@runTask
                }
                plan=p
                activeDepth=if(depth=="智能") p.depth else depth
                lines.add(Line(listOf(p.query,p.spec,p.constraints).filter(String::isNotBlank).distinct().joinToString(" · ")))
                val refreshed=mutableSetOf<String>()
                val runner=DeviceRun({
                    if(side!=null) VScreenClient(side) else ShopBridge.foregroundScreen().also { foregroundActive=true }
                },model::infer,{ request,items ->
                    cloud?.recheck(request,items) ?: planner.recheck(request,items)
                },::checkpoint,{ log(it) },{ offer,jpeg ->
                    val source=if(side==null) LOCAL_SOURCE else DEVICE_SOURCE
                    val saved=offer.copy(source=source,evidence=if(jpeg.isEmpty()) "" else keep(jpeg))
                    if(refreshed.add(offer.platform)) {
                        offers=offers.filterNot { it.source==source && it.platform==offer.platform }
                    }
                    offers=mergeOffers(offers,listOf(saved))
                    saved
                })
                val listings=runner.collect(p,targets,activeDepth)
                checkpoint()
                if(foregroundActive) { foregroundActive=false; ShopBridge.returnAfterSearch() }
                if(cloud!=null && listings.any { it.offers.isNotEmpty() }) {
                    attempt("分组分析") {
                        val summary=cloud.finalReview(p,listings)
                        checkpoint()
                        if(summary.isNotBlank()) lines.add(Line(summary))
                    }
                }
                summarize()
            } catch(e:ScreenInterrupted) {
                foregroundActive=false
                lines.add(Line(e.message.orEmpty()))
                if(offers.isNotEmpty()) reportAfter=lines.lastIndex
            } finally {
                if(foregroundActive) ShopBridge.returnAfterSearch()
                model.close()
            }
        }
    }

    private suspend fun collectOnDevice(config:DeviceConfig,ai:OpenAi,p:Plan,targets:List<String>) {
        mode=Mode.Side
        val local=CpmClient(config)
        log("检查本机视觉模型 · ${config.model.title}")
        try {
            if(testedModel!=config) {
                local.probe()
                checkpoint()
                testedModel=config
            } else local.ready()
        }
        catch(e:CancellationException) { throw e }
        catch(e:LocalModelProblem) { testedModel=null; throw e }
        catch(_:Exception) {
            testedModel=null
            error("无法使用${config.model.title}，请在副屏设置测试本机模型，检查服务、视觉组件与密钥。")
        }
        checkpoint()
        val refreshed=mutableSetOf<String>()
        val run=DeviceRun({ VScreenClient(config) },local::infer,ai::recheck,::checkpoint,
            { note -> log(note) },{ offer,jpeg ->
                val saved=offer.copy(evidence=keep(jpeg))
                if(refreshed.add(offer.platform)) {
                    offers=offers.filterNot { it.source==DEVICE_SOURCE && it.platform==offer.platform }
                }
                offers=mergeOffers(offers,listOf(saved))
                saved
            })
        val listings=try { run.collect(p,targets,activeDepth) }
        catch(e:IOException) {
            if(e is LocalModelProblem) testedModel=null
            checkpoint()
            lines.add(Line(e.message ?: "已停止副屏核价。"))
            if(offers.isNotEmpty()) reportAfter=lines.lastIndex
            log(lines.last().text)
            return
        }
        checkpoint()
        if(listings.any { it.offers.isNotEmpty() }) {
            log("GPT 正在按规格汇总副屏报价")
            attempt("分组分析") {
                val summary=ai.finalReview(p,listings)
                checkpoint()
                if(summary.isNotBlank()) lines.add(Line(summary))
            }
        }
        summarize()
    }
    private suspend fun scan(ai:OpenAi, p:Plan, targets:List<String>) {
        mode=Mode.Device; total=targets.size; completed=0
        try {
            for (platform in targets) {
                checkpoint()
                activePlatform=platform
                log("前台核对 · $platform")
                attempt(platform) {
                    ShopBridge.scan(platform,p.query,activeDepth,extras,{ log("$platform · $it") }) { cap ->
                        checkpoint()
                        val id=keep(cap.jpeg)
                        log("$platform · 分析${cap.stage}",id)
                        attempt(platform) {
                            val found=ai.extract(p,platform,cap.text,cap.jpeg,cap.stage)
                            checkpoint()
                            val good=found.filter { it.platform==platform }.map {
                                it.copy(evidence=id,verified=it.verified && cap.stage=="确认订单")
                            }
                            offers=mergeOffers(offers,good)
                            log("$platform · ${cap.stage}匹配 ${good.size} 条",id)
                        }
                    }
                }
                completed++
            }
        } finally {
            if(currentCoroutineContext().isActive) ShopBridge.returnToApp()
        }
    }
    private fun summarize() {
        exhausted=true
        val count=offers.count { it.verified }
        val covered=offers.map { it.platform }.distinct().size
        val summary=when {
            offers.isEmpty() && mode==Mode.Local -> "本轮未取得能核对的报价。请查看执行记录，检查商城是否已安装、已登录以及是否能读取商品详情。"
            offers.isEmpty() && mode==Mode.Side -> "本轮未取得可核对的副屏报价。请查看执行记录，检查商城登录、Shizuku 授权和本机服务。"
            offers.isEmpty() -> "暂时没有找到能核对来源的同款报价。可查看执行记录、尝试前台核价，或发一张商品详情截图。"
            count==0 -> "找到 $covered 个平台的 ${offers.size} 条报价。尚未核实个人结算金额，以下价格仅供参考。"
            else -> "共 ${offers.size} 条报价，其中 $count 条已核对订单确认页。点击报价可查看优惠条件和依据。"
        }
        lines.add(Line(summary))
        reportAfter=lines.lastIndex
        log("本轮结束 · ${offers.size} 条报价")
    }
    fun record(o:Offer) {
        if(plan==null) plan=Plan(o.title,o.spec)
        offers=mergeOffers(offers,listOf(o))
        lines.add(Line("已记录${o.platform}报价 ${money(o.price)}，仅供参考。"))
        exhausted=true; reportAfter=lines.lastIndex; panel=Panel.None
    }
    override fun onCleared() {
        ShopBridge.onControl=null
        abort()
        shots.clear()
        super.onCleared()
    }
}

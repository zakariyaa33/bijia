package cn.bijia.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.bijia.app.ai.OpenAi
import cn.bijia.app.shop.ShopBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.util.UUID

data class Line(val text:String, val mine:Boolean = false, val image:String="")
data class Step(val label:String, val image:String="", val time:Long=System.currentTimeMillis())
data class Access(val token:String="", val model:String=defaultModel, val endpoint:String=defaultEndpoint) {
    fun client() = OpenAi(token, model, endpoint)
    override fun toString() = "Access(redacted)"
}
enum class Mode { Idle, Planning, Web, Device, Answer, Review }
enum class Panel { None, Settings, Permission, Fresh, Manual, Evidence, Progress, Detail, Verify }

class Agent(app:Application):AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("preferences",0)
    var access by mutableStateOf(Access(model=prefs.getString("model", defaultModel) ?: defaultModel,
        endpoint=prefs.getString("endpoint",defaultEndpoint) ?: defaultEndpoint))
        private set
    private val credentials=CredentialStore(app)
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
    private var photo: Job? = null
    private val busy get() = mode != Mode.Idle

    init {
        if(savedConnection) {
            credentialsBusy=true
            viewModelScope.launch {
                try {
                    val restored=withContext(Dispatchers.IO) { credentials.restore() }
                    if(restored!=null) access=restored else savedConnection=false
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
                if(access.endpoint!=next.endpoint) foreground(false)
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
                access=access.copy(token="")
                credentialsBusy=false
            }
        }
    }

    fun foreground(on:Boolean) {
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
        abort()
        log("任务已停止")
        lines.add(Line("已停止。已找到的报价仍可查看，已领取的券或购物车变化请在商城内核对。"))
        if(offers.isNotEmpty()) reportAfter=lines.lastIndex
    }
    fun clear() {
        abort()
        photo?.cancel()
        plan=null; pending=null; lines.clear(); offers=emptyList(); steps.clear(); shots.clear()
        image=null; inputImage=null; selected=null; draft=""; panel=Panel.None
        reportAfter=-1; lastFailed=false; lastInput=null; current=""; exhausted=false
        seeingReport=false; extras=false; notice=""
    }
    private fun runTask(initial:Mode, block:suspend ()->Unit) {
        abort()
        lastFailed=false
        mode=initial
        current="准备中"
        work=viewModelScope.launch {
            try {
                gate.withLock { checkpoint(); block() }
            } catch (e:CancellationException) { throw e }
            catch(e:Exception) {
                if(isActive) {
                    val msg = e.message?.take(190)?.takeIf { access.token.isEmpty() || !it.contains(access.token) } ?: "连接失败，请核对网络和 AI 设置。"
                    lines.add(Line(msg))
                    log(msg)
                    lastFailed=true
                }
            } finally {
                if (isActive) {
                    mode=Mode.Idle
                    activePlatform=""
                    paused=false
                }
            }
        }
    }

    fun send() {
        if (busyImage || (draft.isBlank() && image==null)) return
        if (Regex("""\bsk-[A-Za-z0-9_-]{15,}""").containsMatchIn(draft)) {
            notice="请把密钥填入连接设置，勿通过聊天发送。"
            return
        }
        if(access.token.isBlank()) { panel=Panel.Settings; return }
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
        runTask(Mode.Planning) {
            val ai=access.client()
            log(if(inputImage!=null)"正在识别商品和规格" else "正在理解你的要求")
            val context = if(previousPlan!=null) "已有需求 "+previousPlan+"，已有报价 "+previousResult.size+" 条。\n" else ""
            val h=context+history()
            val next=ai.plan(h,inputImage)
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
            offers=emptyList(); reportAfter=-1; exhausted=false; steps.clear()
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
            val msg=e.message?.take(140)?.takeUnless { access.token.isNotEmpty() && it.contains(access.token) } ?: "暂时无法读取"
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
        if(access.token.isBlank()) { panel=Panel.Settings; return }
        if(!useDevice || !ShopBridge.connected.value) { panel=Panel.Permission; return }
        panel=Panel.None; seeingReport=false
        runTask(Mode.Device) {
            activeDepth=if(depth=="智能") p.depth else depth
            scan(access.client(),p,which)
            summarize()
        }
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

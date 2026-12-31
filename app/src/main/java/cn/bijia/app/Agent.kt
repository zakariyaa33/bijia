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
import cn.bijia.app.shop.MallDisplayScreen
import cn.bijia.app.display.DisplaySession
import cn.bijia.app.display.BuiltInLink
import cn.bijia.app.display.LinkIdentity
import cn.bijia.app.display.PairingReply
import cn.bijia.app.display.PairingProgress
import cn.bijia.app.display.PairResult
import cn.bijia.app.display.validPairCode
import cn.bijia.app.ai.reviewable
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
    fun client(onReceipt:(String)->Unit={}) = OpenAi(token, model, endpoint, onReceipt)
    override fun toString() = "Access(redacted)"
}
enum class Mode { Idle, Planning, Device, Download, Answer, Review }
enum class Panel { None, Models, LocalPermission, Settings, Cloud, Fresh, Manual, Evidence, Progress, Detail, Verify }

class Agent internal constructor(app:Application, internal val modelStore:ModelStore,
    private val displayProbe:(Application)->DisplayStatus = ::displayAccess):AndroidViewModel(app) {
    constructor(app:Application):this(app,ModelStore(app))
    private val prefs = app.getSharedPreferences("preferences",0)
    private val link=BuiltInLink(app) { refreshDisplayStatus() }
    private var connectionJob:Job?=null
    private var linkIdle:Job?=null
    private var pairedIdentity by mutableStateOf(LinkIdentity.paired(prefs))
    private var builtInRestricted=false
    internal val hasPairing get()=pairedIdentity!=null
    internal var displayMessage by mutableStateOf("")
        private set
    internal var displayStatus by mutableStateOf(probeDisplay())
        private set
    private val displayEvents = DisplayAccess(::refreshDisplayStatus)
    internal var savedAccess by mutableStateOf(Access(model=prefs.getString("model", defaultModel) ?: defaultModel,
        endpoint=prefs.getString("endpoint",defaultEndpoint) ?: defaultEndpoint))
        private set
    // Older records may contain unrelated localhost service credentials.
    // Only the GPT connection is ever used for a request.
    val access:Access get() = savedAccess.copy(device=null)
    private val credentials=CredentialStore(app)
    private fun installedPacks()=modelPacks.filter { modelStore.bundled(it) || modelStore.installed(it) }.map { it.id }.toSet()
    internal var availablePacks by mutableStateOf(installedPacks())
        private set
    private val initialPack=prefs.getString("local_pack",null)
    internal var selectedPack by mutableStateOf(
        modelPacks.firstOrNull { it.id==initialPack && it.id in availablePacks } ?: modelPacks.first())
        private set
    internal var downloadPack by mutableStateOf<ModelPack?>(null)
        private set
    internal var downloadProgress by mutableFloatStateOf(0f)
        private set
    private sealed interface PendingAction {
        data class Send(val text:String,val picture:ByteArray?):PendingAction
        data class Verify(val targets:List<String>):PendingAction
    }
    private var afterPermission by mutableStateOf<PendingAction?>(null)
    internal val sendAfterSave get() = afterPermission!=null
    var credentialsBusy by mutableStateOf(false)
        private set
    var savedConnection by mutableStateOf(credentials.exists())
        private set
    var credentialError by mutableStateOf("")
        private set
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
    internal var reviewed by mutableStateOf<cn.bijia.app.ai.ReviewedOffers?>(null)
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
    private var afterRelease:Job? = null
    private var photo: Job? = null
    private val busy get() = mode != Mode.Idle

    init {
        if(savedConnection) {
            credentialsBusy=true
            viewModelScope.launch {
                try {
                    val restored=withContext(Dispatchers.IO) { credentials.restore() }
                    if(restored!=null) {
                        savedAccess=restored
                    } else savedConnection=false
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) {
                    credentialError="无法读取已保存的 GPT 连接，请重新设置。"
                } finally { credentialsBusy=false }
            }
        }
    }

    fun configure(next:Access,sendAfterSave:Boolean) {
        require(next.device==null) { "请仅设置 GPT 连接。" }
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
                savedAccess=next
                savedConnection=true
                panel=Panel.None
                credentialsBusy=false
                if(sendAfterSave) resumePending() else notice="连接凭据已在本机加密保存"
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
                savedAccess=savedAccess.copy(token="",device=null)
                credentialsBusy=false
            }
        }
    }

    private fun probeDisplay():DisplayStatus {
        if(connectionJob?.isActive==true) return DisplayStatus.Connecting
        if(link.connected) return DisplayStatus.BuiltIn
        val other=displayProbe(getApplication())
        if(other==DisplayStatus.Unsupported || other==DisplayStatus.Ready) return other
        if(builtInRestricted || other==DisplayStatus.Restricted) return DisplayStatus.Restricted
        return if(hasPairing) DisplayStatus.Paired else other
    }

    internal fun refreshDisplayStatus() {
        val previous=displayStatus
        displayStatus=probeDisplay()
        if(mode==Mode.Device && (!displayStatus.usable || displayStatus!=previous)) {
            stop()
            notice="副屏权限已断开，本轮已停止。"
        }
    }

    internal fun openWirelessSettings(activity:android.app.Activity,split:Boolean=false) {
        if(panel!=Panel.LocalPermission || busy || connectionJob?.isActive==true) return
        displayMessage=""
        if(hasPairing || split) PairingReply.cancel(getApplication())
        else if(!PairingReply.show(activity.applicationContext) { pairDisplay(it,fromReply=true) }) {
            displayMessage="配对通知未发出。请开启通知，或选择分屏打开设置。"
            return
        }
        if(!PairingReply.openSettings(activity,split))
            displayMessage="请从手机设置进入开发者选项，打开无线调试。"
    }

    internal fun pairDisplay(code:String,fromReply:Boolean=false) {
        if(panel!=Panel.LocalPermission || busy || connectionJob?.isActive==true) return
        if(!validPairCode(code)) {
            displayMessage="配对码应为 6 位数字，请重新输入。"
            if(fromReply) PairingReply.feedback(getApplication(),"请回到拾价重新配对",displayMessage)
            return
        }
        startLink(code,fromReply)
    }
    internal fun reconnectDisplay() = startLink(null)

    internal fun retryDisplayProbe() {
        if(builtInRestricted && hasPairing) reconnectDisplay() else refreshDisplayStatus()
    }

    private fun startLink(code:String?,fromReply:Boolean=false) {
        if(panel!=Panel.LocalPermission || busy || connectionJob?.isActive==true) return
        if((code==null)!=hasPairing) return
        builtInRestricted=false
        link.disconnect()
        PairingReply.cancel(getApplication())
        linkIdle?.cancel()
        displayStatus=DisplayStatus.Connecting
        displayMessage=if(code!=null) "正在与这台手机配对。" else "正在恢复本机连接。"
        if(fromReply) {
            PairingReply.feedback(getApplication(),"拾价正在配对","请保持系统配对窗口打开，等待结果。",finished=false)
            PairingProgress.begin(getApplication())
        }
        connectionJob=viewModelScope.launch {
            var result:DisplayStatus?=null
            try {
                if(code!=null) {
                    val pairing=link.pair(code)
                    if(pairing!=PairResult.Paired) {
                        displayMessage=pairing.message
                        return@launch
                    }
                    LinkIdentity.rememberPairing(prefs)
                    pairedIdentity=LinkIdentity.Current
                    displayMessage="已配对，正在检查独立副屏。"
                    if(fromReply) PairingReply.feedback(getApplication(),"拾价已配对","正在检查独立副屏。",finished=false)
                }
                when(link.connect(checkNotNull(pairedIdentity))) {
                    1 -> {
                        displayMessage=""
                        result=DisplayStatus.BuiltIn
                        linkIdle=viewModelScope.launch {
                            delay(180_000)
                            while(mode==Mode.Device || mode==Mode.Planning) delay(1500)
                            link.disconnect()
                            refreshDisplayStatus()
                        }
                    }
                    -1 -> {
                        builtInRestricted=true
                        displayMessage="系统拒绝创建独立副屏，请检查设备限制。"
                        result=DisplayStatus.Restricted
                    }
                    -2 -> displayMessage="配对成功，但系统未能启动副屏。请检查系统的副屏限制。"
                    -3 -> displayMessage="已保存配对，未发现无线调试服务。请确认 Wi-Fi 和无线调试已开启，再点「重新连接」。"
                    -4 -> displayMessage="无法读取本机配对凭据。请解锁手机重试，仍失败时再忘记配对。"
                    -5 -> displayMessage="系统要求重新授权。请忘记配对后重新获取配对码。"
                    -6 -> displayMessage=if(pairedIdentity==LinkIdentity.Legacy)
                        "旧配对凭据无法完成安全连接。请点「断开并忘记配对」，再用新码配对。"
                        else "已配对，但重连时加密握手失败（C1）。请保持无线调试开启，稍后重连。"
                    else -> displayMessage="未连上本机。请检查无线调试是否开启。若已在系统移除配对，请先忘记配对再重新连接。"
                }
            } catch(e:CancellationException) { throw e }
            catch(e:ScreenInterrupted) { displayMessage=e.message ?: "本机连接已断开。" }
            catch(_:Exception) { displayMessage="本机连接未完成，请确认已开启无线调试后再试。" }
            finally {
                if(fromReply) PairingProgress.finish()
                if(result!=DisplayStatus.BuiltIn) link.disconnect()
                connectionJob=null
                displayStatus=result ?: probeDisplay()
                if(fromReply && isActive && panel==Panel.LocalPermission) {
                    if(result==DisplayStatus.BuiltIn)
                        PairingReply.feedback(getApplication(),"拾价副屏已连接","点此返回拾价继续。")
                    else PairingReply.feedback(getApplication(),
                        if(hasPairing) "拾价已配对，副屏未连接" else "拾价配对未完成",displayMessage)
                }
            }
        }
    }

    internal fun forgetDisplay() {
        if(busy || connectionJob?.isActive==true) return
        afterPermission=null
        linkIdle?.cancel()
        PairingReply.cancel(getApplication())
        link.disconnect()
        displayStatus=DisplayStatus.Connecting
        connectionJob=viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { LinkIdentity.forget(prefs) }
                pairedIdentity=null
                builtInRestricted=false
                displayMessage="本机记录已清除。可在无线调试中移除 Shijia，撤销系统配对。"
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { displayMessage="本机记录清除失败，请在无线调试中撤销配对。" }
            finally { connectionJob=null; refreshDisplayStatus() }
        }
    }

    internal fun requestDisplayAccess() {
        refreshDisplayStatus()
        if(displayStatus!=DisplayStatus.Denied) return
        try { displayEvents.request() }
        catch(_:RuntimeException) { notice="无法获取副屏权限，请在 Shizuku 中检查拾价的授权。" }
    }

    internal fun showPermissions() {
        afterPermission=null
        refreshDisplayStatus()
        panel=Panel.LocalPermission
    }

    internal fun dismissPermissions() {
        PairingReply.cancel(getApplication())
        connectionJob?.cancel()
        afterPermission=null
        panel=Panel.None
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
        if(steps.size>240) steps.removeAt(0)
    }
    private fun history() = lines.takeLast(20).joinToString("\n") {
        (if(it.mine) "用户 " else "助手 ") + it.text
    }.takeLast(7000)

    fun pause() {
        if (!busy || paused) return
        paused=true
    }
    fun resume() {
        if (!paused) return
        paused=false
    }
    private suspend fun checkpoint() {
        currentCoroutineContext().ensureActive()
        while(paused) delay(150)
    }
    private fun abort() {
        afterRelease?.cancel()
        afterRelease=null
        work?.cancel()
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
        lines.add(Line("已停止。已找到的报价仍可查看。"))
        if(offers.isNotEmpty()) reportAfter=lines.lastIndex
    }
    fun clear() {
        abort()
        photo?.cancel()
        plan=null; pending=null; lines.clear(); offers=emptyList(); steps.clear(); shots.clear()
        reportSpec=""; reviewed=null
        image=null; inputImage=null; selected=null; draft=""; panel=Panel.None
        reportAfter=-1; lastFailed=false; lastInput=null; current=""; exhausted=false
        seeingReport=false; afterPermission=null; notice=""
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
                    val msg = e.message?.takeUnless(::containsSecret)?.take(190)
                        ?: "这次没能完成操作，请核对网络和授权后重试。"
                    if(initial==Mode.Download) {
                        notice=msg
                        return@launch
                    }
                    lines.add(Line(msg))
                    log(msg)
                    if(offers.isNotEmpty()) reportAfter=lines.lastIndex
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
            listOfNotNull(savedAccess.token,savedAccess.device?.cpmToken,savedAccess.device?.screenToken)
                .any { it.isNotEmpty() && (text.trim()==it || it.length>=8 && text.contains(it)) }

    private fun selectPack(pack:ModelPack) {
        selectedPack=pack
        prefs.edit().putString("local_pack",pack.id).apply()
        panel=Panel.None
        notice="已切换到 ${pack.title}"
    }

    internal fun usePack(pack:ModelPack) {
        if(busy || credentialsBusy || pack !in modelPacks) return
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
                prefs.edit().putString("local_pack",selectedPack.id).apply()
            }
            notice="已删除 ${pack.title}"
        } catch(e:IOException) { notice=e.message.orEmpty() }
    }

    private fun ready(action:PendingAction):Boolean {
        refreshDisplayStatus()
        if(displayStatus==DisplayStatus.Unsupported || displayStatus==DisplayStatus.Restricted) {
            afterPermission=null
            panel=Panel.LocalPermission
            return false
        }
        if(access.token.isBlank()) {
            afterPermission=action
            panel=Panel.Cloud
            return false
        }
        if(selectedPack.id !in availablePacks) { panel=Panel.Models; return false }
        if(!displayStatus.usable || !ShopBridge.connected.value) {
            afterPermission=action
            panel=Panel.LocalPermission
            if(displayStatus==DisplayStatus.Paired) reconnectDisplay()
            return false
        }
        afterPermission=null
        panel=Panel.None
        return true
    }

    internal fun resumeAfterPermission() {
        if(panel!=Panel.LocalPermission || !ShopBridge.connected.value ||
            !displayStatus.usable || busy) return
        resumePending()
    }

    private fun resumePending() {
        val next=afterPermission ?: return
        dismissPermissions()
        dispatchPending(next)
    }

    private fun dispatchPending(next:PendingAction) {
        when(next) {
            is PendingAction.Send -> if(next.text==draft && next.picture===image) send()
            is PendingAction.Verify -> verify(next.targets)
        }
    }

    // A cancelled visit still owns the display until its non-cancellable cleanup finishes.
    // Re-check permissions only after that job has dropped its connection.
    private fun awaitingRelease(next:PendingAction):Boolean {
        val old=work?.takeUnless { it.isCompleted } ?: return false
        afterRelease?.cancel()
        val from=panel
        afterRelease=viewModelScope.launch {
            old.join()
            afterRelease=null
            if(!busy && panel==from) dispatchPending(next)
        }
        return true
    }

    fun send() {
        if (credentialsBusy || mode==Mode.Download || busyImage || (draft.isBlank() && image==null)) return
        if (containsSecret(draft)) {
            notice="请勿在聊天中发送密钥。"
            return
        }
        if(busy) {
            abort()
            lines.add(Line("原任务已停止，将按新条件重新检查。"))
        }
        val next=PendingAction.Send(draft,image)
        if(awaitingRelease(next) || !ready(next)) return
        val pic=image
        val text=draft.trim().ifBlank { "请识别这张图里的商品，确认规格并比价。" }
        draft=""; image=null
        seeingReport=false
        val item = Line(text,true,keep(pic))
        lines.add(item)
        lastInput=item
        if (pic!=null || pending==null) inputImage=pic
        val previousPlan=pending ?: plan
        val previousResult=offers
        runTask(Mode.Planning,side=true) {
            steps.clear()
            val ai=access.client { log(it) }
            log(if(inputImage!=null)"正在识别商品和规格" else "正在理解你的要求")
            val context = if(previousPlan!=null) "已有需求 "+previousPlan+"，已有报价 "+previousResult.size+" 条。\n" else ""
            val h=context+history()
            val next=ai.plan(h,inputImage,compareVariants=true)
            checkpoint()
            if (next.intent=="answer" && previousResult.isNotEmpty()) {
                mode=Mode.Answer; log("正在核对报告与优惠条件")
                val reply=ai.answer(h, previousResult.mapNotNull { it.reviewable() })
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
            offers=emptyList(); reportSpec=""; reviewed=null; reportAfter=-1; exhausted=false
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
            runGuided(ai,next,platforms.keys.toList())
        }
    }

    fun supplement() {
        val p=plan ?: return
        val pic=image ?: return
        if (busy) return
        if(access.token.isBlank()) { panel=Panel.Cloud; return }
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
        val targets=which.distinct().filter { it in platforms }
        val next=PendingAction.Verify(targets)
        if(busy || credentialsBusy || targets.isEmpty() || awaitingRelease(next) || !ready(next)) return
        seeingReport=false
        runTask(Mode.Device,side=true) {
            activeDepth=if(depth=="智能") p.depth else depth
            steps.clear()
            runGuided(access.client { log(it) },p,targets)
        }
    }

    private suspend fun runGuided(ai:OpenAi,p:Plan,targets:List<String>) {
        checkpoint()
        mode=Mode.Device
        total=targets.size
        completed=0
        val pack=selectedPack
        if(!modelStore.installed(pack)) {
            check(modelStore.bundled(pack)) { "请重新选择本机执行模型。" }
            log("正在准备本机执行模型")
            modelStore.install(pack) { done -> current="首次准备中 · ${done*100/pack.bytes}%" }
        }
        checkpoint()
        val model=OnPhoneModel(getApplication(),pack) { message ->
            log(if(activePlatform.isBlank()) message else "$activePlatform · $message")
        }
        val host=when(displayStatus) {
            DisplayStatus.BuiltIn -> link
            DisplayStatus.Ready -> DisplaySession(getApplication())
            else -> throw ScreenInterrupted("副屏连接已失效，请重新连接。")
        }
        reviewed=null
        offers=offers.filterNot { it.platform in targets && it.source in setOf(DEVICE_SOURCE,LISTING_SOURCE) }
        val images=mutableMapOf<ByteArray,String>()
        val visited=mutableSetOf<String>()
        try {
            val runner=DeviceRun({ MallDisplayScreen(host) },model::infer,ai::recheck,::checkpoint,
                { log(it) },{ offer,jpeg ->
                    offer.copy(evidence=if(jpeg.isEmpty()) "" else images.getOrPut(jpeg) { keep(jpeg) })
                })
            log("列表价用作线索，等待 GPT 指派详情和规格核价")
            val reviewed=runner.guided(p,targets,activeDepth,ai::direct,ai::review) { platform ->
                completed=visited.size
                activePlatform=platform
                if(platform.isEmpty()) mode=Mode.Answer else visited.add(platform)
            }
            checkpoint()
            exhausted=true
            this.reviewed=reviewed
            offers=mergeOffers(offers,reviewed.offers)
            lines.add(Line(reviewed.summary))
            reportAfter=lines.lastIndex
        } finally {
            try {
                if(host is DisplaySession) host.finish()
                else {
                    linkIdle?.cancel()
                    link.disconnect()
                    displayStatus=probeDisplay()
                }
            } finally { model.close() }
        }
        log("本轮结束 · ${reviewed?.offers?.size ?: 0} 条报价")
    }
    fun record(o:Offer) {
        if(plan==null) plan=Plan(o.title,o.spec)
        offers=mergeOffers(offers,listOf(o))
        lines.add(Line("已记录${o.platform}报价 ${money(o.price)}，仅供参考。"))
        exhausted=true; reportAfter=lines.lastIndex; panel=Panel.None
    }
    override fun onCleared() {
        PairingReply.cancel(getApplication())
        link.disconnect()
        displayEvents.close()
        abort()
        shots.clear()
        super.onCleared()
    }
}

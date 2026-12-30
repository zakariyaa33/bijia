package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.ai.Recheck
import cn.bijia.app.ai.containsOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** One user request. Sessions and product IDs never outlive the request. */
internal class DeviceRun(
    private val screen:()->Screen,
    private val infer:suspend (String,ByteArray)->String,
    private val decide:suspend (Plan,List<Listing>)->List<Recheck>,
    private val checkpoint:suspend ()->Unit,
    private val log:(String)->Unit,
    private val record:(Offer,ByteArray)->Offer,
    private val settle:suspend ()->Unit = { kotlinx.coroutines.delay(450) }
) {
    suspend fun collect(plan:Plan, targets:List<String>, depth:String):List<Listing> {
        val items=linkedMapOf<String,Product>()
        suspend fun visit(platform:String, block:suspend (ShopVisit)->Unit) {
            checkpoint()
            try {
                val session=screen()
                try {
                    val shop=ShopVisit(platform,plan,session,infer,checkpoint,{ log("$platform · $it") },settle)
                    if(withTimeoutOrNull(180_000) { block(shop); true }==null) log("$platform · 采集超时")
                } finally {
                    withContext(NonCancellable) {
                        try { session.release() } catch(_:Exception) { log("$platform · 请检查副屏是否已释放") }
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(e:ScreenInterrupted) { throw e }
            catch(e:LocalModelProblem) { throw e }
            catch(e:Exception) {
                currentCoroutineContext().ensureActive()
                val reason=when(e) {
                    is java.net.ConnectException -> "无法连接本机服务，请检查端口和授权"
                    is IOException -> e.message?.take(90)
                    else -> null
                }
                log("$platform · "+(reason ?: "本机采集失败"))
            }
        }
        for(platform in targets.distinct()) {
            visit(platform) { shop ->
                shop.collect(depth) { item,jpeg ->
                    val l=item.listing
                    val offers=l.offers.map { record(it,jpeg) }
                    items[l.id]=item.copy(listing=l.copy(offers=offers))
                    log("$platform · 记录 ${offers.size} 条报价，可选规格 ${l.options.size} 项")
                }
            }
        }
        val attempted=mutableSetOf<Recheck>()
        repeat(3) {
            checkpoint()
            val listings=items.values.map { it.listing }
            val remaining=listings.map { l ->
                val options=l.options.filter { option ->
                    Recheck(l.id,option) !in attempted && l.offers.none { o -> containsOption(o.spec,option) } &&
                        attempted.count { it.id==l.id }<3
                }
                l.copy(options=options)
            }
            if(attempted.size>=6 || remaining.none { it.options.isNotEmpty() }) return listings
            log("正在核对型号并决定补查项目")
            val requests=try { decide(plan,remaining) }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { log("补查计划不可用，保留已采集的报价"); return listings }
            val valid=requests.distinct().filter { r ->
                remaining.any { it.id==r.id && r.option in it.options }
            }.take(6-attempted.size)
            if(valid.isEmpty()) return listings
            for(r in valid) {
                checkpoint()
                val item=items.getValue(r.id)
                val l=item.listing
                if(attempted.count { it.id==r.id }>=3 || !attempted.add(r)) continue
                log("${l.platform} · 补查 ${r.option}")
                visit(l.platform) { shop ->
                    val observation=shop.recheck(item,r.option)
                    val offer=observation.offer ?: fail("没有可核对的选中规格和价格")
                    val recorded=record(offer,observation.evidence)
                    items[r.id]=item.copy(listing=l.copy(offers=l.offers+recorded))
                }
            }
        }
        checkpoint()
        return items.values.map { it.listing }
    }
}

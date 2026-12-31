package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.ai.Guidance
import cn.bijia.app.ai.NextStep
import cn.bijia.app.ai.Recheck
import cn.bijia.app.ai.containsOption
import cn.bijia.app.platforms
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
    private inner class Batch(val plan:Plan, val depth:String) {
        private val items=linkedMapOf<String,Product>()
        val listings get()=items.values.map { it.listing }
        val attempted=mutableSetOf<Recheck>()
        val attemptedDetails=mutableSetOf<String>()
        val detailIds get()=items.filterValues { item ->
            item.card.isNotBlank() && item.listing.offers.any { it.source==LISTING_SOURCE }
        }.keys

        private suspend fun visit(platform:String, block:suspend (ShopVisit)->Unit) {
            checkpoint()
            try {
                val session=screen()
                try {
                    val shop=ShopVisit(platform,plan,session,infer,checkpoint,{ log("$platform · $it") },settle)
                    if(withTimeoutOrNull(240_000) { block(shop); true }==null) log("$platform · 采集超时")
                } finally {
                    withContext(NonCancellable) {
                        try { session.release() } catch(_:Exception) { log("$platform · 未能正常结束本次查价") }
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(e:ScreenInterrupted) { throw e }
            catch(e:LocalModelProblem) { throw e }
            catch(e:Exception) {
                currentCoroutineContext().ensureActive()
                val reason=when(e) {
                    is java.net.ConnectException -> "连接中断，请重试"
                    is IOException -> e.message?.take(90)
                    else -> null
                }
                log("$platform · "+(reason ?: "本机采集失败"))
            }
        }
        private fun save(platform:String,item:Product,jpeg:ByteArray) {
            val l=item.listing
            if(l.platform!=platform || l.id.isBlank() || l.id in items) fail("商品编号重复或来源不符")
            val offers=l.offers.map { record(it,jpeg) }
            items[l.id]=item.copy(listing=l.copy(offers=offers))
            log("$platform · 记录 ${offers.size} 条报价，可选规格 ${l.options.size} 项")
        }

        suspend fun search(platform:String,direct:(suspend (Plan,Guidance)->String)?=null) {
            visit(platform) { shop ->
                shop.collect(depth,direct) { item,jpeg -> save(platform,item,jpeg) }
            }
        }

        suspend fun details(id:String) {
            if(id !in detailIds || !attemptedDetails.add(id)) fail("本轮无法再查看该商品详情")
            val item=items.getValue(id)
            visit(item.listing.platform) { shop ->
                val (detail,jpeg)=shop.inspectDetails(item)
                save(item.listing.platform,detail,jpeg)
            }
        }

        suspend fun inspect(r:Recheck) {
            checkpoint()
            val item=items.getValue(r.id)
            val l=item.listing
            if(attempted.size>=6 || attempted.count { it.id==r.id }>=3 || !attempted.add(r)) return
            log("${l.platform} · 补查 ${r.option}")
            visit(l.platform) { shop ->
                val observation=shop.recheck(item,r.option)
                val offer=observation.offer ?: fail("没有可核对的选中规格和价格")
                val recorded=record(offer,observation.evidence)
                items[r.id]=item.copy(listing=l.copy(offers=l.offers+recorded))
            }
        }
    }

    // Each instruction consumes a platform, one of three detail visits, or one of six variant checks.
    // Release the shopping window before waiting for the next cloud round trip.
    suspend fun <T> guided(
        plan:Plan, targets:List<String>, depth:String,
        direct:suspend (Plan,Guidance)->String,
        review:suspend (Plan,List<Listing>)->T,
        progress:(String)->Unit = {}
    ):T {
        val pending=targets.distinct().toMutableList()
        if(pending.isEmpty() || pending.any { it !in platforms }) fail("请选择支持的商城。")
        val visited=mutableListOf<String>()
        val batch=Batch(plan,depth)
        while(true) {
            checkpoint()
            val turn=Guidance(pending,visited.toList(),batch.listings,batch.attempted,
                batch.detailIds,batch.attemptedDetails)
            log("GPT 正在根据已查结果安排下一步")
            val step=turn.resolve(direct(plan,turn))
            checkpoint()
            when(step) {
                is NextStep.Search -> {
                    progress(step.platform)
                    log("GPT 指派本机搜索 · ${step.platform}")
                    batch.search(step.platform,direct)
                    pending.remove(step.platform)
                    visited.add(step.platform)
                }
                is NextStep.Details -> {
                    val platform=batch.listings.single { it.id==step.id }.platform
                    progress(platform)
                    log("GPT 指派本机查看详情 · $platform · ${step.id}")
                    batch.details(step.id)
                }
                is NextStep.Inspect -> {
                    val platform=batch.listings.single { it.id==step.check.id }.platform
                    progress(platform)
                    log("GPT 指派本机补查 · $platform · ${step.check.option}")
                    batch.inspect(step.check)
                }
                NextStep.Compare -> {
                    log("GPT 决定结束采集并比较本轮报价")
                    break
                }
            }
        }
        checkpoint()
        progress("")
        if(batch.listings.any { it.offers.isNotEmpty() }) log("GPT 正在核对同款规格和差价")
        return review(plan,batch.listings).also { checkpoint() }
    }

    suspend fun collect(plan:Plan, targets:List<String>, depth:String):List<Listing> {
        val batch=Batch(plan,depth)
        for(platform in targets.distinct()) batch.search(platform)
        val attempted=batch.attempted
        repeat(3) {
            checkpoint()
            val listings=batch.listings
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
            for(r in valid) batch.inspect(r)
        }
        checkpoint()
        return batch.listings
    }
}

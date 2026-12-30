package cn.bijia.app.offline

import android.content.Context
import android.content.res.AssetManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

private class DownloadProblem(message:String) : IOException(message)

private val hosts = setOf(
    "huggingface.co", "hf.co", "cdn-lfs.huggingface.co", "cdn-lfs.hf.co",
    "cdn-lfs-us-1.hf.co", "cdn-lfs-eu-1.hf.co", "us.aws.cdn.hf.co", "us.gcp.cdn.hf.co",
    "cas-bridge.xethub.hf.co", "cas-bridge.xethub-eu.hf.co",
    "transfer.xethub.hf.co", "transfer.xethub-eu.hf.co",
    "cas-server.xethub.hf.co", "cas-server.xethub-eu.hf.co"
)

private val sha = Regex("[0-9a-fA-F]{64}")
private val filename = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,199}")
private val range = Regex("""bytes (\d+)-(\d+)/(\d+)""",RegexOption.IGNORE_CASE)
private val mutation = Mutex()
private val ModelPack.files get() = listOf(weights,vision)

private fun bundledAssets(manager:AssetManager):((String)->InputStream)? {
    val names=try { manager.list("bundled")?.toSet() ?: throw IOException() }
    catch(_:IOException) {
        // If the APK can't be read we cannot conclude that the assets are absent.
        return { throw DownloadProblem("无法读取内置模型清单，请检查安装包。") }
    }
    if(modelPacks.first().files.none { it.name in names }) return null
    return { name -> manager.open("bundled/$name",AssetManager.ACCESS_STREAMING) }
}

/** Only a complete, hash-verified file is ever published at the path used for inference. */
internal class ModelStore(
    private val root:File,
    private val open:(URL)->HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val available:()->Long = { root.usableSpace },
    private val asset:((String)->InputStream)? = null
) {
    constructor(context:Context) : this(File(context.noBackupFilesDir,"models"),asset=bundledAssets(context.assets))

    fun bundled(pack:ModelPack) = pack.id==modelPacks.first().id && asset!=null

    fun fileFor(file:ModelFile):File {
        require(sha.matches(file.sha256) && filename.matches(file.name) && file.size>0)
        return File(File(root,file.sha256.lowercase()),file.name)
    }

    private fun part(file:ModelFile) = File(fileFor(file).path+".part")
    private fun ready(file:ModelFile) = fileFor(file).let { it.isFile && it.length()==file.size }
    fun installed(pack:ModelPack) = pack.files.all(::ready)

    fun remove(pack:ModelPack) {
        if(!mutation.tryLock()) throw DownloadProblem("模型正在下载或清理，请稍后重试。")
        try {
            val keep = modelPacks.filter { it.id!=pack.id && installed(it) }.flatMap { it.files }.map(::fileFor)
            for(file in pack.files) {
                val target=fileFor(file)
                if(target in keep) continue
                for(path in listOf(part(file),target)) {
                    if(path.exists() && !path.delete()) throw DownloadProblem("未能删除模型文件，请稍后重试。")
                }
                target.parentFile?.delete() // Only removes an empty hash directory.
            }
        } finally {
            mutation.unlock()
        }
    }

    suspend fun install(pack:ModelPack, progress:(Long)->Unit) = withContext(Dispatchers.IO) {
        mutation.withLock {
            val local=asset.takeIf { bundled(pack) }
            try {
                val files=pack.files
                for(file in files) {
                    val dir=fileFor(file).parentFile!!
                    if(!dir.isDirectory && !dir.mkdirs()) throw DownloadProblem("无法创建本机模型目录，请检查存储空间。")
                    val pending=part(file)
                    if(pending.length()>file.size && !pending.delete()) throw DownloadProblem("请删除损坏的分片后重试。")
                }
                var total=files.sumOf { if(ready(it)) it.size else part(it).length() }
                progress(total)
                val missing=pack.bytes-total-available()
                if(missing>0) throw DownloadProblem("存储空间不足，请至少再腾出 ${1+(missing-1)/1048576} MiB 后继续。")
                for(file in files) {
                    currentCoroutineContext().ensureActive()
                    if(ready(file)) continue
                    val base=total-part(file).length()
                    fetch(file,local) { progress(base+it) }
                    total=base+file.size
                    progress(total)
                }
            } catch(e:CancellationException) {
                throw e
            } catch(e:IOException) {
                currentCoroutineContext().ensureActive()
                // Never surface a signed CDN URL, raw server response or local path.
                throw when(e) {
                    is DownloadProblem -> e
                    is SocketTimeoutException -> DownloadProblem("下载超时，已保留进度，请检查网络后继续。")
                    is SSLException -> DownloadProblem("模型站点的安全连接失败，请检查网络和设备时间。")
                    else -> if(local!=null) DownloadProblem("内置模型提取失败，请检查安装包和可用存储空间后重试。")
                        else DownloadProblem("下载中断，请检查网络和可用存储空间后继续。")
                }
            }
        }
    }

    private suspend fun fetch(file:ModelFile, local:((String)->InputStream)?, progress:(Long)->Unit) {
        val pending=part(file)
        val digest=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(256*1024)
        val context=currentCoroutineContext()
        var offset=pending.length()
        if(offset>0) {
            pending.inputStream().use { input ->
                while(true) {
                    context.ensureActive()
                    val n=input.read(buffer)
                    if(n<0) break
                    digest.update(buffer,0,n)
                }
            }
        }
        fun copy(input:InputStream) {
            FileOutputStream(pending,offset>0).use { output ->
                var last=System.nanoTime()
                while(true) {
                    context.ensureActive()
                    val n=input.read(buffer)
                    if(n<0) break
                    if(n>file.size-offset) throw DownloadProblem("模型数据超过预期大小，已停止写入。")
                    output.write(buffer,0,n)
                    digest.update(buffer,0,n)
                    offset+=n
                    val now=System.nanoTime()
                    if(now-last>=250_000_000L) {
                        progress(offset)
                        last=now
                    }
                }
                if(offset!=file.size) throw DownloadProblem(if(local==null) "模型下载不完整，已保留进度，请继续下载。"
                    else "内置模型不完整，请检查安装包后重试。")
                output.fd.sync()
            }
        }
        if(offset<file.size && local!=null) {
            local(file.name).use { input ->
                var remaining=offset
                while(remaining>0) {
                    context.ensureActive()
                    val skipped=input.skip(remaining)
                    if(skipped>0) remaining-=skipped
                    else if(input.read()!=-1) remaining--
                    else throw DownloadProblem("内置模型不完整，请检查安装包后重试。")
                }
                copy(input)
            }
        } else if(offset<file.size) {
            request(file.url,offset) { connection ->
                if(connection.responseCode==200 && offset>0) {
                    // Range was ignored. A full response must replace, never extend, the partial.
                    offset=0
                    digest.reset()
                }
                val expected=file.size-offset
                val length=connection.getHeaderField("Content-Length")
                val encoding=connection.getHeaderField("Content-Encoding")
                if((length!=null && length.toLongOrNull()!=expected) ||
                    (encoding!=null && !encoding.equals("identity",true))) {
                    throw DownloadProblem("模型文件大小或编码不符，请重试。")
                }
                if(connection.responseCode==206) {
                    val values=range.matchEntire(connection.getHeaderField("Content-Range").orEmpty())?.groupValues
                    if(values==null || values[1].toLongOrNull()!=offset || values[2].toLongOrNull()!=file.size-1 ||
                        values[3].toLongOrNull()!=file.size) throw DownloadProblem("服务器返回的续传范围不符，请重试。")
                }
                connection.inputStream.use(::copy)
            }
        }
        context.ensureActive()
        val actual=digest.digest().joinToString("") { "%02x".format(it) }
        if(!actual.equals(file.sha256,true)) {
            if(!pending.delete()) throw DownloadProblem("模型校验失败，请先删除损坏的模型文件。")
            throw DownloadProblem(if(local==null) "模型 SHA-256 校验失败，请重新下载。"
                else "内置模型 SHA-256 校验失败，请检查安装包并重试。")
        }
        Files.move(pending.toPath(),fileFor(file).toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
    }

    private suspend fun request(raw:String, offset:Long, read:(HttpsURLConnection)->Unit) = coroutineScope {
        var uri=URI.create(raw)
        repeat(7) {
            ensureActive()
            if(uri.scheme!="https" || uri.host?.lowercase() !in hosts || uri.port !in listOf(-1,443) ||
                uri.rawUserInfo!=null || uri.rawFragment!=null) throw DownloadProblem("模型下载地址不受信任，已停止。")
            val connection=open(uri.toURL())
            // Close a blocked socket on cancellation. The writer stays inside the lock until it exits.
            val closer=launch(start=CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { connection.disconnect() } }
            }
            try {
                connection.instanceFollowRedirects=false
                connection.useCaches=false
                connection.connectTimeout=15_000
                connection.readTimeout=45_000
                connection.setRequestProperty("Accept-Encoding","identity")
                if(offset>0) connection.setRequestProperty("Range","bytes=$offset-")
                when(val code=connection.responseCode) {
                    200,206 -> {
                        read(connection)
                        return@coroutineScope
                    }
                    301,302,303,307,308 -> {
                        val location=connection.getHeaderField("Location")
                        if(location.isNullOrBlank()) throw DownloadProblem("模型站点未提供有效的跳转地址。")
                        uri=try { uri.resolve(location) }
                        catch(_:IllegalArgumentException) { throw DownloadProblem("模型站点返回的地址无效。") }
                    }
                    401,403,404 -> throw DownloadProblem("无法访问该模型文件（HTTP $code），请检查下载源。")
                    429 -> throw DownloadProblem("模型站点请求过多，请稍后继续下载。")
                    else -> throw DownloadProblem("模型下载失败（HTTP $code），请稍后继续下载。")
                }
            } finally {
                closer.cancel()
            }
        }
        throw DownloadProblem("模型下载跳转次数过多，请稍后重试。")
    }
}

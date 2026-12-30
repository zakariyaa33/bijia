package cn.bijia.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.bijia.app.offline.ModelPack
import cn.bijia.app.offline.modelPacks
import java.util.Locale

private fun modelSize(bytes:Long) = String.format(Locale.CHINA,"%.2f GB",bytes/1_000_000_000.0)

@Composable
internal fun LocalModels(a:Agent) {
    val close={ a.panel=Panel.None }
    val idle=a.mode==Mode.Idle
    var removing by remember { mutableStateOf<ModelPack?>(null) }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Column(Modifier.widthIn(max=520.dp).fillMaxWidth().padding(12.dp,16.dp)
            .clip(round(26)).background(ground).padding(horizontal=16.dp,vertical=10.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("选择本机模型",Modifier.weight(1f),color=ink,fontWeight=FontWeight.Bold,fontSize=20.sp)
                RoundIcon(Icons.Rounded.Close,"关闭",close)
            }
            if(a.mode==Mode.Download) a.downloadPack?.let { pack ->
                val fraction=a.downloadProgress.coerceIn(0f,1f)
                Text(pack.title,color=ink,fontSize=15.sp,fontWeight=FontWeight.SemiBold)
                LinearProgressIndicator(progress={ fraction },modifier=Modifier.fillMaxWidth().padding(top=8.dp))
                Row(verticalAlignment=Alignment.CenterVertically) {
                    val copied=modelSize((pack.bytes*fraction.toDouble()).toLong())
                    Subtle("${(fraction*100).toInt()}% · $copied / ${modelSize(pack.bytes)}",Modifier.weight(1f))
                    TextButton(onClick={ a.stop() }) { Text("停止下载") }
                }
            }
            Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()).padding(vertical=6.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                modelPacks.forEach { pack ->
                    PackChoice(a,pack) { removing=pack }
                }
                if(a.access.token.isNotBlank()) {
                    Subtle("GPT 会继续规划比价。只向云端发送文字、你选择的图片和提取后的报价，商城页面截图留在本机。")
                }
            }
            if(a.notice.isNotBlank()) Subtle(a.notice,Modifier.padding(top=6.dp))
            TextButton(onClick={ a.panel=Panel.Settings },modifier=Modifier.fillMaxWidth(),enabled=idle) {
                Text("高级设置")
            }
        }
    }
    removing?.let { pack ->
        AlertDialog(
            onDismissRequest={ removing=null },
            title={ Text("删除本机模型？") },
            text={ Text("将删除 ${pack.title}（${modelSize(pack.bytes)}）。再次使用时需要重新下载。") },
            confirmButton={
                TextButton(onClick={ removing=null; a.deletePack(pack) },enabled=idle) {
                    Text("删除",color=MaterialTheme.colorScheme.error)
                }
            },
            dismissButton={ TextButton(onClick={ removing=null }) { Text("取消") } }
        )
    }
}

@Composable
private fun PackChoice(a:Agent,pack:ModelPack,onRemove:()->Unit) {
    val bundled=a.modelStore.bundled(pack)
    val available=pack.id in a.availablePacks
    val selected=available && a.localMode && a.selectedPack.id==pack.id
    val downloading=a.mode==Mode.Download && a.downloadPack?.id==pack.id
    val state=when {
        bundled -> "内置"
        available -> "已下载"
        else -> "下载大小"
    }
    Surface(shape=round(18),color=paper,border=BorderStroke(1.dp,if(selected || downloading) accent else line)) {
        Column(Modifier.fillMaxWidth().padding(start=14.dp,top=13.dp,end=12.dp,bottom=8.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(pack.title,Modifier.weight(1f),color=ink,fontSize=16.sp,fontWeight=FontWeight.SemiBold)
                if(pack==modelPacks.first()) Badge("推荐")
            }
            Row(Modifier.fillMaxWidth().padding(top=4.dp),verticalAlignment=Alignment.CenterVertically) {
                Subtle("$state · ${modelSize(pack.bytes)}",Modifier.weight(1f))
                if(available && !bundled) {
                    IconButton(onClick=onRemove,enabled=a.mode==Mode.Idle) {
                        Icon(Icons.Rounded.DeleteOutline,"删除${pack.title}",Modifier.size(20.dp))
                    }
                }
                val label=when {
                    downloading -> "下载中"
                    selected -> "已选用"
                    available -> "使用"
                    else -> "下载"
                }
                Button(onClick={ a.usePack(pack) },enabled=a.mode==Mode.Idle,
                    modifier=Modifier.semantics { contentDescription=label+pack.title },
                    shape=round(12),contentPadding=PaddingValues(horizontal=12.dp,vertical=8.dp),
                    colors=if(selected) ButtonDefaults.filledTonalButtonColors() else ButtonDefaults.buttonColors()) {
                    if(selected || !available) {
                        Icon(if(selected) Icons.Rounded.Check else Icons.Rounded.Download,null,Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(label,fontSize=14.sp)
                }
            }
        }
    }
}

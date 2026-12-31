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

import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

private data class Prompt(val title:String,val description:String,val query:String,val tint:Color)

private val examples=listOf(
    Prompt("PS5 光驱版","比较三家商城的同款价格","PS5 光驱版",Color(0xFFE8E8FF)),
    Prompt("整箱纯牛奶","250 毫升 × 24 盒","纯牛奶 250ml 24盒",Color(0xFFDDEFFF)),
    Prompt("降噪耳机","索尼 WH-1000XM5 黑色","索尼 WH-1000XM5 黑色",Color(0xFFFFEADA))
)

// The four transparent illustrations share a single decoded bitmap.
@Composable
internal fun Artwork(sheet:ImageBitmap,index:Int,modifier:Modifier) {
    Canvas(modifier) {
        val w=sheet.width/2
        val h=sheet.height/2
        drawImage(sheet,srcOffset=IntOffset(index%2*w,index/2*h),srcSize=IntSize(w,h),
            dstSize=IntSize(size.width.roundToInt(),size.height.roundToInt()),filterQuality=FilterQuality.High)
    }
}

@Composable
internal fun Welcome(a:Agent) {
    val sheet=ImageBitmap.imageResource(R.drawable.shijia_atlas)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val h=maxHeight
        val compact=h<620.dp || maxWidth<350.dp
        val tiny=h<420.dp
        val inset=if(compact) 16.dp else 21.dp
        val scroll=rememberScrollState()
        val heroSize=if(compact) 114.dp else (maxWidth*.42f).coerceAtMost(174.dp)
        val textLimit=(maxWidth-inset*2).coerceAtLeast(0.dp)*.7f
        val headline=if(compact) 30 else 38
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal=inset)) {
            if(!tiny) {
                Spacer(Modifier.height(if(compact) 5.dp else 21.dp))
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.widthIn(max=textLimit).padding(start=3.dp,top=6.dp,bottom=6.dp)) {
                        Text("今天想买",fontWeight=FontWeight.ExtraBold,fontSize=headline.sp,
                            lineHeight=(headline+6).sp,letterSpacing=.5.sp,color=ink)
                        Text("点什么？",fontWeight=FontWeight.ExtraBold,fontSize=headline.sp,
                            lineHeight=(headline+6).sp,letterSpacing=.5.sp,color=accent)
                        Spacer(Modifier.height(if(compact) 7.dp else 12.dp))
                        Text("淘宝、京东、拼多多一起比",fontSize=if(compact) 12.sp else 14.sp,color=soft)
                    }
                    Box(Modifier.weight(1f).padding(start=6.dp),contentAlignment=Alignment.CenterEnd) {
                        Artwork(sheet,0,Modifier.widthIn(max=heroSize).fillMaxWidth().aspectRatio(1f))
                    }
                }
                Spacer(Modifier.height(if(compact) 10.dp else 18.dp))
            } else Spacer(Modifier.height(6.dp))
            Composer(a,hero=true)
            Spacer(Modifier.height(if(compact) 15.dp else 30.dp))
            Row(Modifier.fillMaxWidth().heightIn(min=44.dp).padding(horizontal=3.dp),verticalAlignment=Alignment.CenterVertically) {
                Text("试试这样问",Modifier.weight(1f),color=ink,fontSize=if(compact) 16.sp else 18.sp,fontWeight=FontWeight.Bold)
                Row(Modifier.clip(round(12)).clickable { a.panel=Panel.Manual }.padding(vertical=12.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Icon(Icons.Rounded.EditNote,null,Modifier.size(18.dp),tint=accent)
                    Text("手动记价",Modifier.padding(start=4.dp),color=accent,fontSize=13.sp,fontWeight=FontWeight.Medium)
                }
            }
            Spacer(Modifier.height(if(compact) 0.dp else 6.dp))
            examples.forEachIndexed { i, item ->
                Row(Modifier.fillMaxWidth().clip(round(18)).clickable { a.draft=item.query }
                    .padding(horizontal=3.dp,vertical=if(compact) 7.dp else 11.dp),verticalAlignment=Alignment.CenterVertically) {
                    Box(Modifier.size(if(compact) 44.dp else 58.dp).background(
                        if(isSystemInDarkTheme()) item.tint.copy(.14f) else item.tint,round(if(compact) 14 else 17)),
                        contentAlignment=Alignment.Center) {
                        Artwork(sheet,i+1,Modifier.fillMaxSize(.84f))
                    }
                    Column(Modifier.weight(1f).padding(horizontal=if(compact) 10.dp else 14.dp)) {
                        Text(item.title,color=ink,fontWeight=FontWeight.SemiBold,fontSize=if(compact) 15.sp else 16.sp)
                        Spacer(Modifier.height(if(compact) 2.dp else 4.dp))
                        Text(item.description,color=soft,fontSize=if(compact) 12.sp else 13.sp,lineHeight=18.sp)
                    }
                    Icon(Icons.Rounded.NorthWest,null,tint=soft.copy(.8f),modifier=Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(if(compact) 12.dp else 22.dp))
            Row(Modifier.align(Alignment.CenterHorizontally).padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Rounded.VerifiedUser,null,Modifier.size(15.dp),tint=soft)
                Text("GPT 规划和比价，本机模型在副屏查价",
                    Modifier.padding(horizontal=6.dp),color=soft,fontSize=12.sp)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

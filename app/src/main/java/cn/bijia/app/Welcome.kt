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
    Prompt("PS5 光驱版","哪家到手价最低？","PS5 光驱版，哪家到手价最低？",Color(0xFFE8E8FF)),
    Prompt("整箱纯牛奶","按每升单价，找出最划算的一箱","纯牛奶哪箱更划算？按每升比较",Color(0xFFDDEFFF)),
    Prompt("降噪耳机","预算 1500 元，通勤用哪款？","预算 1500 元，帮我对比适合通勤的降噪耳机",Color(0xFFFFEADA))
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
        val headline=if(compact) 30 else 38
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal=inset)) {
            if(!tiny) {
                Spacer(Modifier.height(if(compact) 5.dp else 21.dp))
                Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.CenterStart) {
                    Artwork(sheet,0,Modifier.align(Alignment.CenterEnd).offset(x=6.dp,y=(-4).dp).size(heroSize))
                    Column(Modifier.padding(start=3.dp,top=6.dp,bottom=6.dp)) {
                        Text("今天想买",fontWeight=FontWeight.ExtraBold,fontSize=headline.sp,
                            lineHeight=(headline+6).sp,letterSpacing=.5.sp,color=ink)
                        Text("点什么？",fontWeight=FontWeight.ExtraBold,fontSize=headline.sp,
                            lineHeight=(headline+6).sp,letterSpacing=.5.sp,color=accent)
                        Spacer(Modifier.height(if(compact) 7.dp else 12.dp))
                        Text("淘宝、京东、拼多多一起比",fontSize=if(compact) 12.sp else 14.sp,color=soft)
                    }
                }
                Spacer(Modifier.height(if(compact) 10.dp else 18.dp))
            } else Spacer(Modifier.height(6.dp))
            Composer(a,hero=true)
            Spacer(Modifier.height(if(compact) 15.dp else 30.dp))
            Row(Modifier.fillMaxWidth().heightIn(min=44.dp).padding(horizontal=3.dp),verticalAlignment=Alignment.CenterVertically) {
                Text("试试这样问",color=ink,fontSize=if(compact) 16.sp else 18.sp,fontWeight=FontWeight.Bold)
                Spacer(Modifier.weight(1f))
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
            Row(Modifier.align(Alignment.CenterHorizontally).clip(round(16)).clickable {
                a.panel=if(a.localMode) Panel.Models else Panel.Settings
            }
                .padding(horizontal=14.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Rounded.AutoAwesome,null,
                    Modifier.size(15.dp),tint=soft)
                Text(if(a.localMode) a.selectedPack.title else a.access.model,Modifier.padding(horizontal=6.dp),
                    color=soft,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                Icon(Icons.Rounded.ChevronRight,null,Modifier.size(14.dp),tint=soft)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

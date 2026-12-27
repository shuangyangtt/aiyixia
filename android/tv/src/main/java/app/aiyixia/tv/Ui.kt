package app.aiyixia.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.aiyixia.Api
import coil3.compose.AsyncImage

object C {
    val bg = Color(0xFF15120F)
    val card = Color(0xFF2A2521)
    val text = Color(0xFFF7F1EA)
    val dim = Color(0xFFB5ABA0)
    val orange = Color(0xFFFF7A1A)
    val gold = Color(0xFFF5C211)
}

@Composable
fun T(
    s: String, modifier: Modifier = Modifier, size: TextUnit = 18.sp, color: Color = C.text,
    bold: Boolean = false, lines: Int = 1, lineHeight: TextUnit = TextUnit.Unspecified,
) = BasicText(
    s, modifier, maxLines = lines, overflow = TextOverflow.Ellipsis,
    style = TextStyle(color = color, fontSize = size, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, lineHeight = lineHeight),
)

/** 遥控器能选中的按钮：选中时整块变橙色。 */
@Composable
fun Btn(label: String, modifier: Modifier = Modifier, on: Boolean = false, onFocus: () -> Unit = {}, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) C.orange else C.card)
            .border(2.dp, if (on && !focused) C.orange else Color.Transparent, RoundedCornerShape(12.dp))
            .clickable(remember { MutableInteractionSource() }, null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) { T(label, size = 18.sp, color = if (focused) Color.White else if (on) C.orange else C.text, bold = focused || on) }
}

/** 海报：选中时放大、加亮边。 */
@Composable
fun Poster(it: Api.Item, modifier: Modifier = Modifier, sub: String? = null, progress: Float? = null, onFocus: () -> Unit = {}, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.09f else 1f, label = "focus")
    Column(
        modifier.width(136.dp).scale(scale)
            .onFocusChanged { f -> focused = f.isFocused; if (f.isFocused) onFocus() }
            .clickable(remember { MutableInteractionSource() }, null, onClick = onClick),
    ) {
        val shape = RoundedCornerShape(10.dp)
        Box(Modifier.fillMaxWidth().height(190.dp).clip(shape).background(C.card).border(3.dp, if (focused) C.orange else Color.Transparent, shape)) {
            AsyncImage(Api.coverUrl(it.cover), null, Modifier.fillMaxSize().padding(3.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
            if (it.score.isNotEmpty()) T(
                it.score, Modifier.align(Alignment.TopEnd).padding(8.dp).background(C.gold, RoundedCornerShape(5.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                size = 14.sp, color = C.bg, bold = true,
            )
            val tag = sub ?: it.status
            if (tag.isNotEmpty()) T(
                tag, Modifier.align(Alignment.BottomStart).padding(8.dp).background(Color(0xC0000000), RoundedCornerShape(5.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                size = 13.sp, color = Color.White,
            )
            if (progress != null) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(5.dp).background(Color(0x66FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(C.orange))
            }
        }
        T(it.title, Modifier.padding(top = 7.dp, start = 3.dp), size = 16.sp, color = if (focused) C.text else C.dim, bold = focused)
    }
}

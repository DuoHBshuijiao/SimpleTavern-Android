package com.simpletavern.app.stage.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The temporary way into a session until the floor grid exists (dev-plan stage 2; deleted in stage 4):
 * a plain list over the lower part of the screen, newest first.
 */
@Composable
fun SessionPicker(entries: List<SessionSource.Entry>?, onPick: (SessionSource.Entry) -> Unit, onDismiss: () -> Unit) {
    val title = TextStyle(fontFamily = FontFamily.Serif, fontSize = 16.sp, color = Color(0xFFE9E1CF))
    val detail = TextStyle(fontFamily = FontFamily.Serif, fontSize = 12.sp, color = Color(0x99E9E1CF))
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x66000000))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
    ) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.62f)
                .background(Color(0xEE141217), RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .navigationBarsPadding()
                .padding(top = 14.dp),
        ) {
            BasicText("选一局（临时入口）", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = detail)
            when {
                entries == null -> BasicText("读取中…", Modifier.padding(20.dp), style = detail)
                entries.isEmpty() -> BasicText("还没有会话", Modifier.padding(20.dp), style = detail)
                else -> LazyColumn {
                    items(entries, key = { it.id }) { e ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(e) }.padding(horizontal = 20.dp, vertical = 10.dp)) {
                            BasicText(e.title, style = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            BasicText("${e.character} · ${e.messages} 条", style = detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

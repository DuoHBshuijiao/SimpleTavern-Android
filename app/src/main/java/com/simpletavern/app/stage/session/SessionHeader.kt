package com.simpletavern.app.stage.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Who and what this session is, floating over the scene at the top left in small type (the author's choice:
 * kept off the card faces and backs): the character, then the session's title and its model. The scene is
 * drawn full screen underneath; a very faint gradient keeps the type legible over bright cards.
 */
@Composable
fun SessionHeader(entry: SessionSource.Entry) =
    StageHeader(entry.character.ifBlank { entry.title }, listOf(entry.title, entry.model).filter { it.isNotBlank() }.joinToString("  ·  "))

/**
 * The header itself: [name] large, [line] under it. On the floor it names the deck at the centre in the same
 * words the session will (scene-spec §3's indicator, at the top: the author asked for no crosshair or leader).
 */
@Composable
fun StageHeader(name: String, line: String) {
    val nameStyle = TextStyle(fontFamily = FontFamily.Serif, fontSize = 15.sp, color = Color(0xE6E9E1CF), letterSpacing = 1.sp)
    val detail = TextStyle(fontFamily = FontFamily.Serif, fontSize = 11.sp, color = Color(0x99E9E1CF))
    Column(
        Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0x59000000), Color.Transparent)))
            .statusBarsPadding()
            .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 22.dp),
    ) {
        BasicText(name, style = nameStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (line.isNotEmpty()) BasicText(line, style = detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

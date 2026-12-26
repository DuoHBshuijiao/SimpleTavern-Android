package com.simpletavern.app.stage.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/**
 * One choice of an [OptionMenu]. [confirm] asks before anything that cannot be undone: the first tap turns the
 * line into that question in red, the second runs [action].
 */
class MenuItem(
    val label: String,
    val detail: String? = null,
    val danger: Boolean = false,
    val confirm: String? = null,
    val enabled: Boolean = true,
    val action: () -> Unit,
)

/**
 * What a long press offers (dev-plan M1): a slip of ledger paper with the choices, over a dimmed stage. It
 * stands in for scene-spec §2's options floating beside the card until M3 gives them their performance. A tap
 * outside or back closes it; a choice closes it and runs.
 */
@Composable
fun OptionMenu(title: String, subtitle: String? = null, items: List<MenuItem>, onDismiss: () -> Unit) {
    val rise = remember { Animatable(0f) }
    LaunchedEffect(Unit) { rise.animateTo(1f, tween(200, easing = FastOutSlowInEasing)) }
    var asking by remember { mutableStateOf<MenuItem?>(null) }
    BackHandler { if (asking != null) asking = null else onDismiss() }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = rise.value }
            .background(Color.Black.copy(alpha = .5f))
            .clickable(remember { MutableInteractionSource() }, indication = null) { onDismiss() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .navigationBarsPadding()
                .statusBarsPadding().padding(12.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .graphicsLayer { translationY = (1f - rise.value) * 40.dp.toPx() }
                .background(Ledger.paper, RoundedCornerShape(20.dp))
                .border(1.dp, Ledger.rule, RoundedCornerShape(20.dp))
                // The slip keeps its own taps from closing the menu.
                .clickable(remember { MutableInteractionSource() }, indication = null) { }
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 18.dp),
        ) {
            BasicText(title, style = Ledger.section, maxLines = 1)
            subtitle?.let { BasicText(it, style = Ledger.note, maxLines = 2, modifier = Modifier.padding(top = 2.dp)) }
            Box(Modifier.padding(top = 8.dp, bottom = 4.dp).fillMaxWidth().height(1.dp).background(Ledger.ink.copy(alpha = 0.45f)))
            for (item in items) {
                val pending = asking === item
                val ink = when {
                    !item.enabled -> Ledger.ink.copy(alpha = 0.3f)
                    item.danger || pending -> Ledger.red
                    else -> Ledger.ink
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .then(if (item.enabled) Modifier.clickable {
                            when {
                                item.confirm != null && !pending -> asking = item
                                else -> { onDismiss(); item.action() }
                            }
                        } else Modifier)
                        .heightIn(min = 48.dp).padding(vertical = 12.dp),
                ) {
                    BasicText(if (pending) item.confirm!! else item.label, style = Ledger.body.copy(color = ink))
                    val detail = if (pending) "再点一下确认" else item.detail
                    detail?.let { BasicText(it, style = Ledger.note.copy(color = if (pending) Ledger.red else Ledger.muted), modifier = Modifier.padding(top = 1.dp)) }
                }
            }
        }
    }
}

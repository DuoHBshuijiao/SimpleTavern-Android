package com.simpletavern.app.stage.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.simpletavern.app.stage.pages.ReaderPrefs
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.staticCompositionLocalOf

/** Move the entering content only. Underlying pages never become interactive during the transition. */
@Composable
internal fun Modifier.pageEntrance(): Modifier {
    val entry = remember { Animatable(0f) }
    LaunchedEffect(Unit) { entry.animateTo(1f, tween(170)) }
    return graphicsLayer {
        translationY = (1f - entry.value) * 12.dp.toPx()
        alpha = entry.value
    }
}

/** Shared management screen with a pinned title and unsaved-change protection. */
@Composable
fun LedgerPage(
    title: String,
    subtitle: String?,
    onClose: () -> Unit,
    dirty: Boolean = false,
    onSave: (() -> Unit)? = null,
    scrollContent: Boolean = true,
    saveLabel: String = "保存",
    pageWidth: Dp = 720.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    var asking by remember { mutableStateOf(false) }
    val close: () -> Unit = { if (dirty && onSave != null) asking = true else onClose() }
    BackHandler { if (asking) asking = false else close() }
    Box(
        Modifier.fillMaxSize().background(Ledger.paper)
            .clickable(remember { MutableInteractionSource() }, indication = null) { },
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = pageWidth).fillMaxSize().systemBarsPadding().imePadding().pageEntrance()) {
            val header = Modifier.fillMaxWidth().background(Ledger.panel).padding(horizontal = 12.dp, vertical = 6.dp)
            val closeButton: @Composable () -> Unit = {
                Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = close)
                    .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                    BasicText("关闭", style = Ledger.action)
                }
            }
            val stack = LocalConfiguration.current.screenWidthDp < 232 * LocalDensity.current.fontScale
            if (stack && onSave != null && subtitle != null) {
                // Reserve the full title width at large text sizes. Avoid two narrow four-line columns.
                Column(header) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(title, Modifier.weight(1f).padding(start = 6.dp), style = Ledger.title,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        closeButton()
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(subtitle, Modifier.weight(1f).padding(horizontal = 6.dp),
                            style = Ledger.note, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        LedgerButton(saveLabel, enabled = dirty, selected = dirty, onClick = onSave)
                    }
                }
            } else Row(header, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                    BasicText(title, style = Ledger.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    subtitle?.let { BasicText(it, style = Ledger.note, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                onSave?.let { save -> LedgerButton(saveLabel, enabled = dirty, selected = dirty) { save() } }
                closeButton()
            }
            if (asking) {
                Column(Modifier.padding(horizontal = 18.dp)) {
                    LedgerNote("有未保存的更改")
                    LedgerButtons {
                        LedgerButton(saveLabel) { asking = false; onSave?.invoke() }
                        LedgerButton("不保存", danger = true) { asking = false; onClose() }
                        LedgerButton("继续编辑") { asking = false }
                    }
                }
            }
            val area = if (scrollContent) Modifier.verticalScroll(rememberScrollState()).padding(bottom = 36.dp) else Modifier
            Column(Modifier.weight(1f).then(area).padding(horizontal = 18.dp)) {
                Spacer(Modifier.height(10.dp))
                content()
            }
        }
    }
}

/**
 * A labeled editor. Long fields grow with their text;
 * [onExpand] adds 「全屏写」 for writing long text with room and search ([FullEditor]).
 */
@Composable
fun LedgerField(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    hint: String? = null,
    singleLine: Boolean = false,
    password: Boolean = false,
    numeric: Boolean = false,
    onExpand: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(label, style = Ledger.label, modifier = Modifier.weight(1f))
            onExpand?.let { BasicText("全屏编辑", style = Ledger.action, modifier = Modifier.clickable(onClick = it).padding(8.dp, 12.dp)) }
        }
        Box(Modifier.fillMaxWidth().padding(top = 6.dp).background(Ledger.field, RoundedCornerShape(10.dp)).padding(12.dp)) {
            if (value.isEmpty() && hint != null) BasicText(hint, style = Ledger.body.copy(color = Ledger.muted))
            BasicTextField(
                value = value,
                onValueChange = onValue,
                textStyle = Ledger.body,
                singleLine = singleLine,
                maxLines = if (singleLine) 1 else 14,
                keyboardOptions = when {
                    password -> KeyboardOptions(keyboardType = KeyboardType.Password)
                    numeric -> KeyboardOptions(keyboardType = KeyboardType.Number)
                    else -> KeyboardOptions.Default
                },
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                cursorBrush = SolidColor(Ledger.ink),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** A question in the page's own words, answered by its buttons: [yes] (red when [danger]) or 「取消」. */
@Composable
fun LedgerConfirm(text: String, yes: String, danger: Boolean = true, onYes: () -> Unit, onNo: () -> Unit) {
    LedgerNote(text)
    LedgerButtons {
        LedgerButton(yes, danger = danger, onClick = onYes)
        LedgerButton("取消", onClick = onNo)
    }
}

/** A section heading, with a rule under it. */
@Composable
fun LedgerSection(title: String) {
    Column(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 6.dp)) {
        BasicText(title, style = Ledger.section)
        Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(1.dp).background(Ledger.rule))
    }
}

/** One line of the ledger: [text] and a smaller [detail] after it; tappable when [onClick] is given. */
@Composable
fun LedgerRow(text: String, detail: String? = null, picked: Boolean = false, onClick: (() -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp)).background(if (picked) Ledger.highlight else Color.Transparent)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .then(if (picked) Modifier.semantics { selected = true } else Modifier)
            .heightIn(min = 48.dp).padding(vertical = 12.dp, horizontal = 8.dp),
    ) {
        BasicText(text, style = Ledger.body)
        detail?.let { BasicText(it, style = Ledger.note, modifier = Modifier.padding(top = 2.dp)) }
    }
}

/** Plain explanatory text. */
@Composable
fun LedgerNote(text: String, modifier: Modifier = Modifier) {
    BasicText(text, style = Ledger.note, modifier = modifier.padding(vertical = 4.dp, horizontal = 4.dp))
}

@Composable
fun LedgerButton(label: String, danger: Boolean = false, enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    val ink = when { !enabled -> Ledger.muted; danger -> Ledger.red; selected -> Ledger.onAction; else -> Ledger.accent }
    val fill = when { !enabled -> Ledger.field; danger -> Ledger.red.copy(alpha = .1f); selected -> Ledger.actionFill; else -> Ledger.highlight }
    val surface by animateColorAsState(fill, tween(140), label = "操作状态")
    Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        BasicText(label, style = Ledger.action.copy(color = ink.copy(alpha = if (enabled) 1f else .55f)),
            modifier = Modifier.background(surface, RoundedCornerShape(10.dp)).padding(14.dp, 10.dp))
    }
}

/** Buttons side by side, wrapping onto the next line when they run out of room. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LedgerButtons(content: @Composable () -> Unit) {
    FlowRow(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

// Same ids and names as frontend/src/types/models.ts. Surfaces and brand colors from variables.css.
internal enum class Palette(
    val key: String, val label: String, val primary: Color, val accent: Color, val light: Color,
    val paper: Color, val panel: Color, val ink: Color, val muted: Color,
) {
    ROSE("rose", "雾玫瑰", Color(0xFFC58AA2), Color(0xFFD8A3B8), Color(0xFF774159),
        Color(0xFF151217), Color(0xEE271F2A), Color(0xFFFCF7FA), Color(0xFFB5A4AF)),
    BLUE("blue", "天青蓝", Color(0xFF3B82F6), Color(0xFF60A5FA), Color(0xFF234E91),
        Color(0xFF0F172A), Color(0xEE1E293B), Color(0xFFF8FAFC), Color(0xFF94A3B8)),
    GREEN("green", "鼠尾草", Color(0xFF63C89C), Color(0xFF84D8B2), Color(0xFF2B5846),
        Color(0xFF0E1616), Color(0xEE182626), Color(0xFFF4FBF8), Color(0xFF9AB1AB)),
    TEAL("teal", "青碧色", Color(0xFF58C4D8), Color(0xFF7BD5E5), Color(0xFF205A65),
        Color(0xFF0D1518), Color(0xEE16242A), Color(0xFFF5FBFD), Color(0xFF98ACB6)),
    VIOLET("violet", "雾紫色", Color(0xFF8F8CE8), Color(0xFFA9A6F5), Color(0xFF4C448C),
        Color(0xFF10131B), Color(0xEE1C2232), Color(0xFFF7F8FE), Color(0xFFA3A8C2)),
    AMBER("amber", "琥珀色", Color(0xFFD2B46C), Color(0xFFE0C78D), Color(0xFF744C20),
        Color(0xFF15130E), Color(0xEE262118), Color(0xFFFCFAF4), Color(0xFFB4AB97)),
    SUNSET("sunset", "落日紫", Color(0xFFC9B4EC), Color(0xFFDFD0F7), Color(0xFF62417B),
        Color(0xFF0F1026), Color(0xEE262448), Color(0xFFF7F5FF), Color(0xFFA8A4C9));

    val field = primary.copy(alpha = .12f).compositeOver(panel.copy(alpha = 1f))
    val bubble = primary.copy(alpha = .055f).compositeOver(panel.copy(alpha = 1f))
    val fill = primary.copy(alpha = .76f).compositeOver(paper)
    val foreground = if (fill.luminance() > .179f) Color.Black else Color.White
    val narration = primary.copy(alpha = .4f).compositeOver(ink)
    val lightNarration = light.copy(alpha = .4f).compositeOver(Color(0xFF20292B))
}

val LocalDark = staticCompositionLocalOf { true }

object Ledger {
    val dark @Composable get() = LocalDark.current
    private val palette @Composable get() = ReaderPrefs.palette
    val paper @Composable get() = if (dark) palette.paper else Color(0xFFF3F5F5)
    val panel @Composable get() = if (dark) palette.panel else Color(0xFFF8FAFA)
    val field @Composable get() = if (dark) palette.field else Color(0xFFE9EEEE)
    val bubble @Composable get() = if (dark) palette.bubble else Color.White
    val ink @Composable get() = if (dark) palette.ink else Color(0xFF20292B)
    val muted @Composable get() = if (dark) palette.muted else Color(0xFF536063)
    val red @Composable get() = if (dark) Color(0xFFFFA4AA) else Color(0xFFA32C42)
    val rule @Composable get() = ink.copy(alpha = .1f)
    val accent @Composable get() = if (dark) palette.accent else palette.light
    val highlight @Composable get() = accent.copy(alpha = if (dark) .14f else .10f)
    val actionFill @Composable get() = if (dark) palette.fill else palette.light
    val onAction @Composable get() = if (dark) palette.foreground else Color.White
    val narration @Composable get() = if (dark) palette.narration else palette.lightNarration
    val title @Composable get() = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = ink)
    val section @Composable get() = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = accent)
    val body @Composable get() = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, color = ink)
    val note @Composable get() = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, color = muted)
    val action @Composable get() = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, color = accent)
    val label @Composable get() = note.copy(fontWeight = FontWeight.Medium)
    val error @Composable get() = note.copy(color = red)
}

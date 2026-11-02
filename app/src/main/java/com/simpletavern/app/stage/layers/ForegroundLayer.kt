package com.simpletavern.app.stage.layers

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.stage.scene.CardType
import com.simpletavern.app.stage.scene.FrameStats
import com.simpletavern.app.stage.scene.Quality
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Foreground layer (scene-spec §16, layer 3): light around the rim of the screen, like a system assistant
 * being summoned. It runs once each time generation starts: from the bottom centre up both sides, meeting at
 * the top where the backdrop glow carries on, then dims away. Added on top of the stage surface; drawn only
 * while the sweep runs, so the window stays still the rest of the time. [sweep] is seconds since the sweep
 * started (negative or past [SWEEP_END]: nothing). Only [sweep] is read, so nothing redraws while it rests.
 */
@Composable
fun EdgeGlowLayer(sweep: State<Float>, palette: StagePalette, modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val shader = remember { RuntimeShader(EDGE_AGSL) }
    val brush = remember(shader) { ShaderBrush(shader) }
    val corner = with(LocalDensity.current) { 36.dp.toPx() }
    val reach = with(LocalDensity.current) { 12.dp.toPx() }
    Canvas(modifier.fillMaxSize()) {
        val s = sweep.value
        if (s < 0f || s > SWEEP_END) return@Canvas
        shader.setFloatUniform("uSize", size.width, size.height)
        shader.setFloatUniform("uSweep", s)
        shader.setFloatUniform("uCorner", corner)
        shader.setFloatUniform("uReach", reach)
        shader.setPalette(palette)
        drawRect(brush, blendMode = BlendMode.Plus)
    }
}

/** Seconds from the start of the rim sweep until it has faded out completely; matches the shader. */
const val SWEEP_END = 2.1f

/**
 * Development frame-time readout in the corner (stage 0), with switches to find where GPU time goes:
 * tap a switch to cycle it. The first line is current / fastest refresh rate; the last switch changes how the
 * app asks for a high refresh rate. GPU time is only comparable at the same refresh rate: the GPU clocks down
 * until the frame just fits, so at 60 Hz it reads ~14 ms whatever is switched off.
 */
@Composable
fun FrameHud(
    stats: State<FrameStats>,
    quality: Quality,
    onQuality: (Quality) -> Unit,
    refreshLabel: String,
    onRefresh: () -> Unit,
    /** At the bottom of the screen instead of the top left (a session's header has the top). */
    atBottom: Boolean = false,
    /** A long press on the readings: the test bench (dev/TestBench.kt). */
    onLongPress: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val s by stats
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp, color = Color(0x99E8E0D0))
    Box(modifier.fillMaxSize()) {
        val place = if (atBottom) Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(start = 10.dp, bottom = 4.dp)
            else Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 10.dp, top = 4.dp)
        Column(place) {
            BasicText(
                // The last line names the card fonts in use, to check on the phone that Chinese got the serif.
                text = "%.0f/%.0fHz  %.0ffps  %.1fms  max %.1f\nGPU %.1fms  jank %d/s  skip %d/s\n%s".format(
                    s.refreshHz, s.maxHz, s.fps, s.frameMs, s.worstMs, s.gpuMs, s.janksPerSecond, s.skipsPerSecond, CardType.description,
                ),
                style = style,
                modifier = if (onLongPress == null) Modifier else Modifier.pointerInput(onLongPress) { detectTapGestures(onLongPress = { onLongPress() }) },
            )
            // In a session the hand card holds the bottom middle, so the switches stack up at the left.
            val switches: @Composable (@Composable () -> Unit) -> Unit = { content ->
                if (atBottom) Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
                else Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) { content() }
            }
            switches {
                val q = quality
                Switch("MSAA " + if (q.msaa) "开" else "关", style) { onQuality(q.copy(msaa = !q.msaa)) }
                Switch("辉光 " + if (q.bloom) "开" else "关", style) { onQuality(q.copy(bloom = !q.bloom)) }
                if (atBottom) Switch("补光 " + if (q.fill) "开" else "关", style) { onQuality(q.copy(fill = !q.fill)) }
                Switch("阴影 " + q.shadows.label, style) {
                    onQuality(q.copy(shadows = Quality.Shadows.entries[(q.shadows.ordinal + 1) % Quality.Shadows.entries.size]))
                }
                Switch("%d%%".format((q.scale * 100).roundToInt()), style) {
                    val i = SCALES.indexOfFirst { abs(it - q.scale) < 0.01f }
                    onQuality(q.copy(scale = SCALES[(i + 1) % SCALES.size]))
                }
                Switch("高刷 $refreshLabel", style, onRefresh)
            }
        }
    }
}

private val SCALES = listOf(1f, 0.85f, 0.7f)

@Composable
private fun Switch(label: String, style: TextStyle, onClick: () -> Unit) {
    BasicText(
        text = label,
        style = style,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0x33E8E0D0))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}

private const val EDGE_AGSL = """
uniform float2 uSize;
uniform float uSweep;
uniform float uCorner;
uniform float uReach;
uniform float3 uC0;
uniform float3 uC1;
uniform float3 uC2;

const float TAU = 6.2831853;

// Signed distance to the screen's rounded outline (negative inside).
float sdRound(float2 p, float2 hs, float r) {
    float2 q = abs(p) - hs + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

// Same cyclic blend as the backdrop, so the rim and the top glow share their colours.
float3 palette(float s) {
    float w0 = 0.5 + 0.5 * cos(TAU * s);
    float w1 = 0.5 + 0.5 * cos(TAU * (s - 0.3333));
    float w2 = 0.5 + 0.5 * cos(TAU * (s - 0.6667));
    w0 *= w0 * w0; w1 *= w1 * w1; w2 *= w2 * w2;
    return (uC0 * w0 + uC1 * w1 + uC2 * w2) / (w0 + w1 + w2);
}

half4 main(float2 fc) {
    float2 c = uSize * 0.5;
    float2 p = fc - c;
    float d = max(-sdRound(p, c, uCorner), 0.0);
    // The glow is a few reaches deep; the middle of the screen costs nothing.
    float reachOut = uReach * 9.0;
    if (d > reachOut) return half4(0.0);

    // Distance along the rim from the bottom centre, up either side, to the top centre, as 0..1, measured
    // on a rounded path with wide corners (radius R) that runs along the screen edges. Each pixel takes the
    // position of its nearest point on that path, so the front crosses the edges square and fans smoothly
    // round the corners instead of cutting across them. Only pixels further than R from every edge (dark
    // anyway, see reachOut) can see the seam between the top and bottom halves.
    float R = 0.5 * min(c.x, c.y);
    float hx = c.x - R;
    float hy = c.y - R;
    float ax = abs(p.x);
    float L = 2.0 * (hx + hy) + 3.1415927 * R;
    float along;
    if (ax <= hx) along = p.y >= 0.0 ? ax : L - ax;
    else if (abs(p.y) <= hy) along = hx + 1.5707963 * R + (hy - p.y);
    else if (p.y > 0.0) along = hx + R * atan(ax - hx, p.y - hy);
    else along = hx + 1.5707963 * R + 2.0 * hy + R * atan(-p.y - hy, ax - hx);
    float s = along / L;

    // The head rises fast and slows into the top, a little past it so the two halves meet and merge.
    float u = clamp(uSweep / 1.05, 0.0, 1.0);
    float head = 1.08 * (1.0 - pow(1.0 - u, 2.2));
    float behind = head - s;
    float lit = smoothstep(-0.015, 0.05, behind);
    float trail = 0.3 + 0.7 * exp(-behind * 3.0);
    float flare = exp(-behind * behind / 0.0016) * (1.0 - 0.6 * u);
    // Once the head has arrived the whole rim dims away.
    float fade = 1.0 - smoothstep(0.75, 2.1, uSweep);
    float level = (lit * trail + flare) * fade;

    float core = exp(-d / (uReach * 0.2));
    float halo = exp(-d / (uReach * (1.0 + 0.8 * flare)));
    float a = (core * 0.55 + halo * 0.35) * level * (1.0 - smoothstep(reachOut * 0.6, reachOut, d));
    float3 col = palette(s * 1.4 - uSweep * 0.35);
    col = mix(col, float3(1.0), 0.35 * flare);
    // Composited over the stage surface below the window. Premultiplied colour must not exceed alpha (the
    // compositor clamps it, which turns the glow grey), so alpha follows the brightest channel.
    a = min(a, 1.0);
    return half4(half3(col * a), half(a * max(col.r, max(col.g, col.b))));
}
"""

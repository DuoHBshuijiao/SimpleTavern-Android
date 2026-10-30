package com.simpletavern.app.stage.scene

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The session column (scene-spec §9), ported from the three.js preview's `layout`: every card's pose is a
 * function of its index minus the reading position [s], so scrolling, flinging and settling act on one number.
 *
 * Older cards (above) turn face down and stack upwards, newer ones (below) turn face up and stack downwards;
 * the card at [s] stands facing the camera. Both stacks sit back from the reading slot. Near [s] the cards
 * float apart; how many float, and how far apart, grows with [activity] (0 at rest, 1 while dragging).
 *
 * Coordinates are relative to the reading slot, card units ([Card]). Angles are about X: positive turns the
 * face down (top edge towards the camera), negative turns it up.
 */
class ColumnLayout {
    var count = 0
        private set
    var y = FloatArray(0); private set
    var z = FloatArray(0); private set
    var angle = FloatArray(0); private set
    private var half = FloatArray(0)

    fun layout(n: Int, s: Float, activity: Float) {
        if (n != count) {
            count = n
            y = FloatArray(n); z = FloatArray(n); angle = FloatArray(n); half = FloatArray(n)
        }
        if (n == 0) return
        val floating = FLOAT_N + activity * 2.2f
        val gap = FLOAT_GAP * (1f + activity * 0.5f)
        for (i in 0 until n) {
            val a = angleOf(i - s)
            angle[i] = a
            half[i] = Card.H / 2 * abs(cos(a))
            z[i] = -STACK_BACK * abs(sin(a))
        }
        // Distance between the centres of neighbours i and i + 1.
        fun spacing(i: Int): Float {
            val mid = abs(i + 0.5f - s)
            val w = 1f - Motion.smooth(floating - 0.5f, floating + 0.5f, mid)
            return half[i] + Motion.mix(Card.THICK, gap, w) + half[i + 1]
        }
        val k = s.roundToInt().coerceIn(0, n - 1)
        val rk = k - s
        y[k] = when {
            rk > 0 && k > 0 -> -rk * spacing(k - 1)
            rk <= 0 && k < n - 1 -> -rk * spacing(k)
            else -> 0f
        }
        for (j in k + 1 until n) y[j] = y[j - 1] - spacing(j - 1)
        for (j in k - 1 downTo 0) y[j] = y[j + 1] + spacing(j)
    }

    companion object {
        /** Cards floating either side of the reading position at rest. */
        const val FLOAT_N = 2.5f
        const val FLOAT_GAP = 0.07f
        /** How far the stacks sit behind the reading slot. */
        const val STACK_BACK = 0.42f

        fun angleOf(rel: Float): Float {
            val a = (PI.toFloat() / 2) * (1f - exp(-1.25f * abs(rel)))
            return if (rel > 0) -a else a
        }
    }
}

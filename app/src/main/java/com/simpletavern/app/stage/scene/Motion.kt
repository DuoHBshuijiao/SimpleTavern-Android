package com.simpletavern.app.stage.scene

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Cards have mass: everything moves on springs near critical damping (scene-spec §19).
 *
 * [step] is the closed-form response of a spring released from rest at 0 towards 1, so scripted shots
 * are a pure function of time and can be frozen at any instant for screenshots.
 * [Spring] is the integrated form for things driven by the finger, which can be interrupted and reversed.
 */
object Motion {
    /** Unit step response at time [t] (seconds) for natural frequency [omega] (rad/s) and damping ratio [zeta] ≤ 1. */
    fun step(t: Float, omega: Float, zeta: Float): Float {
        if (t <= 0f) return 0f
        val z = zeta.coerceAtMost(1f)
        if (z >= 0.999f) return 1f - exp(-omega * t) * (1f + omega * t)
        val wd = omega * sqrt(1f - z * z)
        return 1f - exp(-z * omega * t) * (cos(wd * t) + z * omega / wd * sin(wd * t))
    }

    fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
}

class Spring(var value: Float = 0f, var omega: Float = 9f, var zeta: Float = 0.85f) {
    var target = value
    var velocity = 0f

    fun advance(dt: Float) {
        if (dt <= 0f) return
        val n = (dt * 240f).toInt().coerceIn(1, 16)
        val h = dt / n
        repeat(n) {
            val a = -omega * omega * (value - target) - 2f * zeta * omega * velocity
            velocity += a * h
            value += velocity * h
        }
    }
}

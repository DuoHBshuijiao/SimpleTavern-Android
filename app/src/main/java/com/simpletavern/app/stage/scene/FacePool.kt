package com.simpletavern.app.stage.scene

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.android.filament.Engine
import com.google.android.filament.Texture
import com.google.android.filament.android.TextureHelper
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full-resolution faces for the cards near the reading position (scene-spec §21): a fixed set of slots, each
 * with its own art texture and the shared finish. Faces are painted on one background thread, nearest first,
 * and at most one is uploaded per frame, so flinging through hundreds of cards never stalls a frame on
 * painting or on a burst of uploads. A card whose face is not ready yet shows [blank].
 *
 * What a card's face shows is a [P] (equal values print the same face), asked of [orderOf] on the frame thread
 * every frame: when it changes (a reply being written, another version, where the card was read to) the face
 * is printed again while the old one stays up. A card that keeps changing is printed at most every
 * [REPAINT_MS], so a streaming reply never hogs the painter.
 */
class FacePool<P : Any>(
    private val engine: Engine,
    private val finish: Texture,
    private val blank: CardSide,
    slots: Int,
    /** Prints a face; called on the painting thread. */
    private val paint: (P) -> Bitmap,
) {
    /** What card i shows now, or null for none. */
    var orderOf: (Int) -> P? = { null }

    private inner class Slot {
        val texture: Texture = Texture.Builder()
            .width(CardPrint.PX_W).height(CardPrint.PX_H)
            .levels(0xff)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(Texture.InternalFormat.SRGB8_A8)
            .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
            .build(engine)
        val side = CardSide(texture, finish)
        var index = -1
        /** Bumped on every reassignment and every new print, so a stale print is dropped. */
        var generation = 0
        var ready = false
        /** What the uploaded face shows, and what was last sent to the painter. */
        var painted: P? = null
        var queued: P? = null
        var busy = false
        var queuedAt = 0L
    }

    private inner class Painted(val slot: Slot, val generation: Int, val order: P, val bitmap: Bitmap)

    private val slots = List(slots) { Slot() }
    private val byIndex = HashMap<Int, Slot>()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "stage-faces").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val done = ConcurrentLinkedQueue<Painted>()
    /** Bitmaps handed to Filament, freed a few frames later once the upload has surely been consumed. */
    private val uploaded = ArrayDeque<Pair<Int, Bitmap>>()
    private var frame = 0
    @Volatile private var closed = false

    /** Keeps the [slots] cards nearest [s] (of [count]) painted and up to date. Call once a frame. */
    fun update(s: Float, count: Int) {
        val radius = slots.size / 2
        val k = s.roundToInt()
        keep((k - radius..k + radius).filter { it in 0 until count }.sortedBy { abs(it - s) })
    }

    /** Keeps the cards [wanted] (most wanted first, at most one per slot) painted and up to date. Call once a frame. */
    fun keep(wanted: List<Int>) {
        frame++
        val now = SystemClock.uptimeMillis()
        for (i in wanted) {
            val existing = byIndex[i]
            if (existing != null) {
                val want = orderOf(i) ?: continue
                if (want != existing.queued && !existing.busy && now - existing.queuedAt >= REPAINT_MS) queue(existing, want)
                continue
            }
            // A slot no wanted card holds: unassigned first, then the one whose card is furthest from this one.
            val slot = slots.filter { it.index !in wanted }.maxByOrNull { if (it.index < 0) Int.MAX_VALUE else abs(it.index - i) } ?: break
            if (slot.index >= 0) byIndex.remove(slot.index)
            slot.index = i
            slot.ready = false
            slot.painted = null
            slot.queued = null
            slot.busy = false
            slot.generation++
            byIndex[i] = slot
            orderOf(i)?.let { queue(slot, it) }
        }
        done.poll()?.let { p ->
            val slot = p.slot
            if (closed || slot.generation != p.generation) p.bitmap.recycle()
            else {
                TextureHelper.setBitmap(engine, slot.texture, 0, p.bitmap)
                slot.texture.generateMipmaps(engine)
                slot.ready = true
                slot.painted = p.order
                slot.busy = false
                uploaded.addLast(frame to p.bitmap)
            }
        }
        while (uploaded.isNotEmpty() && frame - uploaded.first().first > 4) uploaded.removeFirst().second.recycle()
    }

    private fun queue(slot: Slot, order: P) {
        val generation = ++slot.generation
        slot.queued = order
        slot.busy = true
        slot.queuedAt = SystemClock.uptimeMillis()
        executor.execute {
            if (closed || slot.generation != generation) return@execute
            done.add(Painted(slot, generation, order, paint(order)))
        }
    }

    /** Whether card [i]'s face is up and shows [order]. */
    fun shows(i: Int, order: P?): Boolean = order != null && byIndex[i]?.let { it.ready && it.painted == order } ?: false

    /** Whether card [i]'s face is up and shows what [orderOf] says now. */
    fun current(i: Int): Boolean = shows(i, orderOf(i))

    fun sideFor(i: Int): CardSide = byIndex[i]?.takeIf { it.ready }?.side ?: blank

    fun destroy() {
        closed = true
        executor.shutdownNow()
        engine.flushAndWait()
        while (true) done.poll()?.bitmap?.recycle() ?: break
        uploaded.forEach { it.second.recycle() }
        slots.forEach { engine.destroyTexture(it.texture) }
    }

    companion object {
        const val REPAINT_MS = 90L
    }
}

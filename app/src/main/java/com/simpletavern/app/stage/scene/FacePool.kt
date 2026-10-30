package com.simpletavern.app.stage.scene

import android.graphics.Bitmap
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
 * painting or on a burst of uploads. A card whose face is not ready yet shows [blank]. Each face is printed
 * scrolled to where [scrollOf] says that card was last read to.
 */
class FacePool(
    private val engine: Engine,
    private val finish: Texture,
    private val blank: CardSide,
    slots: Int,
    /** What to print for card [i], its body scrolled down by the given preview units; called on the painting thread. */
    private val paint: (Int, Float) -> Bitmap,
) {
    /** Where card i was last read to; asked on the frame thread when its face is queued. */
    var scrollOf: (Int) -> Float = { 0f }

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
        /** Bumped on every reassignment, so a face painted for the previous card is dropped. */
        var generation = 0
        var ready = false
        /** The scroll the uploaded face was printed at. */
        var scroll = 0f
    }

    private inner class Painted(val slot: Slot, val generation: Int, val scroll: Float, val bitmap: Bitmap)

    private val slots = List(slots) { Slot() }
    private val byIndex = HashMap<Int, Slot>()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "stage-faces").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val done = ConcurrentLinkedQueue<Painted>()
    /** Bitmaps handed to Filament, freed a few frames later once the upload has surely been consumed. */
    private val uploaded = ArrayDeque<Pair<Int, Bitmap>>()
    private var frame = 0
    @Volatile private var closed = false

    /** Keeps the [slots] cards nearest [s] (of [count]) painted. Call once a frame. */
    fun update(s: Float, count: Int) {
        frame++
        val radius = slots.size / 2
        val k = s.roundToInt()
        val wanted = (k - radius..k + radius).filter { it in 0 until count }.sortedBy { abs(it - s) }
        for (i in wanted) {
            if (byIndex.containsKey(i)) continue
            val slot = slots.filter { it.index !in wanted }.maxByOrNull { if (it.index < 0) Float.MAX_VALUE else abs(it.index - s) } ?: break
            if (slot.index >= 0) byIndex.remove(slot.index)
            slot.index = i
            slot.ready = false
            byIndex[i] = slot
            queue(slot)
        }
        done.poll()?.let { p ->
            val slot = p.slot
            if (closed || slot.generation != p.generation) p.bitmap.recycle()
            else {
                TextureHelper.setBitmap(engine, slot.texture, 0, p.bitmap)
                slot.texture.generateMipmaps(engine)
                slot.ready = true
                slot.scroll = p.scroll
                uploaded.addLast(frame to p.bitmap)
            }
        }
        while (uploaded.isNotEmpty() && frame - uploaded.first().first > 4) uploaded.removeFirst().second.recycle()
    }

    private fun queue(slot: Slot) {
        val i = slot.index
        val generation = ++slot.generation
        val scroll = scrollOf(i)
        executor.execute {
            if (closed || slot.generation != generation) return@execute
            done.add(Painted(slot, generation, scroll, paint(i, scroll)))
        }
    }

    /** Prints card [i] again, scrolled to where [scrollOf] now says; its present face shows until then. */
    fun repaint(i: Int) { byIndex[i]?.let(::queue) }

    /** Whether card [i]'s face is up, printed scrolled to [scroll]. */
    fun shows(i: Int, scroll: Float): Boolean = byIndex[i]?.let { it.ready && it.scroll == scroll } ?: false

    fun sideFor(i: Int): CardSide = byIndex[i]?.takeIf { it.ready }?.side ?: blank

    fun destroy() {
        closed = true
        executor.shutdownNow()
        engine.flushAndWait()
        while (true) done.poll()?.bitmap?.recycle() ?: break
        uploaded.forEach { it.second.recycle() }
        slots.forEach { engine.destroyTexture(it.texture) }
    }
}

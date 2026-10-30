package com.simpletavern.app.stage.scene

import android.content.res.AssetManager
import com.google.android.filament.Engine
import com.google.android.filament.IndirectLight
import com.google.android.filament.Texture
import com.google.android.filament.utils.KTX1Loader
import java.nio.ByteBuffer

/**
 * The studio's reflections: a dark room with a large softbox overhead, a softer one behind the camera (so foil
 * facing the lens catches light), a thin strip just off-axis behind it, and two rim strips. Painted and
 * prefiltered offline by `tools/studio-light/studio.py` (Filament's cmgen) into `assets/ibl/studio_ibl.ktx`;
 * prefiltering on the phone blocked the main thread for over a second at startup. Irradiance is the spherical
 * harmonics cmgen stores alongside.
 *
 * [read] the file on any thread; build this on the render thread.
 */
class StudioLight(engine: Engine, ktx: ByteBuffer) {
    private val bundle = KTX1Loader.createIndirectLight(engine, ktx)
    val indirect: IndirectLight = bundle.indirectLight!!
    val reflections: Texture = bundle.cubemap!!

    fun destroy(engine: Engine) {
        engine.destroyIndirectLight(indirect)
        engine.destroyTexture(reflections)
    }

    companion object {
        fun read(assets: AssetManager): ByteBuffer {
            val bytes = assets.open("ibl/studio_ibl.ktx").use { it.readBytes() }
            return ByteBuffer.allocateDirect(bytes.size).put(bytes).also { it.rewind() }
        }
    }
}

package com.simpletavern.app.stage.scene

import android.content.res.AssetManager
import com.google.android.filament.Box
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.Material
import com.google.android.filament.RenderableManager
import com.google.android.filament.VertexBuffer
import com.google.android.filament.View
import com.google.android.filament.Viewport
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The backdrop layer (scene-spec §16, layer 1) as a Filament view of its own: one full-screen quad running
 * `backdrop.mat`, drawn first each frame with post-processing off, so the scene view composites over it in
 * the same swap chain. Keeping it inside Filament lets the stage use an opaque SurfaceView: no second
 * full-screen shader in the UI toolkit and no TextureView copy every frame.
 */
class BackdropPass(private val engine: Engine, assets: AssetManager, camera: Camera) {
    val view: View = engine.createView()
    private val scene = engine.createScene()
    private val entity = EntityManager.get().create()
    private val material: Material
    private val instance get() = material.defaultInstance
    private val vertices: VertexBuffer
    private val indices: IndexBuffer

    init {
        view.scene = scene
        view.camera = camera
        view.setPostProcessingEnabled(false)
        view.setShadowingEnabled(false)

        val bytes = assets.open("materials/backdrop.filamat").use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).put(bytes).also { it.rewind() }
        material = Material.Builder().payload(buf, buf.remaining()).build(engine)

        // Clip-space corners; the material's vertex domain is the device, so the camera never moves it.
        val corners = floatArrayOf(-1f, -1f, 0f, 1f, -1f, 0f, 1f, 1f, 0f, -1f, 1f, 0f)
        vertices = VertexBuffer.Builder()
            .vertexCount(4)
            .bufferCount(1)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 12)
            .build(engine)
        vertices.setBufferAt(engine, 0, ByteBuffer.allocateDirect(corners.size * 4).order(ByteOrder.nativeOrder()).also {
            it.asFloatBuffer().put(corners); it.rewind()
        })
        indices = IndexBuffer.Builder().indexCount(6).bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine)
        indices.setBuffer(engine, ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()).also {
            it.asShortBuffer().put(shortArrayOf(0, 1, 2, 0, 2, 3)); it.rewind()
        })
        RenderableManager.Builder(1)
            .boundingBox(Box(0f, 0f, 0f, 1f, 1f, 1f))
            .culling(false)
            .castShadows(false)
            .receiveShadows(false)
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vertices, indices)
            .material(0, instance)
            .build(engine, entity)
        scene.addEntity(entity)
    }

    fun resize(width: Int, height: Int) {
        view.viewport = Viewport(0, 0, width, height)
        instance.setParameter("size", width.toFloat(), height.toFloat())
    }

    /** [energy] 0 idle .. 1 generating; [flow] is the band's phase in seconds of motion, see [flowSpeed]. */
    fun update(time: Float, energy: Float, flow: Float) {
        instance.setParameter("time", time)
        instance.setParameter("energy", energy)
        instance.setParameter("flow", flow)
    }

    /** The character's theme colour and two neighbours as sRGB components 0..1, flattened: r0 g0 b0 r1 g1 b1 r2 g2 b2. */
    fun setPalette(rgb: FloatArray) {
        instance.setParameter("c0", rgb[0], rgb[1], rgb[2])
        instance.setParameter("c1", rgb[3], rgb[4], rgb[5])
        instance.setParameter("c2", rgb[6], rgb[7], rgb[8])
    }

    fun destroy() {
        scene.remove(entity)
        engine.destroyEntity(entity)
        EntityManager.get().destroy(entity)
        engine.destroyVertexBuffer(vertices)
        engine.destroyIndexBuffer(indices)
        engine.destroyMaterial(material)
        engine.destroyView(view)
        engine.destroyScene(scene)
    }

    companion object {
        /** How fast the glow flows at a given energy; the renderer integrates this into the flow phase. */
        fun flowSpeed(energy: Float) = 0.45f + 0.55f * energy
    }
}

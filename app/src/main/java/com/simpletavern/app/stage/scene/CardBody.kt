package com.simpletavern.app.stage.scene

import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Material
import com.google.android.filament.RenderableManager
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler

/** Art and finish textures for one printed side, shared by every card or stack that shows it. */
class CardSide(val art: Texture, val finish: Texture)

/**
 * How a card is bent: it wraps round a cylinder of [radius] starting [start] along the in-plane direction
 * ([dirX], [dirY]), through [angle] radians (positive lifts towards the face, negative towards the back), then
 * carries on straight. Card-local units (see [Card]); the shader side is `materials/card_bend.inc`.
 */
data class Curl(
    val dirX: Float = 0f,
    val dirY: Float = 1f,
    val start: Float = 0f,
    val angle: Float = 0f,
    val radius: Float = 0.1f,
) {
    companion object {
        val FLAT = Curl()
    }
}

/**
 * One card, or a tight stack drawn as one solid block (scene-spec §20): the shared [CardMesh] with its own
 * material instances, so each body has its own thickness and bend without touching the vertex buffer.
 * A stack shows its back on one side, its face on the other, and the gilt edge with one seam per card.
 */
class CardBody(
    private val engine: Engine,
    mesh: CardMesh,
    cardMaterial: Material,
    edgeMaterial: Material,
    cards: Int = 1,
    /** Most cards this body will ever hold; sizes the culling box. */
    maxCards: Int = cards,
    /** Whether it will be curled, which lifts part of it off its plane. */
    bends: Boolean = false,
) {
    val entity: Int = EntityManager.get().create()
    private val face = cardMaterial.createInstance()
    private val back = cardMaterial.createInstance()
    private val edge = edgeMaterial.createInstance()
    private val all = listOf(face, back, edge)

    var cards: Int = 0
        set(value) {
            field = value.coerceAtLeast(1)
            all.forEach { it.setParameter("thickness", thickness) }
            edge.setParameter("layers", field.toFloat())
        }

    /** Face to back, in world units. */
    val thickness get() = cards * Card.THICK

    var curl: Curl = Curl.FLAT
        set(value) {
            field = value
            for (mi in all) {
                mi.setParameter("curl", value.dirX, value.dirY, value.start, value.angle)
                mi.setParameter("curlRadius", value.radius)
            }
        }

    init {
        for (mi in listOf(face, back)) {
            mi.setParameter("foil", Card.GOLD_F0[0], Card.GOLD_F0[1], Card.GOLD_F0[2])
            mi.setParameter("wear", 0f)
        }
        edge.setParameter("gold", Card.GOLD_F0[0] * 0.92f, Card.GOLD_F0[1] * 0.9f, Card.GOLD_F0[2] * 0.85f)
        edge.setParameter("roughness", 0.3f)
        this.cards = cards
        curl = Curl.FLAT

        val halfZ = if (bends) Card.H * 0.5f else maxCards * Card.THICK * 0.5f + 0.001f
        RenderableManager.Builder(3)
            .boundingBox(Box(0f, 0f, 0f, Card.W / 2, Card.H / 2, halfZ))
            .geometry(CardMesh.FACE, RenderableManager.PrimitiveType.TRIANGLES, mesh.vertexBuffer, mesh.indexBuffer, mesh.parts[0][0], mesh.parts[0][1])
            .geometry(CardMesh.BACK, RenderableManager.PrimitiveType.TRIANGLES, mesh.vertexBuffer, mesh.indexBuffer, mesh.parts[1][0], mesh.parts[1][1])
            .geometry(CardMesh.EDGE, RenderableManager.PrimitiveType.TRIANGLES, mesh.vertexBuffer, mesh.indexBuffer, mesh.parts[2][0], mesh.parts[2][1])
            .material(CardMesh.FACE, face)
            .material(CardMesh.BACK, back)
            .material(CardMesh.EDGE, edge)
            .castShadows(true)
            .receiveShadows(true)
            .build(engine, entity)
    }

    /** Must be called before the body is added to a scene. */
    fun print(faceSide: CardSide, backSide: CardSide, sampler: TextureSampler) {
        face.setParameter("art", faceSide.art, sampler)
        face.setParameter("finish", faceSide.finish, sampler)
        back.setParameter("art", backSide.art, sampler)
        back.setParameter("finish", backSide.finish, sampler)
    }

    fun destroy() {
        engine.destroyEntity(entity)
        EntityManager.get().destroy(entity)
        all.forEach(engine::destroyMaterialInstance)
    }
}

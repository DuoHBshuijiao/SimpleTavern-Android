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
 * Scrolling text for a face: a strip [texture] holding a whole body laid out for [window], [height] tall in
 * preview units, scrolled down by [scroll].
 */
class TextLayer(val texture: Texture, val height: Float, val window: CardPrint.Window, val strip: CardPrint.Strip) {
    var scroll = 0f
    val maxScroll get() = (height - window.h).coerceAtLeast(0f)
}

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
            for (suffix in listOf("", "2")) {
                mi.setParameter("textWindow$suffix", 0f, 0f, 0f, 0f)
                mi.setParameter("textView$suffix", 0f, 0f, 0f, 0f)
                mi.setParameter("textFade$suffix", 0f, 0f)
            }
            mi.setParameter("textMix", 0f)
        }
        edge.setParameter("gold", Card.GOLD_F0[0] * 0.92f, Card.GOLD_F0[1] * 0.9f, Card.GOLD_F0[2] * 0.85f)
        edge.setParameter("roughness", 0.3f)
        all.forEach { it.setParameter("glow", 0f); it.setParameter("dim", 0f) }
        edge.setParameter("wear", 0f)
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
        printFace(faceSide, sampler)
        printedBack = null
        printBack(backSide, sampler)
        // Every sampler must be bound; the scrolling-text ones only matter while showText is on.
        for (name in listOf("blank", "text", "text2")) face.setParameter(name, faceSide.art, sampler)
    }

    /** Changes only the back (a deck on the floor given another session's). */
    fun printBack(side: CardSide, sampler: TextureSampler) {
        if (side === printedBack) return
        printedBack = side
        back.setParameter("art", side.art, sampler)
        back.setParameter("finish", side.finish, sampler)
        for (name in listOf("blank", "text", "text2")) back.setParameter(name, side.art, sampler)
    }

    private var printedBack: CardSide? = null

    /**
     * Shows scrolling text on the face (see card.mat): [first] in its window, crossfading by [mix] to [second];
     * both null shows the printed face again. [blank] is the face without text, laid under the windows.
     */
    fun showText(first: TextLayer?, second: TextLayer?, mix: Float, blank: CardSide, sampler: TextureSampler) {
        layer(0, first, blank, sampler)
        layer(1, second, blank, sampler)
        if (first != null || second != null) {
            if (blank.art !== textBlank) { textBlank = blank.art; face.setParameter("blank", blank.art, sampler) }
            face.setParameter("textMix", if (first == null) 1f else if (second == null) 0f else mix)
        }
    }

    private val textStrips = arrayOfNulls<com.google.android.filament.Texture>(2)
    private var textBlank: com.google.android.filament.Texture? = null

    private fun layer(i: Int, layer: TextLayer?, blank: CardSide, sampler: TextureSampler) {
        val suffix = if (i == 0) "" else "2"
        if (layer == null) {
            if (textStrips[i] != null) {
                // Unbind the strip too: it is destroyed once no card shows it.
                face.setParameter("textView$suffix", 0f, 0f, 0f, 0f)
                face.setParameter("text$suffix", blank.art, sampler)
                textStrips[i] = null
            }
            return
        }
        if (layer.texture !== textStrips[i]) {
            textStrips[i] = layer.texture
            face.setParameter("text$suffix", layer.texture, sampler)
            val w = layer.window
            face.setParameter("textWindow$suffix", w.u0, w.v0, w.u1, w.v1)
        }
        val band = CardPrint.FADE_BAND
        face.setParameter("textView$suffix", layer.scroll / layer.height, w(layer) / layer.height, band / w(layer), 1f)
        face.setParameter("textFade$suffix", (layer.scroll / band).coerceIn(0f, 1f), ((layer.height - layer.scroll - w(layer)) / band).coerceIn(0f, 1f))
    }

    private fun w(layer: TextLayer) = layer.window.h

    /** Changes only the face, e.g. when a pooled card is given another message. */
    fun printFace(side: CardSide, sampler: TextureSampler) {
        if (side === printedFace) return
        printedFace = side
        face.setParameter("art", side.art, sampler)
        face.setParameter("finish", side.finish, sampler)
    }

    private var printedFace: CardSide? = null

    /** How strongly the foil and the gilt edge glow (a card being written); 0 for none. */
    var glow = 0f
        set(value) {
            if (field == value) return
            field = value
            all.forEach { it.setParameter("glow", value) }
        }

    /** How oxidised its gilt is (scene-spec §3: a deck not played for a long while), 0 bright to 1. */
    var wear = 0f
        set(value) {
            if (field == value) return
            field = value
            all.forEach { it.setParameter("wear", value) }
        }

    /** How far it has faded into the dark, 0 lit to 1 black. */
    var dim = 0f
        set(value) {
            if (field == value) return
            field = value
            all.forEach { it.setParameter("dim", value) }
        }

    /** Whether it throws a shadow on what is behind it. */
    var castsShadow = true
        set(value) {
            if (field == value) return
            field = value
            engine.renderableManager.let { it.setCastShadows(it.getInstance(entity), value) }
        }

    fun destroy() {
        engine.destroyEntity(entity)
        EntityManager.get().destroy(entity)
        all.forEach(engine::destroyMaterialInstance)
    }
}

package com.simpletavern.app.stage.scene

import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.IndexBuffer
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.VertexBuffer
import com.google.android.filament.VertexBuffer.AttributeType
import com.google.android.filament.VertexBuffer.VertexAttribute
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * World units: 1 = 10 cm, so a poker card is 0.63 × 0.88 and 0.3 mm thick.
 * The card lies in the XY plane, face towards +Z, top edge at +Y.
 */
object Card {
    const val W = 0.63f
    const val H = 0.88f
    const val THICK = 0.003f
    const val CORNER = 0.035f
    /** Linear F0 of gold leaf: the foil on the print and the gilt edge. */
    val GOLD_F0 = floatArrayOf(1.0f, 0.77f, 0.34f)
}

/**
 * One mesh, three parts: [FACE], [BACK], [EDGE], each drawn with its own material instance. Shared by every
 * card and stack; the vertex shader sets the thickness and the bend ([CardBody]).
 */
class CardMesh private constructor(
    val vertexBuffer: VertexBuffer,
    val indexBuffer: IndexBuffer,
    /** (offset, count) into the index buffer for each part. */
    val parts: Array<IntArray>,
    val bounds: Box,
) {
    fun destroy(engine: Engine) {
        engine.destroyVertexBuffer(vertexBuffer)
        engine.destroyIndexBuffer(indexBuffer)
    }

    companion object {
        const val FACE = 0
        const val BACK = 1
        const val EDGE = 2

        /**
         * The faces are a grid so the vertex shader can bend them later: [cornerSteps] cells across each
         * rounded corner, [cols] × [rows] cells in between. Grid points inside a corner square are pulled
         * onto the quarter disc, so the outer ring of the grid traces the rounded outline exactly.
         */
        fun build(engine: Engine, cols: Int = 12, rows: Int = 24, cornerSteps: Int = 6): CardMesh {
            val w2 = Card.W / 2; val h2 = Card.H / 2; val r = Card.CORNER; val t2 = Card.THICK / 2
            val xs = axis(w2, r, cols, cornerSteps)
            val ys = axis(h2, r, rows, cornerSteps)
            val nx = xs.size; val ny = ys.size

            fun place(x: Float, y: Float): FloatArray {
                val cx = w2 - r; val cy = h2 - r
                if (abs(x) <= cx || abs(y) <= cy) return floatArrayOf(x, y)
                val ox = sign(x) * cx; val oy = sign(y) * cy
                val dx = x - ox; val dy = y - oy
                val len = sqrt(dx * dx + dy * dy)
                if (len < 1e-7f) return floatArrayOf(x, y)
                val k = max(abs(dx), abs(dy)) / len
                return floatArrayOf(ox + dx * k, oy + dy * k)
            }

            val pos = ArrayList<Float>(); val nrm = ArrayList<Float>(); val tan = ArrayList<Float>(); val uvs = ArrayList<Float>()
            fun vertex(p: FloatArray, z: Float, n: FloatArray, t: FloatArray, u: Float, v: Float) {
                pos += p[0]; pos += p[1]; pos += z
                nrm += n[0]; nrm += n[1]; nrm += n[2]
                tan += t[0]; tan += t[1]; tan += t[2]; tan += 1f // w: handedness
                uvs += u; uvs += v
            }
            val idx = ArrayList<Int>()
            val parts = Array(3) { IntArray(2) }

            // Face (+Z) and back (-Z). Filament puts the first bitmap row at v = 0, which is the bottom of the
            // card here. The back runs the other way, so after a half turn about the horizontal axis its picture
            // reads upright, which is how cards flip in the session column.
            for (side in 0..1) {
                val base = pos.size / 3
                val z = if (side == 0) t2 else -t2
                val n = floatArrayOf(0f, 0f, if (side == 0) 1f else -1f)
                for (j in 0 until ny) for (i in 0 until nx) {
                    val p = place(xs[i], ys[j])
                    val u = (p[0] + w2) / Card.W
                    val v = if (side == 0) (p[1] + h2) / Card.H else (h2 - p[1]) / Card.H
                    vertex(p, z, n, floatArrayOf(1f, 0f, 0f), u, v)
                }
                parts[side][0] = idx.size
                for (j in 0 until ny - 1) for (i in 0 until nx - 1) {
                    val a = base + j * nx + i; val b = a + 1; val c = a + nx; val d = c + 1
                    if (side == 0) { idx += listOf(a, b, d, a, d, c) } else { idx += listOf(a, d, b, a, c, d) }
                }
                parts[side][1] = idx.size - parts[side][0]
            }

            // Edge band along the outer ring of the grid, counter-clockwise seen from the face.
            val ring = ArrayList<IntArray>()
            for (i in 0 until nx - 1) ring += intArrayOf(i, 0)
            for (j in 0 until ny - 1) ring += intArrayOf(nx - 1, j)
            for (i in nx - 1 downTo 1) ring += intArrayOf(i, ny - 1)
            for (j in ny - 1 downTo 1) ring += intArrayOf(0, j)
            val pts = ring.map { (i, j) -> place(xs[i], ys[j]) }
            val outward = ring.mapIndexed { k, (i, j) ->
                val p = pts[k]
                val cx = w2 - r; val cy = h2 - r
                when {
                    abs(p[0]) > cx + 1e-6f && abs(p[1]) > cy + 1e-6f -> {
                        val dx = p[0] - sign(p[0]) * cx; val dy = p[1] - sign(p[1]) * cy
                        val l = sqrt(dx * dx + dy * dy); floatArrayOf(dx / l, dy / l)
                    }
                    j == 0 -> floatArrayOf(0f, -1f)
                    j == ny - 1 -> floatArrayOf(0f, 1f)
                    i == 0 -> floatArrayOf(-1f, 0f)
                    else -> floatArrayOf(1f, 0f)
                }
            }
            val base = pos.size / 3
            var along = 0f
            // A slightly rounded profile: normals lean towards the face at the top row and the back at the bottom.
            val lean = 0.55f
            for (k in 0..pts.size) {
                val p = pts[k % pts.size]; val o = outward[k % pts.size]
                if (k > 0) {
                    val q = pts[k - 1]
                    along += sqrt((p[0] - q[0]) * (p[0] - q[0]) + (p[1] - q[1]) * (p[1] - q[1]))
                }
                val tangent = floatArrayOf(-o[1], o[0], 0f)
                for ((z, lz) in listOf(t2 to lean, -t2 to -lean)) {
                    val l = sqrt(1f + lz * lz)
                    vertex(p, z, floatArrayOf(o[0] / l, o[1] / l, lz / l), tangent, along, if (z > 0) 0f else 1f)
                }
            }
            parts[EDGE][0] = idx.size
            for (k in 0 until pts.size) {
                val a = base + k * 2; val b = a + 1; val c = a + 2; val d = a + 3
                idx += listOf(a, b, d, a, d, c)
            }
            parts[EDGE][1] = idx.size - parts[EDGE][0]

            val count = pos.size / 3
            val posBuf = floats(pos); val nrmBuf = floats(nrm); val tanBuf = floats(tan); val uvBuf = floats(uvs)
            val quats = ByteBuffer.allocateDirect(count * 16).order(ByteOrder.nativeOrder())
            val orientation = SurfaceOrientation.Builder().vertexCount(count).normals(nrmBuf).tangents(tanBuf).build()
            orientation.getQuatsAsFloat(quats.asFloatBuffer())
            orientation.destroy()

            val vb = VertexBuffer.Builder()
                .vertexCount(count)
                .bufferCount(3)
                .attribute(VertexAttribute.POSITION, 0, AttributeType.FLOAT3, 0, 12)
                .attribute(VertexAttribute.TANGENTS, 1, AttributeType.FLOAT4, 0, 16)
                .attribute(VertexAttribute.UV0, 2, AttributeType.FLOAT2, 0, 8)
                .build(engine)
            posBuf.rewind(); uvBuf.rewind(); quats.rewind()
            vb.setBufferAt(engine, 0, posBuf)
            vb.setBufferAt(engine, 1, quats)
            vb.setBufferAt(engine, 2, uvBuf)

            val ib = IndexBuffer.Builder().indexCount(idx.size).bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine)
            val ibuf: ShortBuffer = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            idx.forEach { ibuf.put(it.toShort()) }
            ibuf.rewind()
            ib.setBuffer(engine, ibuf)

            return CardMesh(vb, ib, parts, Box(0f, 0f, 0f, w2, h2, t2 + 0.001f))
        }

        /** Grid coordinates from -half to +half: dense across the corners, [inner] cells between them. */
        private fun axis(half: Float, r: Float, inner: Int, corner: Int): FloatArray {
            val out = ArrayList<Float>()
            for (i in 0 until corner) out += -half + r * i / corner
            for (i in 0 until inner) out += -half + r + (2 * (half - r)) * i / inner
            for (i in 0..corner) out += half - r + r * i / corner
            return out.toFloatArray()
        }

        private fun floats(list: List<Float>): FloatBuffer {
            val b = ByteBuffer.allocateDirect(list.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            list.forEach { b.put(it) }
            b.rewind()
            return b
        }
    }
}

/** A flat quad on the floor (y = 0), facing up, with uv in floor-tile units. */
class FloorMesh private constructor(val vertexBuffer: VertexBuffer, val indexBuffer: IndexBuffer, val bounds: Box) {
    fun destroy(engine: Engine) {
        engine.destroyVertexBuffer(vertexBuffer)
        engine.destroyIndexBuffer(indexBuffer)
    }

    companion object {
        fun build(engine: Engine, halfX: Float, halfZ: Float, tileW: Float, tileD: Float): FloorMesh {
            val p = floatArrayOf(-halfX, 0f, -halfZ, halfX, 0f, -halfZ, halfX, 0f, halfZ, -halfX, 0f, halfZ)
            val uv = FloatArray(8) { k -> if (k % 2 == 0) p[(k / 2) * 3] / tileW + 0.5f else p[(k / 2) * 3 + 2] / tileD + 0.5f }
            // Normal +Y, tangent +X: a quarter turn about X.
            val s = sqrt(0.5f)
            val q = FloatArray(16) { k -> floatArrayOf(-s, 0f, 0f, s)[k % 4] }
            fun buf(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); rewind() }
            val vb = VertexBuffer.Builder().vertexCount(4).bufferCount(3)
                .attribute(VertexAttribute.POSITION, 0, AttributeType.FLOAT3, 0, 12)
                .attribute(VertexAttribute.TANGENTS, 1, AttributeType.FLOAT4, 0, 16)
                .attribute(VertexAttribute.UV0, 2, AttributeType.FLOAT2, 0, 8)
                .build(engine)
            vb.setBufferAt(engine, 0, buf(p))
            vb.setBufferAt(engine, 1, buf(q))
            vb.setBufferAt(engine, 2, buf(uv))
            val ib = IndexBuffer.Builder().indexCount(6).bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine)
            ib.setBuffer(engine, ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
                put(shortArrayOf(0, 2, 1, 0, 3, 2)); rewind()
            })
            return FloorMesh(vb, ib, Box(0f, 0f, 0f, halfX, 0.01f, halfZ))
        }
    }
}

package de.jurassicweather.gl

import kotlin.math.*

/**
 * Generates a tileable 64x64x64 2-channel (RG8) 3D Perlin-Worley "cauliflower" noise texture
 * for sculpting coarse 1.5 km weather radar grids into realistic billowing cumulonimbus clouds.
 *
 * - Channel R: Low-frequency inverted Worley cellular fBm + Perlin modulation (big cumulus lobes)
 * - Channel G: High-frequency multi-octave Worley fBm (crisp turbulent turret edges)
 */
object CloudNoise3D {
    const val SIZE = 64

    fun generateTileableRg8(): ByteArray {
        val out = ByteArray(SIZE * SIZE * SIZE * 2)

        // Precompute deterministic feature points on periodic integer lattices
        val cells4 = buildFeaturePoints(4, seed = 1337)
        val cells8 = buildFeaturePoints(8, seed = 7331)
        val cells16 = buildFeaturePoints(16, seed = 4242)

        var idx = 0
        val inv = 1f / SIZE.toFloat()
        for (z in 0 until SIZE) {
            val uz = z * inv
            for (y in 0 until SIZE) {
                val uy = y * inv
                for (x in 0 until SIZE) {
                    val ux = x * inv

                    val w4 = invertedWorley(ux, uy, uz, 4, cells4)
                    val w8 = invertedWorley(ux, uy, uz, 8, cells8)
                    val w16 = invertedWorley(ux, uy, uz, 16, cells16)
                    val p4 = periodicValueNoise(ux, uy, uz, 4, seed = 9001)
                    val p8 = periodicValueNoise(ux, uy, uz, 8, seed = 9002)

                    // Perlin-Worley hybrid (Schneider / Horizon Zero Dawn cloud sculpting formula)
                    val worleyFbmLo = w4 * 0.62f + w8 * 0.26f + w16 * 0.12f
                    val perlinLo = p4 * 0.68f + p8 * 0.32f
                    val cauliflowerLo = remap(perlinLo, -(1f - worleyFbmLo), 1f, 0f, 1f)
                        .coerceIn(0f, 1f)

                    // Crisp high-frequency detail channel
                    val detailHi = (w8 * 0.55f + w16 * 0.45f).coerceIn(0f, 1f)

                    out[idx++] = (cauliflowerLo * 255f).toInt().coerceIn(0, 255).toByte()
                    out[idx++] = (detailHi * 255f).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    private fun remap(v: Float, lo0: Float, hi0: Float, lo1: Float, hi1: Float): Float {
        val denom = (hi0 - lo0).let { if (abs(it) < 1e-5f) 1e-5f else it }
        return lo1 + ((v - lo0) / denom) * (hi1 - lo1)
    }

    private fun buildFeaturePoints(period: Int, seed: Int): FloatArray {
        val pts = FloatArray(period * period * period * 3)
        for (cz in 0 until period) {
            for (cy in 0 until period) {
                for (cx in 0 until period) {
                    val base = ((cz * period + cy) * period + cx) * 3
                    pts[base] = cx + hash01(cx, cy, cz, seed)
                    pts[base + 1] = cy + hash01(cx, cy, cz, seed + 101)
                    pts[base + 2] = cz + hash01(cx, cy, cz, seed + 202)
                }
            }
        }
        return pts
    }

    private fun invertedWorley(u: Float, v: Float, w: Float, period: Int, pts: FloatArray): Float {
        val px = u * period
        val py = v * period
        val pz = w * period
        val ix = floor(px).toInt()
        val iy = floor(py).toInt()
        val iz = floor(pz).toInt()

        var minDistSq = 10f
        for (dz in -1..1) {
            val wz = wrap(iz + dz, period)
            val shiftZ = (iz + dz - wz).toFloat()
            for (dy in -1..1) {
                val wy = wrap(iy + dy, period)
                val shiftY = (iy + dy - wy).toFloat()
                for (dx in -1..1) {
                    val wx = wrap(ix + dx, period)
                    val shiftX = (ix + dx - wx).toFloat()
                    val base = ((wz * period + wy) * period + wx) * 3
                    val fx = pts[base] + shiftX
                    val fy = pts[base + 1] + shiftY
                    val fz = pts[base + 2] + shiftZ
                    val ddx = px - fx
                    val ddy = py - fy
                    val ddz = pz - fz
                    val dSq = ddx * ddx + ddy * ddy + ddz * ddz
                    if (dSq < minDistSq) minDistSq = dSq
                }
            }
        }
        val dist = sqrt(minDistSq).coerceIn(0f, 1f)
        return (1f - dist).pow(1.35f)
    }

    private fun periodicValueNoise(u: Float, v: Float, w: Float, period: Int, seed: Int): Float {
        val px = u * period
        val py = v * period
        val pz = w * period
        val x0 = floor(px).toInt()
        val y0 = floor(py).toInt()
        val z0 = floor(pz).toInt()
        val fx = smooth(px - x0)
        val fy = smooth(py - y0)
        val fz = smooth(pz - z0)

        val wx0 = wrap(x0, period); val wx1 = wrap(x0 + 1, period)
        val wy0 = wrap(y0, period); val wy1 = wrap(y0 + 1, period)
        val wz0 = wrap(z0, period); val wz1 = wrap(z0 + 1, period)

        val c000 = hash01(wx0, wy0, wz0, seed)
        val c100 = hash01(wx1, wy0, wz0, seed)
        val c010 = hash01(wx0, wy1, wz0, seed)
        val c110 = hash01(wx1, wy1, wz0, seed)
        val c001 = hash01(wx0, wy0, wz1, seed)
        val c101 = hash01(wx1, wy0, wz1, seed)
        val c011 = hash01(wx0, wy1, wz1, seed)
        val c111 = hash01(wx1, wy1, wz1, seed)

        val x00 = c000 + (c100 - c000) * fx
        val x10 = c010 + (c110 - c010) * fx
        val x01 = c001 + (c101 - c001) * fx
        val x11 = c011 + (c111 - c011) * fx
        val y0v = x00 + (x10 - x00) * fy
        val y1v = x01 + (x11 - x01) * fy
        return y0v + (y1v - y0v) * fz
    }

    private fun smooth(t: Float): Float = t * t * (3f - 2f * t)

    private fun wrap(i: Int, period: Int): Int {
        val m = i % period
        return if (m < 0) m + period else m
    }

    private fun hash01(x: Int, y: Int, z: Int, seed: Int): Float {
        var h = x * 374761393 + y * 668265263 + z * 2147483647.toInt() + seed * 1274126177
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return ((h and 0x7FFFFFFF).toFloat() / Int.MAX_VALUE.toFloat())
    }
}

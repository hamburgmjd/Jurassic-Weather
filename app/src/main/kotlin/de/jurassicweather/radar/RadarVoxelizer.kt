package de.jurassicweather.radar

import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.RadarSite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.*

/**
 * Inverse-projects a location-centered 3D Cartesian grid (240 x 240 x 16 km) into:
 * 1) Spherical 10-sweep 3D Doppler scan cones (BER: PRO/UMD/DRS; ZRH: FBG/MEM/TUR) with 4/3 Earth-curvature refraction, AND
 * 2) Optional MeteoSwiss Rad4Alp composite (ALB Albis + 4 Swiss mountain radars) to fill Alpine valley beam-blocking around ZRH.
 */
object RadarVoxelizer {

    private const val EFFECTIVE_EARTH_RADIUS_M = 8_494_667f
    private const val HALF_BEAMWIDTH_MARGIN_DEG = 0.65f

    suspend fun voxelize(
        timestampLabel: String,
        epochMinutes: Long,
        center: LatLon,
        siteVolumes: List<SiteVolumeScan>,
        swissComposite: SwissCompositeGrid? = null,
        nx: Int = VoxelFrame.DEFAULT_NX,
        ny: Int = VoxelFrame.DEFAULT_NY,
        nz: Int = VoxelFrame.DEFAULT_NZ,
        spanKm: Float = VoxelFrame.DEFAULT_SPAN_KM,
        maxAltKm: Float = VoxelFrame.DEFAULT_MAX_ALT_KM
    ): VoxelFrame = coroutineScope {
        val activeVolumes = siteVolumes.filter { it.reflectivitySweeps.isNotEmpty() }
        val rgBytes = ByteArray(nx * ny * nz * 2)
        if (activeVolumes.isEmpty() && swissComposite == null) {
            for (i in 1 until rgBytes.size step 2) {
                rgBytes[i] = 128.toByte()
            }
            return@coroutineScope VoxelFrame(
                timestampLabel = timestampLabel,
                epochMinutes = epochMinutes,
                nx = nx,
                ny = ny,
                nz = nz,
                spanKm = spanKm,
                maxAltKm = maxAltKm,
                rgBytes = rgBytes,
                maxDbz = 0f,
                maxEchoTopKm = 0f,
                maxAbsVelocityMps = 0f,
                activeSites = emptySet()
            )
        }

        val siteEastM = FloatArray(activeVolumes.size)
        val siteNorthM = FloatArray(activeVolumes.size)
        val siteAltM = FloatArray(activeVolumes.size)
        for (s in activeVolumes.indices) {
            val site = activeVolumes[s].site
            val (eKm, nKm) = site.location.toLocalKm(center)
            siteEastM[s] = eKm * 1000f
            siteNorthM[s] = nKm * 1000f
            siteAltM[s] = site.antennaAltMeters
        }

        val halfKm = spanKm * 0.5f
        val dxKm = spanKm / (nx - 1).coerceAtLeast(1)
        val dyKm = spanKm / (ny - 1).coerceAtLeast(1)
        val dzMeters = (maxAltKm * 1000f) / (nz - 1).coerceAtLeast(1)

        // Pre-sample MeteoSwiss 2D surface composite per (ix, iy) column once if present
        val mchColumnDbz: FloatArray? = if (swissComposite != null) {
            val arr = FloatArray(ny * nx) { Float.NaN }
            val degToKmLat = 111.132
            val degToKmLon = 111.320 * cos(Math.toRadians(center.lat))
            for (iy in 0 until ny) {
                val northKm = -halfKm + iy * dyKm
                val lat = center.lat + northKm / degToKmLat
                val rowBase = iy * nx
                for (ix in 0 until nx) {
                    val eastKm = -halfKm + ix * dxKm
                    val lon = center.lon + eastKm / degToKmLon
                    arr[rowBase + ix] = swissComposite.sampleDbz(lat, lon)
                }
            }
            arr
        } else null

        val chunkCount = 8
        val slicesPerChunk = (nz + chunkCount - 1) / chunkCount

        data class ChunkStats(val maxDbz: Float, val maxTopKm: Float, val maxVel: Float)

        val stats = (0 until chunkCount).map { chunkIdx ->
            async(Dispatchers.Default) {
                val zStart = chunkIdx * slicesPerChunk
                val zEnd = minOf(nz, zStart + slicesPerChunk)
                var localMaxDbz = 0f
                var localMaxTopKm = 0f
                var localMaxVel = 0f

                for (iz in zStart until zEnd) {
                    val voxelAltM = 250f + iz * dzMeters
                    val altKm = voxelAltM / 1000f
                    val zSliceOffset = iz * ny * nx * 2

                    for (iy in 0 until ny) {
                        val northKm = -halfKm + iy * dyKm
                        val northM = northKm * 1000f
                        val rowOffset = zSliceOffset + iy * nx * 2
                        val colRowBase = iy * nx

                        for (ix in 0 until nx) {
                            val eastKm = -halfKm + ix * dxKm
                            val eastM = eastKm * 1000f

                            var bestDbz = Float.NaN
                            var bestVel = Float.NaN
                            var nearestVelDist = Float.POSITIVE_INFINITY

                            for (s in activeVolumes.indices) {
                                val dE = eastM - siteEastM[s]
                                val dN = northM - siteNorthM[s]
                                val groundRangeM = sqrt(dE * dE + dN * dN)
                                if (groundRangeM > 180_500f || groundRangeM < 2_000f) continue

                                val beamCurvatureDropM =
                                    (groundRangeM * groundRangeM) / (2f * EFFECTIVE_EARTH_RADIUS_M)
                                val relHeightM = voxelAltM - siteAltM[s] - beamCurvatureDropM
                                val slantRangeM = sqrt(groundRangeM * groundRangeM + relHeightM * relHeightM)
                                val elDeg = Math.toDegrees(atan2(relHeightM.toDouble(), groundRangeM.toDouble())).toFloat()

                                var azDeg = Math.toDegrees(atan2(dE.toDouble(), dN.toDouble())).toFloat()
                                if (azDeg < 0f) azDeg += 360f

                                val vol = activeVolumes[s]
                                val dbz = sampleVerticalSweeps(vol.reflectivitySweeps, azDeg, slantRangeM, elDeg)
                                if (!dbz.isNaN()) {
                                    if (bestDbz.isNaN() || dbz > bestDbz) {
                                        bestDbz = dbz
                                    }
                                }

                                if (vol.velocitySweeps.isNotEmpty() && groundRangeM < nearestVelDist) {
                                    val vel = sampleVerticalSweeps(vol.velocitySweeps, azDeg, slantRangeM, elDeg)
                                    if (!vel.isNaN()) {
                                        bestVel = vel
                                        nearestVelDist = groundRangeM
                                    }
                                }
                            }

                            // Fuse MeteoSwiss Rad4Alp (Albis/Alpine) column profile where Swiss radars see echoes
                            if (mchColumnDbz != null) {
                                val mchSurf = mchColumnDbz[colRowBase + ix]
                                if (!mchSurf.isNaN() && mchSurf >= 8f) {
                                    val echoTopKm = (3.0f + (mchSurf - 10f).coerceAtLeast(0f) * 0.22f).coerceIn(2.8f, 13.5f)
                                    if (altKm in 0.5f..echoTopKm) {
                                        // Vertical convective profile peaking in lower-mid troposphere and tapering to echoTopKm
                                        val coreH = echoTopKm * 0.36f
                                        val normZ = if (altKm <= coreH) {
                                            0.88f + 0.12f * (altKm / coreH)
                                        } else {
                                            val u = ((altKm - coreH) / (echoTopKm - coreH)).coerceIn(0f, 1f)
                                            1f - u * u
                                        }
                                        val mch3dDbz = mchSurf * normZ
                                        if (mch3dDbz >= 8f && (bestDbz.isNaN() || mch3dDbz > bestDbz)) {
                                            bestDbz = mch3dDbz
                                        }
                                    } else if (mchSurf < 0f && bestDbz.isNaN()) {
                                        bestDbz = -32f
                                    }
                                }
                            }

                            val byteIdx = rowOffset + ix * 2
                            rgBytes[byteIdx] = VoxelFrame.encodeDbz(bestDbz)
                            rgBytes[byteIdx + 1] = VoxelFrame.encodeVelocity(bestVel)

                            if (!bestDbz.isNaN() && bestDbz > localMaxDbz) {
                                localMaxDbz = bestDbz
                            }
                            if (!bestDbz.isNaN() && bestDbz >= 18f) {
                                if (altKm > localMaxTopKm) localMaxTopKm = altKm
                            }
                            if (!bestVel.isNaN() && abs(bestVel) > localMaxVel) {
                                localMaxVel = abs(bestVel)
                            }
                        }
                    }
                }
                ChunkStats(localMaxDbz, localMaxTopKm, localMaxVel)
            }
        }.awaitAll()

        val sitesUsed = activeVolumes.mapTo(linkedSetOf()) { it.site }
        if (swissComposite != null) {
            sitesUsed.add(RadarSite.ALB)
        }

        VoxelFrame(
            timestampLabel = timestampLabel,
            epochMinutes = epochMinutes,
            nx = nx,
            ny = ny,
            nz = nz,
            spanKm = spanKm,
            maxAltKm = maxAltKm,
            rgBytes = rgBytes,
            maxDbz = stats.maxOfOrNull { it.maxDbz } ?: 0f,
            maxEchoTopKm = stats.maxOfOrNull { it.maxTopKm } ?: 0f,
            maxAbsVelocityMps = stats.maxOfOrNull { it.maxVel } ?: 0f,
            activeSites = sitesUsed
        )
    }

    private fun sampleVerticalSweeps(
        sweeps: List<PolarSweep>,
        azDeg: Float,
        slantRangeM: Float,
        targetElDeg: Float
    ): Float {
        val n = sweeps.size
        if (n == 0) return Float.NaN

        val lowest = sweeps[0]
        val highest = sweeps[n - 1]
        if (targetElDeg < lowest.elAngleDeg - HALF_BEAMWIDTH_MARGIN_DEG) return Float.NaN
        if (targetElDeg > highest.elAngleDeg + 1.2f) return Float.NaN

        if (targetElDeg <= lowest.elAngleDeg) {
            return lowest.sample(azDeg, slantRangeM)
        }
        if (targetElDeg >= highest.elAngleDeg) {
            return highest.sample(azDeg, slantRangeM)
        }

        var lowerIdx = 0
        for (i in 0 until n - 1) {
            if (targetElDeg >= sweeps[i].elAngleDeg && targetElDeg <= sweeps[i + 1].elAngleDeg) {
                lowerIdx = i
                break
            }
        }
        val s0 = sweeps[lowerIdx]
        val s1 = sweeps[lowerIdx + 1]
        val v0 = s0.sample(azDeg, slantRangeM)
        val v1 = s1.sample(azDeg, slantRangeM)

        if (v0.isNaN() && v1.isNaN()) return Float.NaN
        if (v0.isNaN()) return v1
        if (v1.isNaN()) return v0

        val span = (s1.elAngleDeg - s0.elAngleDeg).coerceAtLeast(0.05f)
        val t = ((targetElDeg - s0.elAngleDeg) / span).coerceIn(0f, 1f)
        return v0 + (v1 - v0) * t
    }
}

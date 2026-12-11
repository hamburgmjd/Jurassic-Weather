package de.jurassicweather.radar

import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.RadarRegion
import de.jurassicweather.geo.RadarSite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.*

/**
 * Generates a 13-frame (60-minute, 5-minute cadence) 3D supercell / tornadic storm system
 * combining a rolling lower-level storm cloud deck (15-34 dBZ) with towering golden-amber
 * convective turrets (35-46 dBZ) and an intense rotating inner crimson/magenta vortex & hail core
 * (48-67 dBZ — "the evil stuff inside") tracking across Berlin.
 */
object DemoCycloneGenerator {

    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm 'CET'")
        .withZone(ZoneId.of("Europe/Berlin"))

    // Fast Padé/polynomial exp(-x) for x >= 0 (4-6x faster than Math.exp on mobile/emulator CPUs)
    @Suppress("NOTHING_TO_INLINE")
    private inline fun fastExpNeg(x: Float): Float {
        if (x >= 12f) return 0f
        val y = if (x < 0f) 0f else x
        val d = 1f + y * (1f + y * (0.5f + y * 0.16666667f))
        return 1f / d
    }

    suspend fun generateSequence(
        center: LatLon,
        nx: Int = VoxelFrame.DEFAULT_NX,
        ny: Int = VoxelFrame.DEFAULT_NY,
        nz: Int = VoxelFrame.DEFAULT_NZ,
        spanKm: Float = VoxelFrame.DEFAULT_SPAN_KM,
        maxAltKm: Float = VoxelFrame.DEFAULT_MAX_ALT_KM
    ): WeatherSequence = coroutineScope {
        val nowEpochMin = (Instant.now().epochSecond / 300L) * 5L
        val region = RadarSite.regionForCoordinate(center)
        val refDopplerSite = if (region == RadarRegion.ZURICH_SWITZERLAND) RadarSite.FBG else RadarSite.PRO
        val regionSites = RadarSite.sitesForRegion(region).toSet()
        val regionName = if (region == RadarRegion.ZURICH_SWITZERLAND) "ZÜRICH / ALPS" else "BERLIN"
        val (proEastKm, proNorthKm) = refDopplerSite.location.toLocalKm(center)
        val gate = Semaphore(4)

        val frames = (0 until VoxelFrame.FRAME_COUNT_60_MIN).map { frameIdx ->
            async(Dispatchers.Default) {
                gate.withPermit {
                val frac = frameIdx.toFloat() / (VoxelFrame.FRAME_COUNT_60_MIN - 1).coerceAtLeast(1)
                val frameEpochMin = nowEpochMin - (VoxelFrame.FRAME_COUNT_60_MIN - 1 - frameIdx) * 5L
                val label = timeFmt.format(Instant.ofEpochSecond(frameEpochMin * 60L))

                // Supercell core tracks ENE from Potsdam/Brandenburg (-44, -24 km) directly across Berlin (+14, +9 km)
                val coreEastKm = -44f + frac * 58f
                val coreNorthKm = -24f + frac * 33f
                val rotationPhase = frac * 4.0f * PI.toFloat()

                // Flanking convective towers along the squall line
                val cell2EastKm = coreEastKm - 34f
                val cell2NorthKm = coreNorthKm - 36f
                val cell3EastKm = coreEastKm + 25f
                val cell3NorthKm = coreNorthKm + 42f
                val cell4EastKm = coreEastKm - 52f
                val cell4NorthKm = coreNorthKm + 14f

                val rgBytes = ByteArray(nx * ny * nz * 2)
                val halfKm = spanKm * 0.5f
                val dxKm = spanKm / (nx - 1)
                val dyKm = spanKm / (ny - 1)
                val dzKm = maxAltKm / (nz - 1)

                var maxDbz = 0f
                var maxTopKm = 0f
                var maxVel = 0f

                for (iz in 0 until nz) {
                    val altKm = 0.25f + iz * dzKm
                    val normAlt = (altKm / 14.5f).coerceIn(0f, 1.15f)
                    val normAlt2 = normAlt * normAlt
                    val normAlt3 = normAlt2 * normAlt

                    // Updraft shear tilt with altitude
                    val tiltEastKm = normAlt2 * 10.5f
                    val tiltNorthKm = normAlt2 * 6.0f

                    val funnelRadiusKm = 3.6f + 10.5f * normAlt + 34f * normAlt3
                    val eyeWallRadiusKm = 2.0f + 4.4f * normAlt
                    val invFunnelWall = 1f / (funnelRadiusKm * 0.42f)

                    val zSliceOffset = iz * ny * nx * 2

                    for (iy in 0 until ny) {
                        val northKm = -halfKm + iy * dyKm
                        val rowOffset = zSliceOffset + iy * nx * 2

                        for (ix in 0 until nx) {
                            val eastKm = -halfKm + ix * dxKm

                            val rx = eastKm - (coreEastKm + tiltEastKm)
                            val ry = northKm - (coreNorthKm + tiltNorthKm)
                            val rSq = rx * rx + ry * ry
                            val r = sqrt(rSq).coerceAtLeast(0.05f)
                            val theta = atan2(ry, rx)

                            // 1) Evil Inner Vortex Column + Hail Core + Hook Echo (48..66 dBZ)
                            val wallDist = (r - eyeWallRadiusKm) * invFunnelWall
                            val topFade = (1f - (altKm / 15.5f).let { it * it * it * it }).coerceAtLeast(0f)
                            val vortexCore = 64f * fastExpNeg(wallDist * wallDist * 1.4f) * topFade

                            val tornadoColumn = if (altKm < 8.0f) {
                                val coneR = 2.2f + altKm * 0.55f
                                65f * fastExpNeg(rSq / (coneR * coneR))
                            } else 0f

                            // 2) Rolling Cumulus / Stratocumulus Feeder Cloud Deck (17..33 dBZ) surrounding the supercell
                            // Gives the wide billowing blue-grey storm cloud sea seen in the Learjet CFD reference!
                            val frontDist = (eastKm - coreEastKm) * 0.58f - (northKm - coreNorthKm) * 0.42f + 12f
                            val deckHoriz = fastExpNeg((frontDist * frontDist) / (58f * 58f)) *
                                fastExpNeg(rSq / (95f * 95f))
                            val deckVert = if (altKm in 0.6f..6.8f) {
                                val dh = (altKm - 2.8f) / 2.2f
                                fastExpNeg(dh * dh)
                            } else 0f
                            val cloudSeaDbz = 27.5f * deckHoriz * deckVert

                            // 3) Cyclonic Spiral Feeder Bands & Hook Appendage
                            val spiralAngle = theta * 2f + 0.15f * r - rotationPhase + normAlt * 0.8f
                            val cosSp = 0.5f + 0.5f * cos(spiralAngle)
                            val spiralMod = cosSp * cosSp
                            val dhBand = (altKm - 4.8f) / 4.8f
                            val spiralBandDbz = 42f * spiralMod *
                                fastExpNeg(r / (46f + 20f * normAlt)) *
                                fastExpNeg(dhBand * dhBand)

                            val hookAngleDiff = angularDiff(theta, -2.25f + 0.18f * sin(rotationPhase * 0.5f))
                            val hookEcho = if (altKm < 7.2f && r in 3.5f..25f) {
                                val drHook = (r - 11.5f) / 7.5f
                                54f * fastExpNeg((hookAngleDiff * hookAngleDiff) / 0.30f) *
                                    fastExpNeg(drHook * drHook)
                            } else 0f

                            // 4) Upper Anvil Canopy (8.5..15.0 km)
                            val anvilDbz = if (altKm in 8.0f..15.2f) {
                                val ax = rx - 14f
                                val ay = ry - 8f
                                val da = (altKm - 11.5f) / 2.1f
                                32f * fastExpNeg(da * da) * fastExpNeg((ax * ax + ay * ay) / (68f * 68f))
                            } else 0f

                            // 5) Flanking Convective Turrets (golden-amber -> fiery red inner cores!)
                            val c2x = eastKm - cell2EastKm - tiltEastKm * 0.65f
                            val c2y = northKm - cell2NorthKm
                            val c2R = 13f + 15f * normAlt2
                            val dc2z = (altKm - 5.2f) / 4.8f
                            val cell2Dbz = 52f * fastExpNeg((c2x * c2x + c2y * c2y) / (c2R * c2R)) *
                                fastExpNeg(dc2z * dc2z)

                            val c3x = eastKm - cell3EastKm - tiltEastKm * 0.65f
                            val c3y = northKm - cell3NorthKm
                            val c3R = 14f + 13f * normAlt2
                            val dc3z = (altKm - 4.6f) / 4.4f
                            val cell3Dbz = 46f * fastExpNeg((c3x * c3x + c3y * c3y) / (c3R * c3R)) *
                                fastExpNeg(dc3z * dc3z)

                            val c4x = eastKm - cell4EastKm
                            val c4y = northKm - cell4NorthKm
                            val dc4z = (altKm - 3.4f) / 2.8f
                            val cell4Dbz = 36f * fastExpNeg((c4x * c4x + c4y * c4y) / (24f * 24f)) *
                                fastExpNeg(dc4z * dc4z)

                            val billow = 3.6f * sin(eastKm * 0.21f + rotationPhase) *
                                cos(northKm * 0.21f - altKm * 0.85f)

                            val totalDbz = maxOf(
                                vortexCore,
                                tornadoColumn,
                                cloudSeaDbz,
                                spiralBandDbz + hookEcho * 0.6f,
                                hookEcho,
                                anvilDbz,
                                cell2Dbz,
                                cell3Dbz,
                                cell4Dbz
                            ) + billow

                            val finalDbz = if (totalDbz >= 8f) totalDbz.coerceAtMost(68f) else -32f

                            var vRad = Float.NaN
                            if (finalDbz >= 8f) {
                                val rCore = 7.5f + 3.5f * normAlt
                                val vMax = 39f * (1f - 0.25f * normAlt)
                                val vTangential = if (r < rCore) {
                                    vMax * (r / rCore)
                                } else {
                                    vMax * (rCore / (rCore + (r - rCore) * 0.75f))
                                }
                                val inflow = if (altKm < 3.5f) -11f * fastExpNeg(r / 28f) else 8f * normAlt * fastExpNeg(r / 40f)
                                val wx = -sin(theta) * vTangential + cos(theta) * inflow + 14f
                                val wy = cos(theta) * vTangential + sin(theta) * inflow + 8f

                                val losX = eastKm - proEastKm
                                val losY = northKm - proNorthKm
                                val losLen = sqrt(losX * losX + losY * losY).coerceAtLeast(0.5f)
                                vRad = (wx * (losX / losLen) + wy * (losY / losLen)).coerceIn(-44f, 44f)
                            }

                            val byteIdx = rowOffset + ix * 2
                            rgBytes[byteIdx] = VoxelFrame.encodeDbz(finalDbz)
                            rgBytes[byteIdx + 1] = VoxelFrame.encodeVelocity(vRad)

                            if (finalDbz > maxDbz) maxDbz = finalDbz
                            if (finalDbz >= 18f && altKm > maxTopKm) maxTopKm = altKm
                            if (!vRad.isNaN() && abs(vRad) > maxVel) maxVel = abs(vRad)
                        }
                    }
                }

                VoxelFrame(
                    timestampLabel = label,
                    epochMinutes = frameEpochMin,
                    nx = nx,
                    ny = ny,
                    nz = nz,
                    spanKm = spanKm,
                    maxAltKm = maxAltKm,
                    rgBytes = rgBytes,
                    maxDbz = maxDbz,
                    maxEchoTopKm = maxTopKm,
                    maxAbsVelocityMps = maxVel,
                    activeSites = regionSites
                )
                }
            }
        }.awaitAll()

        WeatherSequence(
            mode = DataSourceMode.JURASSIC_DEMO_CYCLONE,
            center = center,
            frames = frames,
            hasVelocityData = true,
            statusBanner = "SIMULATION: $regionName SUPERCELL [60-MIN 3D VORTEX]"
        )
    }

    private fun angularDiff(a: Float, b: Float): Float {
        var d = (a - b) % (2f * PI.toFloat())
        if (d > PI) d -= 2f * PI.toFloat()
        if (d < -PI) d += 2f * PI.toFloat()
        return d
    }
}

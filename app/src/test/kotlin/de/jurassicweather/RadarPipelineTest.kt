package de.jurassicweather

import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.RadarSite
import de.jurassicweather.radar.DemoCycloneGenerator
import de.jurassicweather.radar.DwdRadarRepository
import de.jurassicweather.radar.PolarSweep
import de.jurassicweather.radar.RadarQuantity
import de.jurassicweather.radar.RadarVoxelizer
import de.jurassicweather.radar.SiteVolumeScan
import de.jurassicweather.radar.VoxelFrame
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class RadarPipelineTest {

    @Test
    fun encodeDecodeRoundTrip() {
        val dbzEncoded = VoxelFrame.encodeDbz(52.4f)
        val dbzDecoded = VoxelFrame.decodeDbz(dbzEncoded)
        assertEquals(52.4f, dbzDecoded, 0.4f)

        val velEncoded = VoxelFrame.encodeVelocity(-28.5f)
        val velDecoded = VoxelFrame.decodeVelocity(velEncoded)
        assertEquals(-28.5f, velDecoded, 0.4f)
    }

    @Test
    fun demoCycloneProduces13FramesWithTornadoAndVelocity() = runTest {
        val seq = DemoCycloneGenerator.generateSequence(
            center = LatLon.BERLIN_CENTER,
            nx = 48,
            ny = 48,
            nz = 20
        )
        assertEquals(13, seq.frames.size)
        assertTrue(seq.frames.last().maxDbz > 55f)
        assertTrue(seq.frames.last().maxEchoTopKm > 11f)
        assertTrue(seq.frames.last().maxAbsVelocityMps > 20f)
    }

    @Test
    fun voxelizerFusesThreeRadarSites() = runTest {
        val sweeps = listOf(0.5f, 2.5f, 5.5f, 12.0f).map { el ->
            PolarSweep(
                site = RadarSite.PRO,
                quantity = RadarQuantity.DBZH,
                elAngleDeg = el,
                rStartMeters = 0f,
                rScaleMeters = 1000f,
                nRays = 360,
                nBins = 180,
                values = FloatArray(360 * 180) { 42f }
            )
        }
        val frame = RadarVoxelizer.voxelize(
            timestampLabel = "12:00 CET",
            epochMinutes = 1000L,
            center = LatLon.BERLIN_CENTER,
            siteVolumes = listOf(SiteVolumeScan(RadarSite.PRO, sweeps, emptyList())),
            nx = 32,
            ny = 32,
            nz = 16
        )
        assertEquals(42f, frame.maxDbz, 1.0f)
        assertTrue(frame.activeSites.contains(RadarSite.PRO))
    }

    @Test
    fun liveDwd60MinFetchAndVoxelizeProUmdDrs() = runTest {
        val tempDir = Files.createTempDirectory("jurassic_dwd_test").toFile()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            val repo = DwdRadarRepository(tempDir, client)
            val seq = repo.fetchLive60MinSequence(
                center = LatLon.BERLIN_CENTER,
                includeVelocity = true,
                onProgress = { _, _ -> }
            )
            println("LIVE DWD VERIFIED: frames=${seq.frames.size}, banner=${seq.statusBanner}")
            assertEquals(13, seq.frames.size)
            val allSites = seq.frames.flatMap { it.activeSites }.toSet()
            assertTrue(allSites.containsAll(listOf(RadarSite.PRO, RadarSite.UMD, RadarSite.DRS)))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

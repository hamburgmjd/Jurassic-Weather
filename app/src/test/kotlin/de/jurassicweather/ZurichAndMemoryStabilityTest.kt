package de.jurassicweather

import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.RadarSite
import de.jurassicweather.radar.DemoCycloneGenerator
import de.jurassicweather.radar.DwdRadarRepository
import de.jurassicweather.radar.WeatherSequenceMeta
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class ZurichAndMemoryStabilityTest {

    @Test
    fun liveZurich60MinFetchMeteoSwissAndDwdSouth() = runTest {
        val tempDir = Files.createTempDirectory("jurassic_zrh_test").toFile()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            val repo = DwdRadarRepository(tempDir, client)
            val seq = repo.fetchLive60MinSequence(
                center = LatLon.ZURICH_CENTER,
                includeVelocity = false,
                onProgress = { _, _ -> }
            )
            println("LIVE ZRH VERIFIED: frames=${seq.frames.size}, banner=${seq.statusBanner}")
            assertEquals(13, seq.frames.size)
            val allSites = seq.frames.flatMap { it.activeSites }.toSet()
            // Must include MeteoSwiss Albis (ALB) plus DWD southern 3D radars (FBG/MEM/TUR)
            assertTrue("Expected MeteoSwiss ALB in $allSites", allSites.contains(RadarSite.ALB))
            assertTrue("Expected DWD Feldberg FBG in $allSites", allSites.contains(RadarSite.FBG))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun repeatedSequenceSwitchesDoNotLeakHeap() = runTest {
        val rt = Runtime.getRuntime()
        var retainedMeta: WeatherSequenceMeta? = null

        // Baseline after 1st load + release of VoxelFrame rgBytes (simulating GPU upload release)
        run {
            val seq = DemoCycloneGenerator.generateSequence(LatLon.BERLIN_CENTER, nx = 96, ny = 96, nz = 32)
            retainedMeta = WeatherSequenceMeta(
                mode = seq.mode,
                center = seq.center,
                frameMetas = seq.frames.map { it.toMeta() },
                hasVelocityData = seq.hasVelocityData,
                statusBanner = seq.statusBanner
            )
        }
        System.gc()
        Thread.sleep(50)
        val baselineMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)

        // Simulate 6 back-and-forth switches between BER and ZRH sequences
        for (cycle in 1..6) {
            val center = if (cycle % 2 == 0) LatLon.ZURICH_CENTER else LatLon.BERLIN_CENTER
            val seq = DemoCycloneGenerator.generateSequence(center, nx = 96, ny = 96, nz = 32)
            retainedMeta = WeatherSequenceMeta(
                mode = seq.mode,
                center = seq.center,
                frameMetas = seq.frames.map { it.toMeta() },
                hasVelocityData = seq.hasVelocityData,
                statusBanner = seq.statusBanner
            )
        }
        System.gc()
        Thread.sleep(50)
        val after6CyclesMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        println("MEMORY STRESS TEST: baseline=${"%.1f".format(baselineMb)} MB, after6Cycles=${"%.1f".format(after6CyclesMb)} MB, metaFrames=${retainedMeta?.frameMetas?.size}")

        // Retained heap must stay flat (within 15 MB GC noise, versus leaking 6 * 27 = 162 MB!)
        assertTrue(
            "Heap grew unexpectedly: baseline=$baselineMb MB -> after=$after6CyclesMb MB",
            after6CyclesMb - baselineMb < 15.0
        )
    }
}

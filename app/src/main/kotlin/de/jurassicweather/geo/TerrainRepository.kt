package de.jurassicweather.geo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import kotlin.math.*

class TerrainGrid(
    val center: LatLon,
    val spanKm: Float,
    val gridSize: Int,
    val elevationsMeters: FloatArray,
    val minElevM: Float,
    val maxElevM: Float,
    val isRealDem: Boolean
) {
    fun sampleElevationMeters(eastKm: Float, northKm: Float): Float {
        val half = spanKm * 0.5f
        val u = ((eastKm + half) / spanKm) * (gridSize - 1)
        val v = ((northKm + half) / spanKm) * (gridSize - 1)
        val ix = u.toInt().coerceIn(0, gridSize - 2)
        val iy = v.toInt().coerceIn(0, gridSize - 2)
        val fx = (u - ix).coerceIn(0f, 1f)
        val fy = (v - iy).coerceIn(0f, 1f)

        val h00 = elevationsMeters[iy * gridSize + ix]
        val h10 = elevationsMeters[iy * gridSize + (ix + 1)]
        val h01 = elevationsMeters[(iy + 1) * gridSize + ix]
        val h11 = elevationsMeters[(iy + 1) * gridSize + (ix + 1)]

        val h0 = h00 + (h10 - h00) * fx
        val h1 = h01 + (h11 - h01) * fx
        return h0 + (h1 - h0) * fy
    }
}

class TerrainRepository(
    private val cacheDir: File,
    private val httpClient: OkHttpClient
) {
    private val demCacheDir = File(cacheDir, "dem_tiles_z7").apply { mkdirs() }
    private val satCacheDir = File(cacheDir, "sat_tiles_z9").apply { mkdirs() }

    /**
     * Downloads, caches on 1 TB local storage, and reprojects Zoom-9 (~185 m/px) true-color
     * satellite imagery across the [spanKm] x [spanKm] domain around [center] into an exact
     * equirectangular-local [texSize] x [texSize] Bitmap aligned 1:1 with the 3D terrain mesh.
     */
    suspend fun loadSatelliteMosaic(
        center: LatLon,
        spanKm: Float = 240f,
        texSize: Int = 1024
    ): Bitmap? = withContext(Dispatchers.IO) {
        val zoom = 9
        val half = spanKm * 0.5f
        val sw = LatLon.fromLocalKm(center, -half, -half)
        val ne = LatLon.fromLocalKm(center, half, half)

        val (minTx, maxTy) = latLonToTileIndex(sw.lat, sw.lon, zoom)
        val (maxTx, minTy) = latLonToTileIndex(ne.lat, ne.lon, zoom)

        val gate = Semaphore(10)
        val tileCoords = buildList {
            for (ty in minTy..maxTy) {
                for (tx in minTx..maxTx) {
                    add(tx to ty)
                }
            }
        }

        val tilePixels = coroutineScope {
            tileCoords.map { (tx, ty) ->
                async {
                    gate.withPermit {
                        val bmp = fetchOrReadSatelliteTile(zoom, tx, ty) ?: return@withPermit null
                        try {
                            val w = bmp.width
                            val h = bmp.height
                            if (w != 256 || h != 256) return@withPermit null
                            val arr = IntArray(256 * 256)
                            bmp.getPixels(arr, 0, 256, 0, 0, 256, 256)
                            (tx to ty) to arr
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }

        if (tilePixels.isEmpty()) return@withContext null

        val outPixels = IntArray(texSize * texSize)
        val n = (1 shl zoom).toDouble()
        val degToKmLat = 111.132
        val degToKmLon = 111.320 * cos(Math.toRadians(center.lat))

        // Row 0 -> South (-half), Row texSize-1 -> North (+half), matching OpenGL UV.v = 0..1
        for (py in 0 until texSize) {
            val northKm = -half + (py.toFloat() / (texSize - 1)) * spanKm
            val lat = (center.lat + northKm / degToKmLat).coerceIn(-85.0, 85.0)
            val latRad = Math.toRadians(lat)
            val yFloat = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
            val ty = floor(yFloat).toInt()
            val subY = ((yFloat - ty) * 256.0).toInt().coerceIn(0, 255)
            val rowOff = py * texSize

            for (px in 0 until texSize) {
                val eastKm = -half + (px.toFloat() / (texSize - 1)) * spanKm
                val lon = center.lon + eastKm / degToKmLon
                val xFloat = (lon + 180.0) / 360.0 * n
                val tx = floor(xFloat).toInt()
                val tile = tilePixels[tx to ty]
                if (tile != null) {
                    val subX = ((xFloat - tx) * 256.0).toInt().coerceIn(0, 255)
                    outPixels[rowOff + px] = tile[subY * 256 + subX]
                } else {
                    outPixels[rowOff + px] = 0xFF0A1A16.toInt()
                }
            }
        }

        Bitmap.createBitmap(outPixels, texSize, texSize, Bitmap.Config.ARGB_8888)
    }

    private fun fetchOrReadSatelliteTile(z: Int, x: Int, y: Int): Bitmap? {
        val file = File(satCacheDir, "${z}_${x}_${y}.jpg")
        if (file.exists() && file.length() > 512L) {
            BitmapFactory.decodeFile(file.absolutePath)?.let { return it }
        }
        val urls = listOf(
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$y/$x",
            "https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless-2021_3857/default/GoogleMapsCompatible/$z/$y/$x.jpg"
        )
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "JurassicWeather/1.0 (Android)")
                    .build()
                val bmp = httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    if (bytes.size < 512) return@use null
                    file.writeBytes(bytes)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                if (bmp != null) return bmp
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Immediately produces an analytical Brandenburg/Saxony relief grid centered on [center]
     * so frame 1 renders with zero latency.
     */
    fun buildAnalyticalFallback(center: LatLon, spanKm: Float = 240f, gridSize: Int = 97): TerrainGrid {
        val heights = FloatArray(gridSize * gridSize)
        val half = spanKm * 0.5f
        var minH = Float.POSITIVE_INFINITY
        var maxH = Float.NEGATIVE_INFINITY

        for (iy in 0 until gridSize) {
            val northKm = -half + (iy.toFloat() / (gridSize - 1)) * spanKm
            for (ix in 0 until gridSize) {
                val eastKm = -half + (ix.toFloat() / (gridSize - 1)) * spanKm
                val pt = LatLon.fromLocalKm(center, eastKm, northKm)
                val h = syntheticBrandenburgRelief(pt.lat, pt.lon)
                heights[iy * gridSize + ix] = h
                if (h < minH) minH = h
                if (h > maxH) maxH = h
            }
        }
        return TerrainGrid(center, spanKm, gridSize, heights, minH, maxH, isRealDem = false)
    }

    /**
     * Loads and caches AWS Open Data Mapzen Terrarium DEM elevation tiles (Zoom 7, ~740 m posting)
     * across the 240x240 km domain around [center]. Falls back gracefully if offline.
     */
    suspend fun loadDemTerrain(center: LatLon, spanKm: Float = 240f, gridSize: Int = 97): TerrainGrid =
        withContext(Dispatchers.IO) {
            val zoom = 7
            val half = spanKm * 0.5f
            val sw = LatLon.fromLocalKm(center, -half, -half)
            val ne = LatLon.fromLocalKm(center, half, half)

            val (minTx, maxTy) = latLonToTileIndex(sw.lat, sw.lon, zoom)
            val (maxTx, minTy) = latLonToTileIndex(ne.lat, ne.lon, zoom)

            val bitmaps = mutableMapOf<Pair<Int, Int>, Bitmap>()
            try {
                for (ty in minTy..maxTy) {
                    for (tx in minTx..maxTx) {
                        val bmp = fetchOrReadTile(zoom, tx, ty)
                        if (bmp != null) {
                            bitmaps[tx to ty] = bmp
                        }
                    }
                }
                if (bitmaps.isEmpty()) {
                    return@withContext buildAnalyticalFallback(center, spanKm, gridSize)
                }

                val heights = FloatArray(gridSize * gridSize)
                var minH = Float.POSITIVE_INFINITY
                var maxH = Float.NEGATIVE_INFINITY

                for (iy in 0 until gridSize) {
                    val northKm = -half + (iy.toFloat() / (gridSize - 1)) * spanKm
                    for (ix in 0 until gridSize) {
                        val eastKm = -half + (ix.toFloat() / (gridSize - 1)) * spanKm
                        val pt = LatLon.fromLocalKm(center, eastKm, northKm)
                        val h = sampleTerrarium(pt.lat, pt.lon, zoom, bitmaps)
                            ?: syntheticBrandenburgRelief(pt.lat, pt.lon)
                        val clamped = h.coerceIn(0f, 1200f)
                        heights[iy * gridSize + ix] = clamped
                        if (clamped < minH) minH = clamped
                        if (clamped > maxH) maxH = clamped
                    }
                }
                TerrainGrid(center, spanKm, gridSize, heights, minH, maxH, isRealDem = true)
            } finally {
                bitmaps.values.forEach { it.recycle() }
            }
        }

    private fun fetchOrReadTile(z: Int, x: Int, y: Int): Bitmap? {
        val file = File(demCacheDir, "${z}_${x}_${y}.png")
        if (file.exists() && file.length() > 256) {
            BitmapFactory.decodeFile(file.absolutePath)?.let { return it }
        }
        return try {
            val url = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$z/$x/$y.png"
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                file.writeBytes(bytes)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun latLonToTileIndex(lat: Double, lon: Double, zoom: Int): Pair<Int, Int> {
        val n = (1 shl zoom).toDouble()
        val latRad = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        val tx = floor((lon + 180.0) / 360.0 * n).toInt().coerceIn(0, (1 shl zoom) - 1)
        val ty = floor((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n)
            .toInt().coerceIn(0, (1 shl zoom) - 1)
        return tx to ty
    }

    private fun sampleTerrarium(
        lat: Double,
        lon: Double,
        zoom: Int,
        tiles: Map<Pair<Int, Int>, Bitmap>
    ): Float? {
        val n = (1 shl zoom).toDouble()
        val latRad = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        val xFloat = (lon + 180.0) / 360.0 * n
        val yFloat = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        val tx = floor(xFloat).toInt()
        val ty = floor(yFloat).toInt()
        val bmp = tiles[tx to ty] ?: return null
        val px = ((xFloat - tx) * bmp.width).toInt().coerceIn(0, bmp.width - 1)
        val py = ((yFloat - ty) * bmp.height).toInt().coerceIn(0, bmp.height - 1)
        val argb = bmp.getPixel(px, py)
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return ((r * 256.0 + g + b / 256.0) - 32768.0).toFloat()
    }

    private fun syntheticBrandenburgRelief(lat: Double, lon: Double): Float {
        if (lat < 49.5) {
            // Swiss Plateau (~420 m around Zurich) rising dramatically south into the Swiss Alps (2500-3400 m)
            // plus Jura ridge NW and Black Forest (Feldberg ~1490 m) North of the Rhine!
            val alpsRise = ((47.15 - lat).coerceAtLeast(0.0) * 2650.0).coerceAtMost(2900.0).toFloat()
            val alpinePeaks = (480.0 * abs(sin(lat * 26.0) * cos(lon * 22.0))).toFloat() *
                ((47.25 - lat).coerceIn(0.0, 0.8) / 0.8).toFloat()
            val blackForest = 780f * exp(-((lat - 47.87).pow(2) / 0.06 + (lon - 8.05).pow(2) / 0.14)).toFloat()
            val uetlibergAlbis = 380f * exp(-((lat - 47.31).pow(2) / 0.004 + (lon - 8.50).pow(2) / 0.004)).toFloat()
            val lakeZurichTrough = -55f * exp(-((lat - 47.28).pow(2) / 0.008 + (lon - 8.66).pow(2) / 0.04)).toFloat()
            return (415f + alpsRise + alpinePeaks + blackForest + uetlibergAlbis + lakeZurichTrough).coerceIn(260f, 3600f)
        }
        // Base glacial plain + southward rise toward Dresden/Ore Mountains + Fläming/Barnim/Müggelberge
        val southRise = ((52.0 - lat).coerceAtLeast(0.0) * 210.0).toFloat()
        val barnim = 42f * exp(-((lat - 52.68).pow(2) / 0.03 + (lon - 13.78).pow(2) / 0.12)).toFloat()
        val flaeming = 135f * exp(-((lat - 52.02).pow(2) / 0.05 + (lon - 12.65).pow(2) / 0.25)).toFloat()
        val mueggelberge = 78f * exp(-((lat - 52.416).pow(2) / 0.002 + (lon - 13.64).pow(2) / 0.004)).toFloat()
        val grunewald = 72f * exp(-((lat - 52.497).pow(2) / 0.003 + (lon - 13.24).pow(2) / 0.005)).toFloat()
        val glacialUndulation = (14.0 * sin(lat * 19.0) * cos(lon * 13.0) +
            9.0 * cos((lat + lon) * 31.0)).toFloat()
        val spreeValley = -18f * exp(-((lat - 52.50).pow(2) / 0.015)).toFloat()
        return (42f + southRise + barnim + flaeming + mueggelberge + grunewald + glacialUndulation + spreeValley)
            .coerceAtLeast(18f)
    }
}

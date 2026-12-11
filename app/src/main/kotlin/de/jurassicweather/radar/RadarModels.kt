package de.jurassicweather.radar

import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.RadarSite
import de.jurassicweather.geo.SwissLv95Projection
import java.io.File

enum class RadarQuantity {
    DBZH,
    VRADH
}

class PolarSweep(
    val site: RadarSite,
    val quantity: RadarQuantity,
    val elAngleDeg: Float,
    val rStartMeters: Float,
    val rScaleMeters: Float,
    val nRays: Int,
    val nBins: Int,
    /** Row-major [rayAzimuthDeg (0..359) * nBins + bin]. NaN = nodata/outside range. */
    val values: FloatArray
) {
    val maxRangeMeters: Float
        get() = rStartMeters + nBins * rScaleMeters

    fun sample(azimuthDeg: Float, slantRangeMeters: Float): Float {
        if (slantRangeMeters < rStartMeters || slantRangeMeters >= maxRangeMeters) {
            return Float.NaN
        }
        val bin = ((slantRangeMeters - rStartMeters) / rScaleMeters).toInt()
        if (bin < 0 || bin >= nBins) return Float.NaN

        var az = azimuthDeg % 360f
        if (az < 0f) az += 360f
        val ray = ((az / 360f) * nRays).toInt().coerceIn(0, nRays - 1)
        return values[ray * nBins + bin]
    }
}

class SiteVolumeScan(
    val site: RadarSite,
    /** Sorted ascending by [PolarSweep.elAngleDeg]. */
    val reflectivitySweeps: List<PolarSweep>,
    /** Sorted ascending by [PolarSweep.elAngleDeg]. Empty if velocity disabled/unavailable. */
    val velocitySweeps: List<PolarSweep>
)

/**
 * MeteoSwiss Open Government Data (data.geo.admin.ch) RZC 1-km Swiss national radar composite
 * across Albis (Zurich), La Dôle, Monte Lema, Plaine Morte, and Weissfluhjoch.
 * Stored as dBZ converted from mm/h via Marshall-Palmer (Z = 316 * R^1.5).
 */
class SwissCompositeGrid(
    val xSize: Int,
    val ySize: Int,
    val dbzValues: FloatArray
) {
    fun sampleDbz(lat: Double, lon: Double): Float {
        val (eastM, northM) = SwissLv95Projection.wgs84ToLv95(lat, lon)
        val col = ((eastM - SwissLv95Projection.RZC_ORIGIN_EAST_M) / SwissLv95Projection.RZC_PIXEL_SIZE_M).toInt()
        val row = ((SwissLv95Projection.RZC_TOP_NORTH_M - northM) / SwissLv95Projection.RZC_PIXEL_SIZE_M).toInt()
        if (col < 0 || col >= xSize || row < 0 || row >= ySize) return Float.NaN
        return dbzValues[row * xSize + col]
    }
}

/**
 * Packed 3D Cartesian volume of size [nx] * [ny] * [nz] * 2 bytes (RG8 format):
 * - Byte 0 (R): Reflectivity DBZH mapped [-5..+70 dBZ] -> [1..255], 0 = clear air.
 * - Byte 1 (G): Radial Velocity VRADH mapped [-45..+45 m/s] -> [1..255], 128 = 0 m/s.
 */
class VoxelFrame(
    val timestampLabel: String,
    val epochMinutes: Long,
    val nx: Int = DEFAULT_NX,
    val ny: Int = DEFAULT_NY,
    val nz: Int = DEFAULT_NZ,
    val spanKm: Float = DEFAULT_SPAN_KM,
    val maxAltKm: Float = DEFAULT_MAX_ALT_KM,
    val rgBytes: ByteArray,
    val maxDbz: Float,
    val maxEchoTopKm: Float,
    val maxAbsVelocityMps: Float,
    val activeSites: Set<RadarSite>,
    val backingFile: File? = null
) {
    fun toMeta(overrideFile: File? = backingFile): VoxelFrameMeta = VoxelFrameMeta(
        timestampLabel = timestampLabel,
        epochMinutes = epochMinutes,
        maxDbz = maxDbz,
        maxEchoTopKm = maxEchoTopKm,
        maxAbsVelocityMps = maxAbsVelocityMps,
        activeSites = activeSites,
        backingFile = overrideFile
    )

    companion object {
        const val DEFAULT_NX = 160
        const val DEFAULT_NY = 160
        const val DEFAULT_NZ = 40
        const val DEFAULT_SPAN_KM = 240f
        const val DEFAULT_MAX_ALT_KM = 16f
        const val FRAME_COUNT_60_MIN = 13

        fun encodeDbz(dbz: Float): Byte {
            if (dbz.isNaN() || dbz < -4.5f) return 0
            val norm = ((dbz + 5f) / 75f).coerceIn(0f, 1f)
            return (1 + (norm * 254f).toInt()).coerceIn(1, 255).toByte()
        }

        fun decodeDbz(b: Byte): Float {
            val u = b.toInt() and 0xFF
            if (u == 0) return -32f
            return -5f + ((u - 1) / 254f) * 75f
        }

        fun encodeVelocity(mps: Float): Byte {
            if (mps.isNaN()) return 128.toByte()
            val norm = (mps / 45f).coerceIn(-1f, 1f)
            return (128f + norm * 127f).toInt().coerceIn(1, 255).toByte()
        }

        fun decodeVelocity(b: Byte): Float {
            val u = b.toInt() and 0xFF
            return ((u - 128) / 127f) * 45f
        }
    }
}

/**
 * Tiny 64-byte frame metadata retained by ViewModel AFTER VoxelFrame.rgBytes (2.05 MB/frame)
 * has been uploaded into GPU 3D textures, preventing 27 MB heap retention!
 */
data class VoxelFrameMeta(
    val timestampLabel: String,
    val epochMinutes: Long,
    val maxDbz: Float,
    val maxEchoTopKm: Float,
    val maxAbsVelocityMps: Float,
    val activeSites: Set<RadarSite>,
    val backingFile: File?
)

enum class DataSourceMode {
    LIVE_DWD,
    JURASSIC_DEMO_CYCLONE,
    SAVED_DVR
}

data class WeatherSequence(
    val mode: DataSourceMode,
    val center: LatLon,
    val frames: List<VoxelFrame>,
    val hasVelocityData: Boolean,
    val statusBanner: String
)

data class WeatherSequenceMeta(
    val mode: DataSourceMode,
    val center: LatLon,
    val frameMetas: List<VoxelFrameMeta>,
    val hasVelocityData: Boolean,
    val statusBanner: String
)

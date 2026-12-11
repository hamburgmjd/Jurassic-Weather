package de.jurassicweather.radar

import de.jurassicweather.geo.RadarSite
import io.jhdf.HdfFile
import io.jhdf.api.Dataset
import io.jhdf.api.Group
import java.io.File
import kotlin.math.abs
import kotlin.math.log10

object OdimH5Decoder {

    /**
     * Decodes a DWD ODIM_H5 polar sweep using [HdfFile.fromBytes] in-memory storage
     * (avoiding FileChannel.map MappedByteBuffer native memory leaks across repeated runs!).
     */
    fun decodeSweepFile(file: File, site: RadarSite, expectedQuantity: RadarQuantity): PolarSweep? {
        if (!file.exists() || file.length() < 512L) return null
        return try {
            val bytes = file.readBytes()
            HdfFile.fromBytes(bytes).use { hdf ->
                val d1Where = hdf.getByPath("dataset1/where") as? Group ?: return null
                val d1What = hdf.getByPath("dataset1/data1/what") as? Group ?: return null
                val dataset = hdf.getByPath("dataset1/data1/data") as? Dataset ?: return null

                val elAngle = d1Where.attrFloat("elangle", 0.5f)
                val rScale = d1Where.attrFloat("rscale", 250f)
                val rStart = d1Where.attrFloat("rstart", 0f)
                val nRays = d1Where.attrInt("nrays", 360)
                val nBins = d1Where.attrInt("nbins", 720)

                val gain = d1What.attrFloat("gain", 1f)
                val offset = d1What.attrFloat("offset", 0f)
                val nodata = d1What.attrFloat("nodata", 65535f)
                val undetect = d1What.attrFloat("undetect", 0f)

                val rawData = dataset.data
                val out = FloatArray(nRays * nBins) { Float.NaN }

                if (rawData is Array<*>) {
                    val rows = minOf(rawData.size, nRays)
                    for (r in 0 until rows) {
                        when (val row = rawData[r]) {
                            is IntArray -> {
                                val cols = minOf(row.size, nBins)
                                val baseIdx = r * nBins
                                for (b in 0 until cols) {
                                    out[baseIdx + b] = convertRaw(
                                        row[b].toFloat(), gain, offset, nodata, undetect, expectedQuantity
                                    )
                                }
                            }
                            is ShortArray -> {
                                val cols = minOf(row.size, nBins)
                                val baseIdx = r * nBins
                                for (b in 0 until cols) {
                                    out[baseIdx + b] = convertRaw(
                                        (row[b].toInt() and 0xFFFF).toFloat(), gain, offset, nodata, undetect, expectedQuantity
                                    )
                                }
                            }
                            is ByteArray -> {
                                val cols = minOf(row.size, nBins)
                                val baseIdx = r * nBins
                                for (b in 0 until cols) {
                                    out[baseIdx + b] = convertRaw(
                                        (row[b].toInt() and 0xFF).toFloat(), gain, offset, nodata, undetect, expectedQuantity
                                    )
                                }
                            }
                        }
                    }
                }

                PolarSweep(
                    site = site,
                    quantity = expectedQuantity,
                    elAngleDeg = elAngle,
                    rStartMeters = rStart,
                    rScaleMeters = rScale,
                    nRays = nRays,
                    nBins = nBins,
                    values = out
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes a MeteoSwiss Open Data (data.geo.admin.ch) RZC ODIM_H5/V2_4 precipitation grid
     * purely in memory via [HdfFile.fromBytes], converting rain rate (mm/h) to reflectivity (dBZ)
     * using MeteoSwiss's operational Marshall-Palmer relationship Z = 316 * R^1.5.
     */
    fun decodeMeteoSwissRzcFile(file: File): SwissCompositeGrid? {
        if (!file.exists() || file.length() < 512L) return null
        return try {
            val bytes = file.readBytes()
            HdfFile.fromBytes(bytes).use { hdf ->
                val where = hdf.getByPath("where") as? Group ?: return null
                val dataset = hdf.getByPath("dataset1/data1/data") as? Dataset ?: return null
                val xSize = where.attrInt("xsize", 710)
                val ySize = where.attrInt("ysize", 640)

                val rawData = dataset.data
                val out = FloatArray(ySize * xSize) { Float.NaN }

                if (rawData is Array<*>) {
                    val rows = minOf(rawData.size, ySize)
                    for (r in 0 until rows) {
                        val baseIdx = r * xSize
                        when (val row = rawData[r]) {
                            is DoubleArray -> {
                                val cols = minOf(row.size, xSize)
                                for (c in 0 until cols) {
                                    val rateMmh = row[c]
                                    out[baseIdx + c] = rainRateToDbz(rateMmh.toFloat())
                                }
                            }
                            is FloatArray -> {
                                val cols = minOf(row.size, xSize)
                                for (c in 0 until cols) {
                                    out[baseIdx + c] = rainRateToDbz(row[c])
                                }
                            }
                        }
                    }
                }
                SwissCompositeGrid(xSize = xSize, ySize = ySize, dbzValues = out)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun rainRateToDbz(rateMmh: Float): Float {
        if (rateMmh.isNaN()) return Float.NaN
        if (rateMmh <= 0.02f) return -32f
        // MeteoSwiss operational Z = 316 * R^1.5 -> dBZ = 10*log10(316) + 15*log10(R) = 25.0 + 15*log10(R)
        return (25.0f + 15.0f * log10(rateMmh)).coerceIn(5f, 66f)
    }

    private fun convertRaw(
        raw: Float,
        gain: Float,
        offset: Float,
        nodata: Float,
        undetect: Float,
        quantity: RadarQuantity
    ): Float {
        if (abs(raw - nodata) < 0.5f) return Float.NaN
        if (abs(raw - undetect) < 0.5f) {
            return if (quantity == RadarQuantity.DBZH) -32f else Float.NaN
        }
        return raw * gain + offset
    }

    private fun Group.attrFloat(name: String, default: Float): Float {
        val data = attributes[name]?.data ?: return default
        return when (data) {
            is Number -> data.toFloat()
            is DoubleArray -> data.firstOrNull()?.toFloat() ?: default
            is FloatArray -> data.firstOrNull() ?: default
            is IntArray -> data.firstOrNull()?.toFloat() ?: default
            is LongArray -> data.firstOrNull()?.toFloat() ?: default
            else -> default
        }
    }

    private fun Group.attrInt(name: String, default: Int): Int {
        val data = attributes[name]?.data ?: return default
        return when (data) {
            is Number -> data.toInt()
            is IntArray -> data.firstOrNull() ?: default
            is LongArray -> data.firstOrNull()?.toInt() ?: default
            is DoubleArray -> data.firstOrNull()?.toInt() ?: default
            else -> default
        }
    }
}

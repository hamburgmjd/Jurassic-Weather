package de.jurassicweather.radar

import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.RadarRegion
import de.jurassicweather.geo.RadarSite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

class DwdRadarRepository(
    private val storageRoot: File,
    private val httpClient: OkHttpClient
) {
    private val rawHd5Dir = File(storageRoot, "radar_cache/raw_hd5").apply { mkdirs() }
    private val rawMchDir = File(storageRoot, "radar_cache/raw_meteoswiss").apply { mkdirs() }
    private val bakedVoxelDir = File(storageRoot, "radar_cache/baked_voxels").apply { mkdirs() }
    private val demoSessionDir = File(storageRoot, "radar_cache/demo_session").apply { mkdirs() }
    private val dvrArchiveDir = File(storageRoot, "storm_dvr_archives").apply { mkdirs() }

    private val dwdLineRegex = Regex(
        """href="(ras07-vol5minng01_sweeph5onem_(dbzh|vradh)_(\d{2})-(\d{12})\d{4}-([a-z]{3})-\d+-hd5)""""
    )
    private val mchAssetHrefRegex = Regex(
        """"(https://data\.geo\.admin\.ch/ch\.meteoschweiz\.ogd-radar-precip/[^"]+/rzc(\d{2})(\d{3})(\d{2})(\d{2})[a-z]{2}\.\d+\.h5)""""
    )
    private val utcStampFmt = DateTimeFormatter.ofPattern("yyyyMMddHHmm", Locale.US)
    private val utcDayFmt = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US)
    private val cetLabelFmt = DateTimeFormatter.ofPattern("HH:mm 'CET'", Locale.US)
        .withZone(ZoneId.of("Europe/Berlin"))

    private data class RemoteSweepRef(
        val fileName: String,
        val site: RadarSite,
        val quantity: RadarQuantity,
        val sweepIndex: Int,
        val bucketEpochMin: Long,
        val bucketKey: String,
        val url: String
    )

    private data class MeteoSwissRzcRef(
        val fileName: String,
        val bucketEpochMin: Long,
        val url: String
    )

    /**
     * Fetches, caches, decodes in-memory, and voxelizes the last 60 minutes (13 frames at 5-minute steps):
     * - For BERLIN_GERMANY: DWD 3D sweeps from PRO (Prötzel), UMD (Ummendorf), DRS (Dresden).
     * - For ZURICH_SWITZERLAND: MeteoSwiss Open Data (data.geo.admin.ch RZC across Albis + Swiss Rad4Alp)
     *   fused with DWD 3D Polarimetric Doppler sweeps from FBG (Feldberg, 68 km from ZRH), MEM (Memmingen), TUR (Türkheim).
     */
    suspend fun fetchLive60MinSequence(
        center: LatLon,
        includeVelocity: Boolean,
        onProgress: (String, Float) -> Unit
    ): WeatherSequence = withContext(Dispatchers.IO) {
        val region = RadarSite.regionForCoordinate(center)
        val dwdSites = RadarSite.dwd3dSitesForRegion(region)
        val isZurich = region == RadarRegion.ZURICH_SWITZERLAND

        val networkTitle = if (isZurich) {
            "METEOSWISS [ALB] + DWD 3D [FBG/MEM/TUR]"
        } else {
            "DWD 3D [PRO/UMD/DRS]"
        }
        onProgress("QUERYING $networkTitle...", 0.04f)

        val quantities = if (includeVelocity) {
            listOf(RadarQuantity.DBZH, RadarQuantity.VRADH)
        } else {
            listOf(RadarQuantity.DBZH)
        }

        // 1) Stream directory indexes line-by-line (uses <16 KB buffer instead of 10+ MB full-page strings!)
        val (dwdListings, mchByBucket) = coroutineScope {
            val dwdDeferred = dwdSites.flatMap { site ->
                quantities.map { qty ->
                    async { scrapeSiteDirectoryStreaming(site, qty) }
                }
            }
            val mchDeferred = if (isZurich) {
                async { fetchMeteoSwissRecentIndex() }
            } else null

            val allDwd = dwdDeferred.awaitAll().flatten()
            val mchMap = mchDeferred?.await().orEmpty()
            allDwd to mchMap
        }

        if (dwdListings.isEmpty() && mchByBucket.isEmpty()) {
            throw IllegalStateException("Radar servers unreachable or returned empty index")
        }

        // 2) Select latest 13 completed 5-minute buckets (60 minutes)
        val byBucket = dwdListings.groupBy { it.bucketEpochMin }
        val sortedBuckets: List<Long> = if (byBucket.isNotEmpty()) {
            byBucket.entries
                .filter { (_, refs) ->
                    refs.count { it.quantity == RadarQuantity.DBZH } >= 20
                }
                .map { it.key }
                .sorted()
                .takeLast(VoxelFrame.FRAME_COUNT_60_MIN)
        } else {
            mchByBucket.keys.sorted().takeLast(VoxelFrame.FRAME_COUNT_60_MIN)
        }

        if (sortedBuckets.isEmpty()) {
            throw IllegalStateException("No completed 5-minute radar volume scans found")
        }

        val regionTag = if (isZurich) "zrh" else "ber"
        val centerKey = String.format(
            Locale.US,
            "%s_%.2f_%.2f_%s",
            regionTag,
            center.lat,
            center.lon,
            if (includeVelocity) "zv" else "z"
        )
        val downloadGate = Semaphore(10)
        // Limit concurrent HDF5 decodes to 2 sweeps at a time so transient decode memory stays <3 MB!
        val decodeGate = Semaphore(2)
        val frames = ArrayList<VoxelFrame>(sortedBuckets.size)

        for ((idx, bucketEpochMin) in sortedBuckets.withIndex()) {
            coroutineContext.ensureActive()
            val refs = byBucket[bucketEpochMin].orEmpty()
            val mchRef = mchByBucket[bucketEpochMin]
            val bucketDt = LocalDateTime.ofEpochSecond(bucketEpochMin * 60L, 0, ZoneOffset.UTC)
            val bucketKey = utcStampFmt.format(bucketDt)
            val label = cetLabelFmt.format(Instant.ofEpochSecond(bucketEpochMin * 60L))
            val progressBase = 0.08f + (idx.toFloat() / sortedBuckets.size) * 0.88f

            val bakedFile = File(bakedVoxelDir, "v2_${centerKey}_$bucketKey.vxl")
            val cachedFrame = readBakedVoxelFrame(bakedFile)
            if (cachedFrame != null) {
                onProgress("LOADED CACHED VOXEL FRAME ${idx + 1}/${sortedBuckets.size} [$label]", progressBase)
                frames.add(cachedFrame)
                continue
            }

            onProgress(
                "SYNCING $networkTitle ${idx + 1}/${sortedBuckets.size} [$label]...",
                progressBase
            )

            val bucketDir = File(rawHd5Dir, "${regionTag}_$bucketKey").apply { mkdirs() }
            val (localFiles, mchLocalFile) = coroutineScope {
                val dwdDownloads = refs.map { ref ->
                    async {
                        downloadGate.withPermit {
                            val target = File(bucketDir, ref.fileName)
                            if (!target.exists() || target.length() < 1024L) {
                                downloadFile(ref.url, target)
                            }
                            if (target.exists() && target.length() >= 1024L) ref to target else null
                        }
                    }
                }
                val mchDownload = if (mchRef != null) {
                    async {
                        downloadGate.withPermit {
                            val target = File(rawMchDir, mchRef.fileName)
                            if (!target.exists() || target.length() < 1024L) {
                                downloadFile(mchRef.url, target)
                            }
                            if (target.exists() && target.length() >= 1024L) target else null
                        }
                    }
                } else null

                dwdDownloads.awaitAll().filterNotNull() to mchDownload?.await()
            }

            // Decode HDF5 sweeps with bounded concurrency (zero MappedByteBuffer leaks!)
            val siteVolumes = coroutineScope {
                dwdSites.map { site ->
                    async(Dispatchers.Default) {
                        val siteFiles = localFiles.filter { it.first.site == site }
                        val zSweeps = ArrayList<PolarSweep>(10)
                        for (pair in siteFiles) {
                            if (pair.first.quantity == RadarQuantity.DBZH) {
                                decodeGate.withPermit {
                                    OdimH5Decoder.decodeSweepFile(pair.second, site, RadarQuantity.DBZH)
                                        ?.let { zSweeps.add(it) }
                                }
                            }
                        }
                        zSweeps.sortBy { it.elAngleDeg }

                        val vSweeps = ArrayList<PolarSweep>(10)
                        if (includeVelocity) {
                            for (pair in siteFiles) {
                                if (pair.first.quantity == RadarQuantity.VRADH) {
                                    decodeGate.withPermit {
                                        OdimH5Decoder.decodeSweepFile(pair.second, site, RadarQuantity.VRADH)
                                            ?.let { vSweeps.add(it) }
                                    }
                                }
                            }
                            vSweeps.sortBy { it.elAngleDeg }
                        }

                        SiteVolumeScan(site, zSweeps, vSweeps)
                    }
                }.awaitAll()
            }

            val swissGrid = if (mchLocalFile != null) {
                decodeGate.withPermit {
                    OdimH5Decoder.decodeMeteoSwissRzcFile(mchLocalFile)
                }
            } else null

            val rawFrame = RadarVoxelizer.voxelize(
                timestampLabel = label,
                epochMinutes = bucketEpochMin,
                center = center,
                siteVolumes = siteVolumes,
                swissComposite = swissGrid
            )
            writeBakedVoxelFrame(bakedFile, rawFrame)
            frames.add(
                VoxelFrame(
                    timestampLabel = rawFrame.timestampLabel,
                    epochMinutes = rawFrame.epochMinutes,
                    nx = rawFrame.nx,
                    ny = rawFrame.ny,
                    nz = rawFrame.nz,
                    spanKm = rawFrame.spanKm,
                    maxAltKm = rawFrame.maxAltKm,
                    rgBytes = rawFrame.rgBytes,
                    maxDbz = rawFrame.maxDbz,
                    maxEchoTopKm = rawFrame.maxEchoTopKm,
                    maxAbsVelocityMps = rawFrame.maxAbsVelocityMps,
                    activeSites = rawFrame.activeSites,
                    backingFile = bakedFile
                )
            )
        }

        pruneOldCache()
        val peakDbz = frames.maxOfOrNull { it.maxDbz } ?: 0f
        val activeSiteCodes = frames.flatMap { it.activeSites }.distinct().joinToString("/") { it.code.uppercase() }
        val srcPrefix = if (isZurich) "LIVE ZRH [MCH+DWD:" else "LIVE BER [DWD:"
        val calmHint = if (peakDbz < 12f) " • CALM SKIES" else ""

        onProgress("3D RADAR VOLUME READY", 1.0f)
        WeatherSequence(
            mode = DataSourceMode.LIVE_DWD,
            center = center,
            frames = frames,
            hasVelocityData = includeVelocity,
            statusBanner = "$srcPrefix $activeSiteCodes] • ${frames.size} FRAMES • PEAK ${peakDbz.toInt()} dBZ$calmHint"
        )
    }

    /**
     * Caches demo frames on local storage so ViewModel does NOT need to keep 26.7 MB of rgBytes
     * on the JVM heap just in case the user clicks SAVE DVR.
     */
    suspend fun persistDemoSessionFiles(frames: List<VoxelFrame>): List<File> = withContext(Dispatchers.IO) {
        frames.mapIndexed { idx, frame ->
            val f = File(demoSessionDir, "demo_%02d.vxl".format(Locale.US, idx))
            writeBakedVoxelFrame(f, frame)
            f
        }
    }

    /**
     * Archives the active 60-minute 3D storm sequence permanently to the Fold 8's 1 TB local storage
     * directly from disk-backed .vxl files (zero heap retention needed!).
     */
    suspend fun saveDvrFromMeta(meta: WeatherSequenceMeta): File = withContext(Dispatchers.IO) {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)
            .withZone(ZoneId.of("Europe/Berlin"))
            .format(Instant.now())
        val tag = if (meta.mode == DataSourceMode.JURASSIC_DEMO_CYCLONE) "cyclone" else "live"
        val outDir = File(dvrArchiveDir, "${tag}_$stamp").apply { mkdirs() }
        File(outDir, "meta.txt").writeText("${meta.center.lat},${meta.center.lon},${meta.hasVelocityData}\n")
        meta.frameMetas.forEachIndexed { idx, fm ->
            val src = fm.backingFile
            if (src != null && src.exists()) {
                src.copyTo(File(outDir, "frame_%02d.vxl".format(Locale.US, idx)), overwrite = true)
            }
        }
        outDir
    }

    fun getStorageStatsMb(): Pair<Long, Int> {
        val cacheBytes = storageRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val dvrCount = dvrArchiveDir.listFiles()?.count { it.isDirectory } ?: 0
        return (cacheBytes / (1024L * 1024L)) to dvrCount
    }

    /**
     * Streams the DWD nginx directory index line-by-line instead of allocating a 1.7 MB String per directory.
     */
    private fun scrapeSiteDirectoryStreaming(site: RadarSite, quantity: RadarQuantity): List<RemoteSweepRef> {
        val dirProduct = when (quantity) {
            RadarQuantity.DBZH -> "sweep_vol_z"
            RadarQuantity.VRADH -> "sweep_vol_v"
        }
        val baseUrl = "https://opendata.dwd.de/weather/radar/sites/$dirProduct/${site.code}/hdf5/filter_polarimetric/"
        val req = Request.Builder().url(baseUrl).build()

        val cutoffEpochMin = (Instant.now().epochSecond / 60L) - 105L
        val cutoffUtcStr = utcStampFmt.format(
            LocalDateTime.ofEpochSecond(cutoffEpochMin * 60L, 0, ZoneOffset.UTC)
        )
        val results = ArrayList<RemoteSweepRef>(220)

        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body ?: return emptyList()
                body.byteStream().bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!line.contains("ras07-")) continue
                        val match = dwdLineRegex.find(line) ?: continue
                        val rawUtc12 = match.groupValues[4]
                        if (rawUtc12 < cutoffUtcStr) continue
                        val fileName = match.groupValues[1]
                        val sweepIdx = match.groupValues[3].toIntOrNull() ?: continue
                        val dt = runCatching { LocalDateTime.parse(rawUtc12, utcStampFmt) }.getOrNull() ?: continue
                        val exactEpochMin = dt.toEpochSecond(ZoneOffset.UTC) / 60L
                        val bucketEpochMin = (exactEpochMin / 5L) * 5L
                        val bucketDt = LocalDateTime.ofEpochSecond(bucketEpochMin * 60L, 0, ZoneOffset.UTC)
                        val bucketKey = utcStampFmt.format(bucketDt)

                        results.add(
                            RemoteSweepRef(
                                fileName = fileName,
                                site = site,
                                quantity = quantity,
                                sweepIndex = sweepIdx,
                                bucketEpochMin = bucketEpochMin,
                                bucketKey = bucketKey,
                                url = baseUrl + fileName
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }
        return results
    }

    /**
     * Queries MeteoSwiss Open Government Data STAC endpoint (data.geo.admin.ch) for today's
     * (and yesterday's near UTC midnight) 5-minute RZC national Swiss radar HDF5 assets.
     */
    private fun fetchMeteoSwissRecentIndex(): Map<Long, MeteoSwissRzcRef> {
        val nowUtc = LocalDateTime.now(ZoneOffset.UTC)
        val cutoffEpochMin = (Instant.now().epochSecond / 60L) - 105L
        val datesToCheck = buildList {
            if (nowUtc.hour == 0 && nowUtc.minute < 80) {
                add(nowUtc.toLocalDate().minusDays(1))
            }
            add(nowUtc.toLocalDate())
        }

        val map = HashMap<Long, MeteoSwissRzcRef>(32)
        for (date in datesToCheck) {
            val itemKey = "${utcDayFmt.format(date)}-ch"
            val url = "https://data.geo.admin.ch/api/stac/v1/collections/ch.meteoschweiz.ogd-radar-precip/items/$itemKey"
            val req = Request.Builder().url(url).build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body ?: return@use
                    body.byteStream().bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (!line.contains("/rzc")) continue
                            for (m in mchAssetHrefRegex.findAll(line)) {
                                val href = m.groupValues[1]
                                val yy = m.groupValues[2].toIntOrNull() ?: continue
                                val ddd = m.groupValues[3].toIntOrNull() ?: continue
                                val hh = m.groupValues[4].toIntOrNull() ?: continue
                                val mm = m.groupValues[5].toIntOrNull() ?: continue
                                val dt = runCatching {
                                    LocalDate.ofYearDay(2000 + yy, ddd).atTime(hh, mm)
                                }.getOrNull() ?: continue
                                val epochMin = (dt.toEpochSecond(ZoneOffset.UTC) / 60L / 5L) * 5L
                                if (epochMin >= cutoffEpochMin) {
                                    map[epochMin] = MeteoSwissRzcRef(
                                        fileName = href.substringAfterLast('/'),
                                        bucketEpochMin = epochMin,
                                        url = href
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return map
    }

    private fun downloadFile(url: String, dest: File) {
        try {
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body ?: return
                tmp.outputStream().buffered().use { out ->
                    body.byteStream().copyTo(out)
                }
            }
            if (tmp.exists() && tmp.length() > 512L) {
                tmp.renameTo(dest)
            } else {
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun writeBakedVoxelFrame(file: File, frame: VoxelFrame) {
        try {
            DataOutputStream(file.outputStream().buffered()).use { out ->
                out.writeInt(0x4A575632) // Magic 'JWV2'
                out.writeUTF(frame.timestampLabel)
                out.writeLong(frame.epochMinutes)
                out.writeInt(frame.nx)
                out.writeInt(frame.ny)
                out.writeInt(frame.nz)
                out.writeFloat(frame.spanKm)
                out.writeFloat(frame.maxAltKm)
                out.writeFloat(frame.maxDbz)
                out.writeFloat(frame.maxEchoTopKm)
                out.writeFloat(frame.maxAbsVelocityMps)
                out.writeUTF(frame.activeSites.joinToString(",") { it.name })
                out.writeInt(frame.rgBytes.size)
                out.write(frame.rgBytes)
            }
        } catch (_: Exception) {
        }
    }

    fun readBakedVoxelFrame(file: File): VoxelFrame? {
        if (!file.exists() || file.length() < 1024L) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { inp ->
                val magic = inp.readInt()
                if (magic != 0x4A575632 && magic != 0x4A575658) return null
                val label = inp.readUTF()
                val epochMin = inp.readLong()
                val nx = inp.readInt()
                val ny = inp.readInt()
                val nz = inp.readInt()
                val spanKm = inp.readFloat()
                val maxAltKm = inp.readFloat()
                val maxDbz = inp.readFloat()
                val maxEchoTopKm = inp.readFloat()
                val maxVel = inp.readFloat()
                val sitesRaw = inp.readUTF()
                val sites = sitesRaw.split(",")
                    .filter { it.isNotBlank() }
                    .mapNotNull { runCatching { RadarSite.valueOf(it) }.getOrNull() }
                    .toSet()
                val len = inp.readInt()
                if (len != nx * ny * nz * 2) return null
                val bytes = ByteArray(len)
                inp.readFully(bytes)
                VoxelFrame(
                    timestampLabel = label,
                    epochMinutes = epochMin,
                    nx = nx,
                    ny = ny,
                    nz = nz,
                    spanKm = spanKm,
                    maxAltKm = maxAltKm,
                    rgBytes = bytes,
                    maxDbz = maxDbz,
                    maxEchoTopKm = maxEchoTopKm,
                    maxAbsVelocityMps = maxVel,
                    activeSites = sites,
                    backingFile = file
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun pruneOldCache() {
        val cutoffMillis = System.currentTimeMillis() - 3L * 3600L * 1000L
        rawHd5Dir.listFiles()?.forEach { dir ->
            if (dir.lastModified() < cutoffMillis) dir.deleteRecursively()
        }
        rawMchDir.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoffMillis) f.delete()
        }
        bakedVoxelDir.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoffMillis) f.delete()
        }
    }
}

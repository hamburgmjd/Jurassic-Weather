package de.jurassicweather.ui

import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.jurassicweather.geo.LatLon
import de.jurassicweather.geo.LocationPreset
import de.jurassicweather.geo.RadarRegion
import de.jurassicweather.geo.RadarSite
import de.jurassicweather.geo.TerrainRepository
import de.jurassicweather.gl.CameraPreset
import de.jurassicweather.gl.CloudRenderStyle
import de.jurassicweather.gl.JurassicSceneRenderer
import de.jurassicweather.radar.DataSourceMode
import de.jurassicweather.radar.DemoCycloneGenerator
import de.jurassicweather.radar.DwdRadarRepository
import de.jurassicweather.radar.WeatherSequence
import de.jurassicweather.radar.WeatherSequenceMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class JurassicUiState(
    val locationPreset: LocationPreset = LocationPreset.BER,
    val center: LatLon = LatLon.BERLIN_CENTER,
    val activeRegion: RadarRegion = RadarRegion.BERLIN_GERMANY,
    val hasValidEuropeanGps: Boolean = false,
    val isRealDemLoaded: Boolean = false,
    val isSatelliteLoaded: Boolean = false,
    val mode: DataSourceMode = DataSourceMode.LIVE_DWD,
    val activeCameraPreset: CameraPreset = CameraPreset.ISO,
    val cloudRenderStyle: CloudRenderStyle = CloudRenderStyle.CFD_CLOUDS,
    val satelliteBrightness: Float = 0.75f,
    val isLoading: Boolean = true,
    val loadingMessage: String = "INITIALIZING SGI DOPPLER SUBSYSTEM...",
    val loadingProgress: Float = 0.02f,
    val statusBanner: String = "SECTOR: BERLIN [240x240 KM]",
    val frameLabels: List<String> = emptyList(),
    val activeFrameIndex: Int = 0,
    val isPlaying: Boolean = true,
    val playbackSpeed: Float = 1f,
    val showVelocityOverlay: Boolean = false,
    val dbzFloor: Float = 15f,
    val verticalExaggeration: Float = 5.0f,
    val currentFramePeakDbz: Float = 0f,
    val currentFrameEchoTopKm: Float = 0f,
    val currentFrameMaxVelMps: Float = 0f,
    val activeSites: Set<RadarSite> = RadarSite.sitesForRegion(RadarRegion.BERLIN_GERMANY).toSet(),
    val cacheUsedMb: Long = 0L,
    val savedDvrCount: Int = 0,
    val noticeMessage: String? = null
)

class WeatherViewModel(application: Application) : AndroidViewModel(application) {

    val sceneRenderer = JurassicSceneRenderer()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val storageRoot = application.filesDir
    private val terrainRepo = TerrainRepository(storageRoot, httpClient)
    private val radarRepo = DwdRadarRepository(storageRoot, httpClient)

    private val _uiState = MutableStateFlow(JurassicUiState())
    val uiState: StateFlow<JurassicUiState> = _uiState.asStateFlow()

    // Decoupled timeline slider state so 60 FPS playback NEVER triggers full-screen HUD recomposition!
    private val _timelinePosition = MutableStateFlow(0f)
    val timelinePosition: StateFlow<Float> = _timelinePosition.asStateFlow()

    // Retain ONLY lightweight metadata (<1 KB) instead of 26.7 MB VoxelFrame ByteArrays!
    private var activeSequenceMeta: WeatherSequenceMeta? = null
    private var lastEuropeanGpsCoord: LatLon? = null

    private var fetchJob: Job? = null
    private var terrainJob: Job? = null

    init {
        sceneRenderer.diskReloadRepo = radarRepo

        val initialCenter = LatLon.BERLIN_CENTER
        sceneRenderer.submitTerrain(terrainRepo.buildAnalyticalFallback(initialCenter))
        refreshTerrainAndSatelliteAsync(initialCenter)

        startLightweightTimelineObserver()
        loadLiveRadar(includeVelocity = false)
        startAutoRefreshTimer()
    }

    fun updateDeviceLocation(context: Context) {
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            var best: Location? = null
            for (p in providers) {
                if (runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) {
                    @Suppress("MissingPermission")
                    val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull()
                    if (loc != null && (best == null || loc.time > best.time)) {
                        best = loc
                    }
                }
            }
            if (best != null) {
                val candidate = LatLon(best.latitude, best.longitude)
                // Valid Central European coverage envelope covering both Germany (BER) and Switzerland (ZRH)
                val inCentralEurope = candidate.lat in 45.0..56.0 && candidate.lon in 5.0..17.0
                if (inCentralEurope) {
                    lastEuropeanGpsCoord = candidate
                    _uiState.update { it.copy(hasValidEuropeanGps = true) }
                    if (_uiState.value.locationPreset == LocationPreset.GPS) {
                        applyLocationCenter(LocationPreset.GPS, candidate)
                    }
                }
            }
        } catch (_: SecurityException) {
        }
    }

    fun selectLocationPreset(preset: LocationPreset, context: Context? = null) {
        if (preset == LocationPreset.GPS && context != null) {
            updateDeviceLocation(context)
        }
        val targetCenter = when (preset) {
            LocationPreset.BER -> LatLon.BERLIN_CENTER
            LocationPreset.ZRH -> LatLon.ZURICH_CENTER
            LocationPreset.GPS -> lastEuropeanGpsCoord ?: _uiState.value.center
        }
        val notice = if (preset == LocationPreset.GPS && lastEuropeanGpsCoord == null) {
            "GPS LOCK PENDING / OUTSIDE EUROPE — USING CURRENT SECTOR"
        } else null

        if (notice != null) {
            showTemporaryNotice(notice)
        }
        applyLocationCenter(preset, targetCenter)
    }

    private fun applyLocationCenter(preset: LocationPreset, newCenter: LatLon) {
        val prevState = _uiState.value
        val movedSignificantly = newCenter.distanceKmTo(prevState.center) > 1.5
        val newRegion = RadarSite.regionForCoordinate(newCenter)

        _uiState.update {
            it.copy(
                locationPreset = preset,
                center = newCenter,
                activeRegion = newRegion,
                activeSites = RadarSite.sitesForRegion(newRegion).toSet(),
                isRealDemLoaded = if (movedSignificantly) false else it.isRealDemLoaded,
                isSatelliteLoaded = if (movedSignificantly) false else it.isSatelliteLoaded
            )
        }

        if (movedSignificantly) {
            sceneRenderer.submitTerrain(terrainRepo.buildAnalyticalFallback(newCenter))
            refreshTerrainAndSatelliteAsync(newCenter)
            if (_uiState.value.mode == DataSourceMode.LIVE_DWD) {
                loadLiveRadar(_uiState.value.showVelocityOverlay)
            } else {
                loadDemoCyclone()
            }
        }
    }

    fun selectMode(mode: DataSourceMode) {
        if (mode == _uiState.value.mode && !_uiState.value.isLoading && activeSequenceMeta != null) return
        when (mode) {
            DataSourceMode.LIVE_DWD -> loadLiveRadar(_uiState.value.showVelocityOverlay)
            DataSourceMode.JURASSIC_DEMO_CYCLONE -> loadDemoCyclone()
            DataSourceMode.SAVED_DVR -> Unit
        }
    }

    fun toggleVelocityOverlay() {
        val next = !_uiState.value.showVelocityOverlay
        sceneRenderer.showVelocityOverlay = next
        _uiState.update { it.copy(showVelocityOverlay = next) }

        val meta = activeSequenceMeta
        if (next && _uiState.value.mode == DataSourceMode.LIVE_DWD && (meta == null || !meta.hasVelocityData)) {
            loadLiveRadar(includeVelocity = true)
        }
    }

    fun toggleCloudRenderStyle() {
        val next = when (_uiState.value.cloudRenderStyle) {
            CloudRenderStyle.CFD_CLOUDS -> CloudRenderStyle.IRIX_SHELLS
            CloudRenderStyle.IRIX_SHELLS -> CloudRenderStyle.CFD_CLOUDS
        }
        sceneRenderer.cloudRenderStyle = next
        _uiState.update { it.copy(cloudRenderStyle = next) }
    }

    fun setSatelliteBrightness(value: Float) {
        val clamped = value.coerceIn(0f, 1.5f)
        sceneRenderer.satelliteBrightness = clamped
        _uiState.update { it.copy(satelliteBrightness = clamped) }
    }

    fun togglePlayPause() {
        val next = !_uiState.value.isPlaying
        sceneRenderer.isPlaying = next
        _uiState.update { it.copy(isPlaying = next) }
    }

    fun cyclePlaybackSpeed() {
        val next = when (_uiState.value.playbackSpeed) {
            1f -> 2f
            2f -> 4f
            else -> 1f
        }
        sceneRenderer.playbackSpeed = next
        _uiState.update { it.copy(playbackSpeed = next) }
    }

    fun scrubTimeline(position: Float) {
        val count = _uiState.value.frameLabels.size.coerceAtLeast(1)
        val clamped = position.coerceIn(0f, (count - 1).toFloat())
        sceneRenderer.isPlaying = false
        sceneRenderer.continuousFramePosition = clamped
        _timelinePosition.value = clamped
        syncDiscreteFrameMetrics(clamped.roundToInt(), forceStopPlaying = true)
    }

    fun setDbzFloor(value: Float) {
        val clamped = value.coerceIn(5f, 48f)
        sceneRenderer.dbzFloor = clamped
        _uiState.update { it.copy(dbzFloor = clamped) }
    }

    fun setVerticalExaggeration(value: Float) {
        val clamped = value.coerceIn(1.5f, 8.0f)
        sceneRenderer.verticalExaggeration = clamped
        _uiState.update { it.copy(verticalExaggeration = clamped) }
    }

    fun selectCameraPreset(preset: CameraPreset) {
        sceneRenderer.animateToPreset(preset)
        _uiState.update { it.copy(activeCameraPreset = preset) }
    }

    fun forceRefreshLiveRadar() {
        loadLiveRadar(_uiState.value.showVelocityOverlay)
    }

    fun saveCurrentToDvr() {
        val meta = activeSequenceMeta ?: return
        viewModelScope.launch {
            val savedDir = radarRepo.saveDvrFromMeta(meta)
            val (usedMb, dvrCount) = radarRepo.getStorageStatsMb()
            _uiState.update {
                it.copy(
                    cacheUsedMb = usedMb,
                    savedDvrCount = dvrCount
                )
            }
            showTemporaryNotice("ARCHIVED 60-MIN 3D VOLUME TO 1TB DVR (${savedDir.name})")
        }
    }

    private fun showTemporaryNotice(msg: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(noticeMessage = msg) }
            delay(3200)
            _uiState.update { if (it.noticeMessage == msg) it.copy(noticeMessage = null) else it }
        }
    }

    private fun loadLiveRadar(includeVelocity: Boolean) {
        fetchJob?.cancel()
        fetchJob = viewModelScope.launch {
            val center = _uiState.value.center
            val region = RadarSite.regionForCoordinate(center)
            val connectMsg = if (region == RadarRegion.ZURICH_SWITZERLAND) {
                "CONNECTING TO METEOSWISS [ALB] + DWD 3D [FBG/MEM/TUR]..."
            } else {
                "CONNECTING TO DWD OPEN DATA [PRO / UMD / DRS]..."
            }

            // Release previous sequence metadata before starting new fetch
            activeSequenceMeta = null

            _uiState.update {
                it.copy(
                    mode = DataSourceMode.LIVE_DWD,
                    isLoading = true,
                    loadingMessage = connectMsg,
                    loadingProgress = 0.04f
                )
            }
            try {
                var lastProgressMs = 0L
                val seq = radarRepo.fetchLive60MinSequence(
                    center = center,
                    includeVelocity = includeVelocity,
                    onProgress = { msg, prog ->
                        val now = System.currentTimeMillis()
                        if (prog >= 0.99f || now - lastProgressMs >= 120L) {
                            lastProgressMs = now
                            _uiState.update { s ->
                                s.copy(loadingMessage = msg, loadingProgress = prog)
                            }
                        }
                    }
                )
                applyWeatherSequenceAndReleaseHeap(seq, persistDemoToDisk = false)
            } catch (ce: CancellationException) {
                // CRITICAL FIX: Never swallow CancellationException! Rethrow so cancelled jobs exit immediately!
                throw ce
            } catch (e: Exception) {
                val fallback = DemoCycloneGenerator.generateSequence(center)
                applyWeatherSequenceAndReleaseHeap(
                    fallback.copy(
                        statusBanner = "RADAR OFFLINE (${e.message?.take(24) ?: "NETWORK"}) — SHOWING 3D SIM"
                    ),
                    persistDemoToDisk = true
                )
            }
        }
    }

    private fun loadDemoCyclone() {
        fetchJob?.cancel()
        fetchJob = viewModelScope.launch {
            val center = _uiState.value.center
            activeSequenceMeta = null

            _uiState.update {
                it.copy(
                    mode = DataSourceMode.JURASSIC_DEMO_CYCLONE,
                    isLoading = true,
                    loadingMessage = "SYNTHESIZING 3D SUPERCELL & RANKINE VORTEX...",
                    loadingProgress = 0.35f
                )
            }
            try {
                val seq = DemoCycloneGenerator.generateSequence(center)
                applyWeatherSequenceAndReleaseHeap(seq, persistDemoToDisk = true)
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    /**
     * Submits frames to OpenGL (which uploads them to VRAM and immediately clears its reference)
     * and stores ONLY tiny 64-byte [VoxelFrameMeta] objects on the JVM heap!
     */
    private suspend fun applyWeatherSequenceAndReleaseHeap(
        seq: WeatherSequence,
        persistDemoToDisk: Boolean
    ) {
        val demoFiles = if (persistDemoToDisk) {
            radarRepo.persistDemoSessionFiles(seq.frames)
        } else null

        val metas = seq.frames.mapIndexed { idx, frame ->
            frame.toMeta(overrideFile = demoFiles?.getOrNull(idx) ?: frame.backingFile)
        }
        val framesWithBacking = if (demoFiles != null) {
            seq.frames.mapIndexed { idx, f ->
                de.jurassicweather.radar.VoxelFrame(
                    timestampLabel = f.timestampLabel,
                    epochMinutes = f.epochMinutes,
                    nx = f.nx,
                    ny = f.ny,
                    nz = f.nz,
                    spanKm = f.spanKm,
                    maxAltKm = f.maxAltKm,
                    rgBytes = f.rgBytes,
                    maxDbz = f.maxDbz,
                    maxEchoTopKm = f.maxEchoTopKm,
                    maxAbsVelocityMps = f.maxAbsVelocityMps,
                    activeSites = f.activeSites,
                    backingFile = demoFiles.getOrNull(idx)
                )
            }
        } else {
            seq.frames
        }

        activeSequenceMeta = WeatherSequenceMeta(
            mode = seq.mode,
            center = seq.center,
            frameMetas = metas,
            hasVelocityData = seq.hasVelocityData,
            statusBanner = seq.statusBanner
        )

        val lastIdx = (metas.size - 1).coerceAtLeast(0)
        sceneRenderer.submitVoxelFrames(framesWithBacking)
        sceneRenderer.continuousFramePosition = lastIdx.toFloat()
        sceneRenderer.isPlaying = _uiState.value.isPlaying
        _timelinePosition.value = lastIdx.toFloat()

        val (usedMb, dvrCount) = radarRepo.getStorageStatsMb()
        val lastMeta = metas.lastOrNull()
        val region = RadarSite.regionForCoordinate(seq.center)

        _uiState.update {
            it.copy(
                mode = seq.mode,
                isLoading = false,
                loadingProgress = 1f,
                statusBanner = seq.statusBanner,
                frameLabels = metas.map { m -> m.timestampLabel },
                activeFrameIndex = lastIdx,
                currentFramePeakDbz = lastMeta?.maxDbz ?: 0f,
                currentFrameEchoTopKm = lastMeta?.maxEchoTopKm ?: 0f,
                currentFrameMaxVelMps = lastMeta?.maxAbsVelocityMps ?: 0f,
                activeSites = lastMeta?.activeSites.orEmpty().ifEmpty {
                    RadarSite.sitesForRegion(region).toSet()
                },
                cacheUsedMb = usedMb,
                savedDvrCount = dvrCount
            )
        }
    }

    private fun refreshTerrainAndSatelliteAsync(center: LatLon) {
        terrainJob?.cancel()
        terrainJob = viewModelScope.launch {
            launch {
                val demGrid = terrainRepo.loadDemTerrain(center)
                sceneRenderer.submitTerrain(demGrid)
                _uiState.update { it.copy(isRealDemLoaded = demGrid.isRealDem) }
            }
            launch {
                val satBmp = terrainRepo.loadSatelliteMosaic(center)
                if (satBmp != null) {
                    sceneRenderer.submitSatelliteMosaic(satBmp)
                    _uiState.update { it.copy(isSatelliteLoaded = true) }
                }
            }
        }
    }

    /**
     * Lightweight 6 Hz observer that reads the GL thread's hardware-timed [JurassicSceneRenderer.continuousFramePosition].
     * Updates [_timelinePosition] for the slider thumb and ONLY touches [_uiState] when the integer 5-minute frame changes!
     */
    private fun startLightweightTimelineObserver() {
        viewModelScope.launch {
            while (isActive) {
                delay(150L)
                val state = _uiState.value
                if (!state.isPlaying || state.isLoading || state.frameLabels.size <= 1) continue

                val pos = sceneRenderer.continuousFramePosition
                _timelinePosition.value = pos
                val discreteIdx = pos.roundToInt().coerceIn(0, state.frameLabels.size - 1)
                if (discreteIdx != state.activeFrameIndex) {
                    syncDiscreteFrameMetrics(discreteIdx, forceStopPlaying = false)
                }
            }
        }
    }

    private fun syncDiscreteFrameMetrics(idx: Int, forceStopPlaying: Boolean) {
        val metas = activeSequenceMeta?.frameMetas ?: return
        if (metas.isEmpty()) return
        val safeIdx = idx.coerceIn(0, metas.size - 1)
        val m = metas[safeIdx]
        _uiState.update {
            it.copy(
                activeFrameIndex = safeIdx,
                isPlaying = if (forceStopPlaying) false else it.isPlaying,
                currentFramePeakDbz = m.maxDbz,
                currentFrameEchoTopKm = m.maxEchoTopKm,
                currentFrameMaxVelMps = m.maxAbsVelocityMps
            )
        }
    }

    private fun startAutoRefreshTimer() {
        viewModelScope.launch {
            while (isActive) {
                delay(5L * 60L * 1000L)
                if (_uiState.value.mode == DataSourceMode.LIVE_DWD && !_uiState.value.isLoading) {
                    loadLiveRadar(_uiState.value.showVelocityOverlay)
                }
            }
        }
    }
}

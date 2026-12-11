package de.jurassicweather.gl

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import de.jurassicweather.geo.RadarSite
import de.jurassicweather.geo.RegionalVectorAtlas
import de.jurassicweather.geo.TerrainGrid
import de.jurassicweather.geo.VectorLayerKind
import de.jurassicweather.radar.DwdRadarRepository
import de.jurassicweather.radar.VoxelFrame
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*

enum class CloudRenderStyle(val shaderId: Int, val shortLabel: String) {
    CFD_CLOUDS(0, "CFD CLOUDS"),
    IRIX_SHELLS(1, "IRIX SHELLS")
}

enum class CameraPreset(
    val label: String,
    val yawDeg: Float,
    val pitchDeg: Float,
    val distanceKm: Float
) {
    ISO("ISO", -32f, 28f, 265f),
    SOUTH("SOUTH", 0f, 24f, 250f),
    WEST("WEST", -88f, 24f, 250f),
    LOW_3D("LOW 3D", -18f, 13f, 165f),
    TOP("TOP", 0f, 82f, 290f)
}

class JurassicSceneRenderer : GLSurfaceView.Renderer {

    // Optional repository hook used ONLY if EGL context is destroyed and needs to reload .vxl from disk
    @Volatile var diskReloadRepo: DwdRadarRepository? = null

    // Live camera state
    @Volatile var cameraYawDeg: Float = CameraPreset.ISO.yawDeg
    @Volatile var cameraPitchDeg: Float = CameraPreset.ISO.pitchDeg
    @Volatile var cameraDistanceKm: Float = CameraPreset.ISO.distanceKm
    @Volatile var targetEastKm: Float = 0f
    @Volatile var targetNorthKm: Float = 0f

    // Smooth camera preset animation targets
    @Volatile private var animatingPreset: Boolean = false
    @Volatile private var goalYawDeg: Float = CameraPreset.ISO.yawDeg
    @Volatile private var goalPitchDeg: Float = CameraPreset.ISO.pitchDeg
    @Volatile private var goalDistKm: Float = CameraPreset.ISO.distanceKm

    // Render parameters controlled from HUD
    @Volatile var dbzFloor: Float = 15f
    @Volatile var verticalExaggeration: Float = 5.0f
    @Volatile var showVelocityOverlay: Boolean = false
    @Volatile var cloudRenderStyle: CloudRenderStyle = CloudRenderStyle.CFD_CLOUDS
    @Volatile var satelliteBrightness: Float = 0.75f

    // Hardware-timed 60-120 FPS playback clock (eliminates 30 Hz ViewModel -> Compose recomposition storm!)
    @Volatile var isPlaying: Boolean = true
    @Volatile var playbackSpeed: Float = 1.0f
    @Volatile var continuousFramePosition: Float = 12f
    private var lastDrawRealtimeMs: Long = 0L
    private var dwellRemainingSec: Float = 0f

    // Pending scene updates marshaled safely onto the GL thread (cleared immediately after upload!)
    private val pendingTerrain = AtomicReference<TerrainGrid?>(null)
    private val pendingFrames = AtomicReference<List<VoxelFrame>?>(null)
    private val pendingSatellite = AtomicReference<Bitmap?>(null)

    // Lightweight recreate state: NO 26.7 MB VoxelFrame list kept on heap! Only File paths!
    private var lastTerrain: TerrainGrid? = null
    private var lastBackingFiles: List<File>? = null

    // Single reusable 2.05 MB direct scratch buffer for glTexImage3D (eliminates 26.7 MB/run native DirectByteBuffer leak!)
    private var voxelUploadScratchBuf: ByteBuffer? = null

    // Compiled GL programs
    private var terrainProgram = 0
    private var lineProgram = 0
    private var volumeProgram = 0

    // Geometry buffers
    private var terrainVertexBuf: FloatBuffer? = null
    private var terrainIndexBuf: ShortBuffer? = null
    private var terrainIndexCount = 0
    private var terrainSpanKm = 240f

    private var gridVertexBuf: FloatBuffer? = null
    private var gridVertexCount = 0
    private var overlayLineBuf: FloatBuffer? = null
    private var overlayLineCount = 0

    private var cubeVertexBuf: FloatBuffer? = null
    private var cubeIndexBuf: ShortBuffer? = null

    // GPU Textures
    private var volumeTextures = IntArray(0)
    @Volatile var uploadedFrameCount = 0
        private set
    private var volumeSpanKm = 240f
    private var volumeMaxAltKm = 16f

    private var cloudNoiseTexId = 0
    private var satTextureId = 0
    private var hasSatelliteTex = false

    // Matrices
    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private val eyePos = FloatArray(3)

    private var startTimeMs = SystemClock.elapsedRealtime()

    fun submitTerrain(terrain: TerrainGrid) {
        lastTerrain = terrain
        pendingTerrain.set(terrain)
    }

    /**
     * Queues [frames] for upload on the next GL frame. Once uploaded, [pendingFrames] is nulled
     * so all 13 x 2.05 MB = 26.7 MB ByteArrays become immediately eligible for garbage collection!
     */
    fun submitVoxelFrames(frames: List<VoxelFrame>) {
        lastBackingFiles = frames.mapNotNull { it.backingFile }
        pendingFrames.set(frames)
    }

    fun submitSatelliteMosaic(bitmap: Bitmap) {
        pendingSatellite.getAndSet(bitmap)?.let { old ->
            if (old !== bitmap && !old.isRecycled) old.recycle()
        }
    }

    fun animateToPreset(preset: CameraPreset) {
        // Choose shortest angular path around 360 deg
        var delta = (preset.yawDeg - cameraYawDeg) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        goalYawDeg = cameraYawDeg + delta
        goalPitchDeg = preset.pitchDeg
        goalDistKm = preset.distanceKm
        targetEastKm = 0f
        targetNorthKm = 0f
        animatingPreset = true
    }

    fun cancelPresetAnimation() {
        animatingPreset = false
    }

    fun orbitByDp(dxDp: Float, dyDp: Float) {
        animatingPreset = false
        cameraYawDeg = (cameraYawDeg - dxDp * 0.42f) % 360f
        cameraPitchDeg = (cameraPitchDeg + dyDp * 0.32f).coerceIn(8f, 85f)
    }

    fun setImmediateDistance(distKm: Float) {
        animatingPreset = false
        cameraDistanceKm = distKm
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.015f, 0.032f, 0.062f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)

        terrainProgram = GlShaderUtils.createProgram(TERRAIN_VS, TERRAIN_FS)
        lineProgram = GlShaderUtils.createProgram(LINE_VS, LINE_FS)
        volumeProgram = GlShaderUtils.createProgram(VOLUME_VS, VOLUME_FS)

        buildUnitCube()
        uploadCloudNoiseTexture()
        startTimeMs = SystemClock.elapsedRealtime()
        lastDrawRealtimeMs = startTimeMs

        volumeTextures = IntArray(0)
        uploadedFrameCount = 0
        satTextureId = 0
        hasSatelliteTex = false

        lastTerrain?.let { pendingTerrain.compareAndSet(null, it) }
        // Reload from disk cache ONLY if surface was recreated and no fresh pendingFrames are waiting
        if (pendingFrames.get() == null) {
            val files = lastBackingFiles
            val repo = diskReloadRepo
            if (!files.isNullOrEmpty() && repo != null) {
                val reloaded = files.mapNotNull { repo.readBakedVoxelFrame(it) }
                if (reloaded.isNotEmpty()) {
                    pendingFrames.compareAndSet(null, reloaded)
                }
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        val aspect = width.toFloat() / height.coerceAtLeast(1).toFloat()
        Matrix.perspectiveM(projMatrix, 0, 44f, aspect, 4f, 1400f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val nowMs = SystemClock.elapsedRealtime()
        val dtSec = ((nowMs - lastDrawRealtimeMs).coerceIn(1L, 100L)) / 1000f
        lastDrawRealtimeMs = nowMs

        pendingTerrain.getAndSet(null)?.let { buildTerrainAndVectors(it) }
        pendingFrames.getAndSet(null)?.let { uploadVoxelTextures(it) }
        pendingSatellite.getAndSet(null)?.let { uploadSatelliteTexture(it) }

        advancePlaybackAndCamera(dtSec)

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        updateCameraMatrices()
        val elapsedSec = ((nowMs - startTimeMs) % 1_000_000L) / 1000f

        val (idxA, idxB, blend) = currentFrameIndices()

        drawTerrain(idxA, idxB, blend)
        drawVectorLines(elapsedSec)
        drawVolumetricWeather(idxA, idxB, blend, elapsedSec)
    }

    private fun advancePlaybackAndCamera(dtSec: Float) {
        // 1) Smooth exponential glide for camera preset buttons
        if (animatingPreset) {
            val alpha = (1f - exp(-dtSec * 10f)).coerceIn(0f, 1f)
            cameraYawDeg += (goalYawDeg - cameraYawDeg) * alpha
            cameraPitchDeg += (goalPitchDeg - cameraPitchDeg) * alpha
            cameraDistanceKm += (goalDistKm - cameraDistanceKm) * alpha
            if (abs(goalYawDeg - cameraYawDeg) < 0.15f &&
                abs(goalPitchDeg - cameraPitchDeg) < 0.15f &&
                abs(goalDistKm - cameraDistanceKm) < 0.4f
            ) {
                cameraYawDeg = goalYawDeg % 360f
                cameraPitchDeg = goalPitchDeg
                cameraDistanceKm = goalDistKm
                animatingPreset = false
            }
        }

        // 2) Hardware-smooth 60-120 FPS Doppler loop advance right on the GL thread
        val count = uploadedFrameCount
        if (isPlaying && count > 1) {
            val maxPos = (count - 1).toFloat()
            if (dwellRemainingSec > 0f) {
                dwellRemainingSec -= dtSec
                if (dwellRemainingSec <= 0f) {
                    dwellRemainingSec = 0f
                    continuousFramePosition = 0f
                }
            } else {
                // 1x speed traverses 12 five-minute intervals (60 min) in 10 seconds (1.2 frames/sec)
                val next = continuousFramePosition + dtSec * 1.2f * playbackSpeed
                if (next >= maxPos) {
                    continuousFramePosition = maxPos
                    dwellRemainingSec = 0.85f
                } else {
                    continuousFramePosition = next
                }
            }
        }
    }

    private fun currentFrameIndices(): Triple<Int, Int, Float> {
        if (uploadedFrameCount <= 0) return Triple(0, 0, 0f)
        val maxIdx = (uploadedFrameCount - 1).coerceAtLeast(0)
        val clampedPos = continuousFramePosition.coerceIn(0f, maxIdx.toFloat())
        val idxA = floor(clampedPos).toInt().coerceIn(0, maxIdx)
        val idxB = minOf(idxA + 1, maxIdx)
        val blend = (clampedPos - idxA).coerceIn(0f, 1f)
        return Triple(idxA, idxB, blend)
    }

    private fun updateCameraMatrices() {
        val yawRad = Math.toRadians(cameraYawDeg.toDouble())
        val pitchRad = Math.toRadians(cameraPitchDeg.coerceIn(7f, 85f).toDouble())
        val dist = cameraDistanceKm.coerceIn(75f, 520f).toDouble()

        val targetX = targetEastKm
        val targetY = 14f * (verticalExaggeration / 5f)
        val targetZ = -targetNorthKm

        val horiz = dist * cos(pitchRad)
        val ex = (targetX + horiz * sin(yawRad)).toFloat()
        val ey = (targetY + dist * sin(pitchRad)).toFloat()
        val ez = (targetZ + horiz * cos(yawRad)).toFloat()

        eyePos[0] = ex
        eyePos[1] = ey
        eyePos[2] = ez

        Matrix.setLookAtM(
            viewMatrix, 0,
            ex, ey, ez,
            targetX, targetY, targetZ,
            0f, 1f, 0f
        )
        Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)
    }

    /**
     * Adaptive topographic vertical scale:
     * - Berlin / Brandenburg (~0.25 km relief) -> 16x relief boost so glacial valleys & hills pop.
     * - Zurich / Swiss Alps (~3.2 km relief) -> ~2.1x relief boost so 3,500 m Alpine peaks look dramatic
     *   (~6.8 world units high) without poking into upper-troposphere clouds!
     */
    private fun terrainWorldY(elevMeters: Float, minElevM: Float, maxElevM: Float): Float {
        val reliefSpanKm = ((maxElevM - minElevM) / 1000f).coerceAtLeast(0.25f)
        val adaptiveScale = (6.4f / reliefSpanKm).coerceIn(2.0f, 16f)
        val relKm = ((elevMeters - minElevM).coerceAtLeast(0f)) / 1000f
        return relKm * adaptiveScale
    }

    private fun uploadCloudNoiseTexture() {
        if (cloudNoiseTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(cloudNoiseTexId), 0)
        }
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        cloudNoiseTexId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, cloudNoiseTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_REPEAT)

        // Generate locally and let GC reclaim the 512 KB byte array immediately after GPU upload
        val noiseBytes = CloudNoise3D.generateTileableRg8()
        val scratch = ensureScratchBuffer(noiseBytes.size)
        scratch.clear()
        scratch.put(noiseBytes)
        scratch.flip()

        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RG8,
            CloudNoise3D.SIZE,
            CloudNoise3D.SIZE,
            CloudNoise3D.SIZE,
            0,
            GLES30.GL_RG,
            GLES30.GL_UNSIGNED_BYTE,
            scratch
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
    }

    private fun ensureScratchBuffer(minCapacityBytes: Int): ByteBuffer {
        val existing = voxelUploadScratchBuf
        if (existing != null && existing.capacity() >= minCapacityBytes) {
            return existing
        }
        val allocated = ByteBuffer.allocateDirect(maxOf(minCapacityBytes, 2_097_152))
            .order(ByteOrder.nativeOrder())
        voxelUploadScratchBuf = allocated
        return allocated
    }

    private fun uploadSatelliteTexture(bmp: Bitmap) {
        if (bmp.isRecycled) return
        if (satTextureId == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            satTextureId = ids[0]
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, satTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        hasSatelliteTex = true
        bmp.recycle()
    }

    private fun buildTerrainAndVectors(grid: TerrainGrid) {
        val n = grid.gridSize
        val half = grid.spanKm * 0.5f
        terrainSpanKm = grid.spanKm

        val verts = FloatArray(n * n * 4)
        for (iy in 0 until n) {
            val northKm = -half + (iy.toFloat() / (n - 1)) * grid.spanKm
            val z = -northKm
            for (ix in 0 until n) {
                val eastKm = -half + (ix.toFloat() / (n - 1)) * grid.spanKm
                val elevM = grid.elevationsMeters[iy * n + ix]
                val y = terrainWorldY(elevM, grid.minElevM, grid.maxElevM)
                val base = (iy * n + ix) * 4
                verts[base] = eastKm
                verts[base + 1] = y
                verts[base + 2] = z
                verts[base + 3] = elevM
            }
        }

        val quads = (n - 1) * (n - 1)
        val indices = ShortArray(quads * 6)
        var k = 0
        for (iy in 0 until n - 1) {
            for (ix in 0 until n - 1) {
                val i00 = (iy * n + ix).toShort()
                val i10 = (iy * n + ix + 1).toShort()
                val i01 = ((iy + 1) * n + ix).toShort()
                val i11 = ((iy + 1) * n + ix + 1).toShort()
                indices[k++] = i00
                indices[k++] = i01
                indices[k++] = i10
                indices[k++] = i10
                indices[k++] = i01
                indices[k++] = i11
            }
        }

        terrainVertexBuf = GlShaderUtils.toFloatBuffer(verts)
        terrainIndexBuf = GlShaderUtils.toShortBuffer(indices)
        terrainIndexCount = indices.size

        val gridFloats = ArrayList<Float>(28_000)
        val overlayFloats = ArrayList<Float>(22_000)

        fun addSegment(
            target: ArrayList<Float>,
            x0: Float, y0: Float, z0: Float,
            x1: Float, y1: Float, z1: Float,
            r: Float, g: Float, b: Float, a: Float
        ) {
            target.add(x0); target.add(y0); target.add(z0)
            target.add(r); target.add(g); target.add(b); target.add(a)
            target.add(x1); target.add(y1); target.add(z1)
            target.add(r); target.add(g); target.add(b); target.add(a)
        }

        fun surfaceY(eastKm: Float, northKm: Float, lift: Float = 0.28f): Float {
            return terrainWorldY(grid.sampleElevationMeters(eastKm, northKm), grid.minElevM, grid.maxElevM) + lift
        }

        // A) Retro SGI 3D Wireframe Terrain Lattice
        val step = 3
        for (iy in 0 until n step step) {
            val major = (iy % 12 == 0)
            val colG = if (major) 0.72f else 0.36f
            val colA = if (major) 0.55f else 0.26f
            for (ix in 0 until n - 1) {
                val b0 = (iy * n + ix) * 4
                val b1 = (iy * n + ix + 1) * 4
                addSegment(
                    gridFloats,
                    verts[b0], verts[b0 + 1] + 0.12f, verts[b0 + 2],
                    verts[b1], verts[b1 + 1] + 0.12f, verts[b1 + 2],
                    0.04f, colG, 0.32f, colA
                )
            }
        }
        for (ix in 0 until n step step) {
            val major = (ix % 12 == 0)
            val colG = if (major) 0.72f else 0.36f
            val colA = if (major) 0.55f else 0.26f
            for (iy in 0 until n - 1) {
                val b0 = (iy * n + ix) * 4
                val b1 = ((iy + 1) * n + ix) * 4
                addSegment(
                    gridFloats,
                    verts[b0], verts[b0 + 1] + 0.12f, verts[b0 + 2],
                    verts[b1], verts[b1 + 1] + 0.12f, verts[b1 + 2],
                    0.04f, colG, 0.32f, colA
                )
            }
        }

        // B) Tactical Doppler Range Rings around Selected Location (30, 60, 90, 120 km)
        for (radiusKm in listOf(30f, 60f, 90f, 120f)) {
            val segs = 72
            val isOuter = radiusKm == 120f
            for (s in 0 until segs) {
                if (!isOuter && s % 2 == 1) continue
                val a0 = (s.toFloat() / segs) * 2f * PI.toFloat()
                val a1 = ((s + 1).toFloat() / segs) * 2f * PI.toFloat()
                val e0 = cos(a0) * radiusKm
                val n0 = sin(a0) * radiusKm
                val e1 = cos(a1) * radiusKm
                val n1 = sin(a1) * radiusKm
                addSegment(
                    overlayFloats,
                    e0, surfaceY(e0, n0, 0.34f), -n0,
                    e1, surfaceY(e1, n1, 0.34f), -n1,
                    0.12f, 0.90f, 0.65f, if (isOuter) 0.58f else 0.34f
                )
            }
        }

        // C) Regional Waterways, Lakes & Rings (automatically clips to active 240x240 km BER or ZRH box!)
        for (poly in RegionalVectorAtlas.polylines) {
            val (r, g, b, a) = when (poly.kind) {
                VectorLayerKind.WATERWAY -> floatArrayOf(0.05f, 0.88f, 1.0f, 0.78f)
                VectorLayerKind.LAKE -> floatArrayOf(0.15f, 0.92f, 1.0f, 0.84f)
                VectorLayerKind.TRANSIT_RING -> floatArrayOf(1.0f, 0.78f, 0.10f, 0.88f)
                VectorLayerKind.HIGHWAY_RING -> floatArrayOf(1.0f, 0.54f, 0.08f, 0.68f)
                VectorLayerKind.BORDER -> floatArrayOf(0.4f, 0.8f, 0.6f, 0.5f)
            }
            val pts = poly.points.map { it.toLocalKm(grid.center) }
            val count = if (poly.closed) pts.size else pts.size - 1
            for (i in 0 until count) {
                val (e0, n0) = pts[i]
                val (e1, n1) = pts[(i + 1) % pts.size]
                if (minOf(abs(e0), abs(e1)) > half * 1.25f || minOf(abs(n0), abs(n1)) > half * 1.25f) continue
                val subSteps = (hypot(e1 - e0, n1 - n0) / 3.5f).toInt().coerceIn(1, 16)
                for (sub in 0 until subSteps) {
                    val t0 = sub.toFloat() / subSteps
                    val t1 = (sub + 1).toFloat() / subSteps
                    val se0 = e0 + (e1 - e0) * t0
                    val sn0 = n0 + (n1 - n0) * t0
                    val se1 = e0 + (e1 - e0) * t1
                    val sn1 = n0 + (n1 - n0) * t1
                    if (abs(se0) <= half && abs(sn0) <= half && abs(se1) <= half && abs(sn1) <= half) {
                        addSegment(
                            overlayFloats,
                            se0, surfaceY(se0, sn0, 0.44f), -sn0,
                            se1, surfaceY(se1, sn1, 0.44f), -sn1,
                            r, g, b, a
                        )
                    }
                }
            }
        }

        // D) Radar Station 3D Pylons within active sector (PRO/UMD/DRS or ALB/FBG/MEM/TUR)
        for (site in RadarSite.entries) {
            val (se, sn) = site.location.toLocalKm(grid.center)
            if (abs(se) <= half * 1.35f && abs(sn) <= half * 1.35f) {
                val baseY = if (abs(se) <= half && abs(sn) <= half) surfaceY(se, sn, 0.2f) else 0.4f
                val topY = baseY + 11f
                addSegment(overlayFloats, se, baseY, -sn, se, topY, -sn, 1.0f, 0.28f, 0.78f, 0.95f)
                val d = 3.2f
                addSegment(overlayFloats, se - d, topY - d, -sn, se, topY + d * 0.7f, -sn, 1.0f, 0.45f, 0.88f, 1.0f)
                addSegment(overlayFloats, se + d, topY - d, -sn, se, topY + d * 0.7f, -sn, 1.0f, 0.45f, 0.88f, 1.0f)
                addSegment(overlayFloats, se - d, topY - d, -sn, se + d, topY - d, -sn, 1.0f, 0.45f, 0.88f, 1.0f)
            }
        }

        // E) Selected Position Crosshair + Plumb Line
        val cy = surfaceY(0f, 0f, 0.55f)
        val ch = 5.5f
        addSegment(overlayFloats, -ch, cy, 0f, ch, cy, 0f, 1.0f, 0.22f, 0.22f, 1.0f)
        addSegment(overlayFloats, 0f, cy, -ch, 0f, cy, ch, 1.0f, 0.22f, 0.22f, 1.0f)
        addSegment(overlayFloats, 0f, cy, 0f, 0f, 82f, 0f, 1.0f, 0.25f, 0.25f, 0.48f)

        // F) Outer 240x240 km Bounding Frame
        val corners = arrayOf(-half to -half, half to -half, half to half, -half to half)
        for (i in 0 until 4) {
            val (e0, n0) = corners[i]
            val (e1, n1) = corners[(i + 1) % 4]
            addSegment(overlayFloats, e0, 0.2f, -n0, e1, 0.2f, -n1, 0.12f, 0.90f, 0.56f, 0.75f)
            addSegment(overlayFloats, e0, 0.2f, -n0, e0, 80f, -n0, 0.12f, 0.75f, 0.50f, 0.30f)
        }

        val gArr = FloatArray(gridFloats.size) { gridFloats[it] }
        gridVertexBuf = GlShaderUtils.toFloatBuffer(gArr)
        gridVertexCount = gArr.size / 7

        val oArr = FloatArray(overlayFloats.size) { overlayFloats[it] }
        overlayLineBuf = GlShaderUtils.toFloatBuffer(oArr)
        overlayLineCount = oArr.size / 7
    }

    /**
     * Reuses a SINGLE 2.05 MB direct ByteBuffer across all 13 3D textures — zero off-heap
     * DirectByteBuffer accumulation across consecutive live/demo switches!
     */
    private fun uploadVoxelTextures(frames: List<VoxelFrame>) {
        if (volumeTextures.isNotEmpty()) {
            GLES30.glDeleteTextures(volumeTextures.size, volumeTextures, 0)
        }
        if (frames.isEmpty()) {
            volumeTextures = IntArray(0)
            uploadedFrameCount = 0
            return
        }

        val texIds = IntArray(frames.size)
        GLES30.glGenTextures(frames.size, texIds, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        val maxBytes = frames.maxOf { it.rgBytes.size }
        val scratch = ensureScratchBuffer(maxBytes)

        for ((idx, frame) in frames.withIndex()) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texIds[idx])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

            scratch.clear()
            scratch.put(frame.rgBytes)
            scratch.flip()

            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                GLES30.GL_RG8,
                frame.nx,
                frame.ny,
                frame.nz,
                0,
                GLES30.GL_RG,
                GLES30.GL_UNSIGNED_BYTE,
                scratch
            )
            volumeSpanKm = frame.spanKm
            volumeMaxAltKm = frame.maxAltKm
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        volumeTextures = texIds
        uploadedFrameCount = frames.size
        dwellRemainingSec = 0f
    }

    private fun drawTerrain(idxA: Int, idxB: Int, blend: Float) {
        val vBuf = terrainVertexBuf ?: return
        val iBuf = terrainIndexBuf ?: return
        if (terrainIndexCount == 0) return

        val halfSpan = volumeSpanKm * 0.5f
        val boxMinY = 0.85f
        val boxMaxY = boxMinY + volumeMaxAltKm * verticalExaggeration

        GLES30.glUseProgram(terrainProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(terrainProgram, "uMVP"), 1, false, vpMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(terrainProgram, "uHalfSpanKm"), terrainSpanKm * 0.5f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(terrainProgram, "uSatBrightness"), satelliteBrightness)
        GLES30.glUniform1i(
            GLES30.glGetUniformLocation(terrainProgram, "uHasSatTex"),
            if (hasSatelliteTex && satTextureId != 0) 1 else 0
        )

        val hasVols = uploadedFrameCount > 0 && volumeTextures.isNotEmpty()
        GLES30.glUniform1i(GLES30.glGetUniformLocation(terrainProgram, "uHasVolumes"), if (hasVols) 1 else 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(terrainProgram, "uBoxMin"), -halfSpan, boxMinY, -halfSpan)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(terrainProgram, "uBoxMax"), halfSpan, boxMaxY, halfSpan)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(terrainProgram, "uDbzFloor"), dbzFloor)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(terrainProgram, "uFrameBlend"), blend)

        if (hasVols) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, volumeTextures[idxA])
            GLES30.glUniform1i(GLES30.glGetUniformLocation(terrainProgram, "uVolumeA"), 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, volumeTextures[idxB])
            GLES30.glUniform1i(GLES30.glGetUniformLocation(terrainProgram, "uVolumeB"), 1)
        }

        if (hasSatelliteTex && satTextureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, satTextureId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(terrainProgram, "uSatTex"), 3)
        }

        vBuf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 16, vBuf)

        vBuf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 1, GLES30.GL_FLOAT, false, 16, vBuf)

        iBuf.position(0)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, terrainIndexCount, GLES30.GL_UNSIGNED_SHORT, iBuf)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun drawVectorLines(elapsedSec: Float) {
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(lineProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(lineProgram, "uMVP"), 1, false, vpMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(lineProgram, "uTime"), elapsedSec)
        val uAlphaScale = GLES30.glGetUniformLocation(lineProgram, "uAlphaScale")

        val gridBuf = gridVertexBuf
        val satActive = hasSatelliteTex && satelliteBrightness > 0.05f
        val gridAlpha = if (satActive) (1f - (satelliteBrightness * 0.82f)).coerceIn(0.12f, 1f) else 1f
        if (gridBuf != null && gridVertexCount > 0) {
            GLES30.glLineWidth(1.5f)
            GLES30.glUniform1f(uAlphaScale, gridAlpha)
            drawLineBatch(gridBuf, gridVertexCount)
        }

        val overBuf = overlayLineBuf
        if (overBuf != null && overlayLineCount > 0) {
            GLES30.glLineWidth(2.0f)
            GLES30.glUniform1f(uAlphaScale, 1.0f)
            drawLineBatch(overBuf, overlayLineCount)
        }

        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawLineBatch(vBuf: FloatBuffer, count: Int) {
        vBuf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 28, vBuf)

        vBuf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, 28, vBuf)

        GLES30.glDrawArrays(GLES30.GL_LINES, 0, count)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun drawVolumetricWeather(idxA: Int, idxB: Int, blend: Float, elapsedSec: Float) {
        if (uploadedFrameCount == 0 || volumeTextures.isEmpty()) return
        val cVerts = cubeVertexBuf ?: return
        val cIdx = cubeIndexBuf ?: return

        val halfSpan = volumeSpanKm * 0.5f
        val boxMinY = 0.85f
        val boxMaxY = boxMinY + volumeMaxAltKm * verticalExaggeration

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glCullFace(GLES30.GL_FRONT)

        GLES30.glUseProgram(volumeProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(volumeProgram, "uMVP"), 1, false, vpMatrix, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(volumeProgram, "uEyePos"), eyePos[0], eyePos[1], eyePos[2])
        GLES30.glUniform3f(GLES30.glGetUniformLocation(volumeProgram, "uBoxMin"), -halfSpan, boxMinY, -halfSpan)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(volumeProgram, "uBoxMax"), halfSpan, boxMaxY, halfSpan)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(volumeProgram, "uDbzFloor"), dbzFloor)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(volumeProgram, "uFrameBlend"), blend)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(volumeProgram, "uShowVelocity"), if (showVelocityOverlay) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(volumeProgram, "uRenderStyle"), cloudRenderStyle.shaderId)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(volumeProgram, "uTime"), elapsedSec)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, volumeTextures[idxA])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(volumeProgram, "uVolumeA"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, volumeTextures[idxB])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(volumeProgram, "uVolumeB"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, cloudNoiseTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(volumeProgram, "uCloudNoise"), 2)

        cVerts.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 12, cVerts)

        cIdx.position(0)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, 36, GLES30.GL_UNSIGNED_SHORT, cIdx)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glCullFace(GLES30.GL_BACK)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun buildUnitCube() {
        val v = floatArrayOf(
            -1f, -1f, -1f,  1f, -1f, -1f,  1f,  1f, -1f, -1f,  1f, -1f,
            -1f, -1f,  1f,  1f, -1f,  1f,  1f,  1f,  1f, -1f,  1f,  1f
        )
        val idx = shortArrayOf(
            0, 1, 2, 0, 2, 3,
            4, 6, 5, 4, 7, 6,
            0, 3, 7, 0, 7, 4,
            1, 5, 6, 1, 6, 2,
            3, 2, 6, 3, 6, 7,
            0, 4, 5, 0, 5, 1
        )
        cubeVertexBuf = GlShaderUtils.toFloatBuffer(v)
        cubeIndexBuf = GlShaderUtils.toShortBuffer(idx)
    }

    companion object {
        private const val TERRAIN_VS = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in float aElevM;
            uniform mat4 uMVP;
            uniform float uHalfSpanKm;
            out float vElevM;
            out vec3 vWorldPos;
            out vec2 vSatUv;
            void main() {
                vElevM = aElevM;
                vWorldPos = aPos;
                float span = max(uHalfSpanKm * 2.0, 1.0);
                vSatUv = vec2((aPos.x + uHalfSpanKm) / span, (-aPos.z + uHalfSpanKm) / span);
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val TERRAIN_FS = """#version 300 es
            precision highp float;
            precision highp sampler3D;

            in float vElevM;
            in vec3 vWorldPos;
            in vec2 vSatUv;

            uniform float uHalfSpanKm;
            uniform float uSatBrightness;
            uniform int uHasSatTex;
            uniform sampler2D uSatTex;

            uniform int uHasVolumes;
            uniform vec3 uBoxMin;
            uniform vec3 uBoxMax;
            uniform float uDbzFloor;
            uniform float uFrameBlend;
            uniform sampler3D uVolumeA;
            uniform sampler3D uVolumeB;

            out vec4 fragColor;

            float sampleStormDbz(vec3 p, vec3 boxSize) {
                vec3 uvw = vec3(
                    (p.x - uBoxMin.x) / boxSize.x,
                    (-p.z - uBoxMin.z) / boxSize.z,
                    (p.y - uBoxMin.y) / boxSize.y
                );
                if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) {
                    return -32.0;
                }
                float rA = texture(uVolumeA, uvw).r;
                float rB = texture(uVolumeB, uvw).r;
                float r = mix(rA, rB, uFrameBlend);
                return (r < 0.004) ? -32.0 : (-5.0 + ((r * 255.0 - 1.0) / 254.0) * 75.0);
            }

            void main() {
                // Adaptive contour interval (25 m in Brandenburg, 100 m in high Alps)
                float interval = (vElevM > 700.0) ? 100.0 : 25.0;
                float contourCoord = vElevM / interval;
                float distToContour = abs(fract(contourCoord - 0.5) - 0.5);
                float fw = max(fwidth(contourCoord), 0.002);
                float contourLine = 1.0 - smoothstep(0.0, fw * 1.45, distToContour);

                float elevNorm = clamp((vElevM - 20.0) / 1400.0, 0.0, 1.0);
                vec3 sgiBase = mix(vec3(0.015, 0.052, 0.048), vec3(0.055, 0.185, 0.140), elevNorm);
                vec3 contourCol = vec3(0.06, 0.85, 0.50);

                vec3 col;
                if (uHasSatTex == 1 && uSatBrightness > 0.005) {
                    vec3 satRaw = texture(uSatTex, clamp(vSatUv, 0.0, 1.0)).rgb;
                    vec3 satLit = pow(satRaw, vec3(1.06)) * uSatBrightness;
                    float sgiMix = clamp(1.0 - uSatBrightness * 1.25, 0.0, 1.0);
                    float contourWeight = mix(0.08, 0.55, sgiMix);
                    col = mix(satLit, sgiBase, sgiMix * 0.7) + contourCol * (contourLine * contourWeight);
                } else {
                    col = mix(sgiBase, contourCol, contourLine * 0.58);
                }

                float cloudShadow = 1.0;
                if (uHasVolumes == 1) {
                    vec3 lightDir = normalize(vec3(-0.48, 0.74, 0.46));
                    vec3 boxSize = max(uBoxMax - uBoxMin, vec3(1.0));
                    vec3 startP = vec3(vWorldPos.x, uBoxMin.y + 1.5, vWorldPos.z);
                    float shadowOptical = 0.0;
                    for (int s = 1; s <= 4; s++) {
                        vec3 sp = startP + lightDir * (float(s) * 11.0);
                        float dbz = sampleStormDbz(sp, boxSize);
                        if (dbz >= uDbzFloor) {
                            shadowOptical += clamp((dbz - uDbzFloor) / 38.0, 0.0, 1.0) * 0.34;
                        }
                    }
                    cloudShadow = mix(0.24, 1.0, exp(-shadowOptical));
                }

                float edgeLim = uHalfSpanKm * 0.84;
                float edgeFade = 1.0 - smoothstep(edgeLim, uHalfSpanKm * 1.03, max(abs(vWorldPos.x), abs(vWorldPos.z)));
                fragColor = vec4(col * cloudShadow * (0.42 + 0.58 * edgeFade), 1.0);
            }
        """

        private const val LINE_VS = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec4 aColor;
            uniform mat4 uMVP;
            uniform float uAlphaScale;
            out vec4 vColor;
            void main() {
                vColor = vec4(aColor.rgb, aColor.a * uAlphaScale);
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """

        private const val LINE_FS = """#version 300 es
            precision mediump float;
            in vec4 vColor;
            uniform float uTime;
            out vec4 fragColor;
            void main() {
                fragColor = vColor;
            }
        """

        private const val VOLUME_VS = """#version 300 es
            layout(location = 0) in vec3 aUnitPos;
            uniform mat4 uMVP;
            uniform vec3 uBoxMin;
            uniform vec3 uBoxMax;
            out vec3 vWorldPos;
            void main() {
                vec3 worldPos = mix(uBoxMin, uBoxMax, aUnitPos * 0.5 + 0.5);
                vWorldPos = worldPos;
                gl_Position = uMVP * vec4(worldPos, 1.0);
            }
        """

        private const val VOLUME_FS = """#version 300 es
            precision highp float;
            precision highp sampler3D;

            in vec3 vWorldPos;
            uniform vec3 uEyePos;
            uniform vec3 uBoxMin;
            uniform vec3 uBoxMax;
            uniform float uDbzFloor;
            uniform float uFrameBlend;
            uniform int uShowVelocity;
            uniform int uRenderStyle;
            uniform float uTime;
            uniform sampler3D uVolumeA;
            uniform sampler3D uVolumeB;
            uniform sampler3D uCloudNoise;

            out vec4 fragColor;

            vec2 intersectBox(vec3 orig, vec3 dir, vec3 bmin, vec3 bmax) {
                vec3 invDir = 1.0 / dir;
                vec3 t0 = (bmin - orig) * invDir;
                vec3 t1 = (bmax - orig) * invDir;
                vec3 tsmaller = min(t0, t1);
                vec3 tbigger = max(t0, t1);
                float tNear = max(max(tsmaller.x, tsmaller.y), tsmaller.z);
                float tFar = min(min(tbigger.x, tbigger.y), tbigger.z);
                return vec2(tNear, tFar);
            }

            vec3 worldToUvw(vec3 p, vec3 boxSize) {
                return vec3(
                    (p.x - uBoxMin.x) / boxSize.x,
                    (-p.z - uBoxMin.z) / boxSize.z,
                    (p.y - uBoxMin.y) / boxSize.y
                );
            }

            vec2 sampleRawRadar(vec3 uvw) {
                vec2 rgA = texture(uVolumeA, uvw).rg;
                vec2 rgB = texture(uVolumeB, uvw).rg;
                vec2 rg = mix(rgA, rgB, uFrameBlend);
                float dbz = (rg.r < 0.004) ? -32.0 : (-5.0 + ((rg.r * 255.0 - 1.0) / 254.0) * 75.0);
                float vel = ((rg.g * 255.0 - 128.0) / 127.0) * 45.0;
                return vec2(dbz, vel);
            }

            float sampleCauliflowerNoise(vec3 worldPos) {
                vec3 metricPos = vec3(worldPos.x, worldPos.y * 0.28, worldPos.z);
                vec2 nLo = texture(uCloudNoise, metricPos * 0.045).rg;
                vec2 nHi = texture(uCloudNoise, metricPos * 0.125 + vec3(0.37, 0.19, 0.53)).rg;
                vec2 nMicro = texture(uCloudNoise, metricPos * 0.27 + vec3(0.11, 0.63, 0.29)).rg;
                return clamp(nLo.r * 0.46 + nLo.g * 0.26 + nHi.r * 0.18 + nMicro.g * 0.10, 0.0, 1.0);
            }

            float evalCloudDensity(float dbz, vec3 worldPos) {
                if (dbz < uDbzFloor - 2.0) return 0.0;
                float shell = smoothstep(uDbzFloor - 1.5, uDbzFloor + 12.5, dbz);
                float fbm = sampleCauliflowerNoise(worldPos);
                float coreSolid = smoothstep(36.0, 52.0, dbz);
                float erosion = (1.0 - fbm) * mix(0.62, 0.16, coreSolid);
                return clamp((shell - erosion) * 2.35, 0.0, 1.0);
            }

            vec3 evalCloudNormal(float centerDbz, vec3 pos, vec3 boxSize) {
                float e = 1.35;
                float dx = evalCloudDensity(sampleRawRadar(worldToUvw(pos + vec3(e, 0.0, 0.0), boxSize)).x, pos + vec3(e, 0.0, 0.0)) -
                           evalCloudDensity(sampleRawRadar(worldToUvw(pos - vec3(e, 0.0, 0.0), boxSize)).x, pos - vec3(e, 0.0, 0.0));
                float dy = evalCloudDensity(sampleRawRadar(worldToUvw(pos + vec3(0.0, e, 0.0), boxSize)).x, pos + vec3(0.0, e, 0.0)) -
                           evalCloudDensity(sampleRawRadar(worldToUvw(pos - vec3(0.0, e, 0.0), boxSize)).x, pos - vec3(0.0, e, 0.0));
                float dz = evalCloudDensity(sampleRawRadar(worldToUvw(pos + vec3(0.0, 0.0, e), boxSize)).x, pos + vec3(0.0, 0.0, e)) -
                           evalCloudDensity(sampleRawRadar(worldToUvw(pos - vec3(0.0, 0.0, e), boxSize)).x, pos - vec3(0.0, 0.0, e));
                vec3 g = vec3(dx, dy, dz);
                float len = length(g);
                return (len > 0.001) ? (-g / len) : vec3(0.0, 1.0, 0.0);
            }

            vec3 transferCloudAlbedo(float dbz) {
                vec3 cStormNavy  = vec3(0.22, 0.44, 0.80);
                vec3 cCloudBlue  = vec3(0.56, 0.74, 0.94);
                vec3 cGoldAmber  = vec3(1.00, 0.72, 0.08);
                vec3 cFieryOrg   = vec3(1.00, 0.26, 0.02);
                vec3 cEvilRed    = vec3(0.95, 0.03, 0.09);
                vec3 cEvilViolet = vec3(0.98, 0.14, 0.74);

                if (dbz < 20.0) return mix(cStormNavy, cCloudBlue, clamp((dbz - 10.0) / 10.0, 0.0, 1.0));
                if (dbz < 28.0) return mix(cCloudBlue, cGoldAmber, (dbz - 20.0) / 8.0);
                if (dbz < 39.0) return mix(cGoldAmber, cFieryOrg, (dbz - 28.0) / 11.0);
                if (dbz < 49.0) return mix(cFieryOrg, cEvilRed, (dbz - 39.0) / 10.0);
                return mix(cEvilRed, cEvilViolet, clamp((dbz - 49.0) / 11.0, 0.0, 1.0));
            }

            vec3 transferVelocityAlbedo(float velMps, vec3 baseAlbedo) {
                float absV = abs(velMps);
                float weight = smoothstep(4.0, 17.0, absV);
                vec3 inbound = mix(vec3(0.15, 0.92, 1.0), vec3(0.16, 0.38, 1.0), clamp((-velMps - 10.0) / 28.0, 0.0, 1.0));
                vec3 outbound = mix(vec3(1.0, 0.42, 0.12), vec3(1.0, 0.08, 0.56), clamp((velMps - 10.0) / 28.0, 0.0, 1.0));
                return mix(baseAlbedo * 0.72, (velMps < 0.0) ? inbound : outbound, weight * 0.92);
            }

            vec4 renderCfdClouds(vec3 rayDir, float tStart, float tEnd, vec3 boxSize, vec3 lightDir, float jitter) {
                const int STEPS = 104;
                float dt = (tEnd - tStart) / float(STEPS);
                float t = tStart + jitter * dt;

                float cosTheta = dot(rayDir, lightDir);
                float phase = 0.82 + 0.34 * pow(clamp(cosTheta * 0.5 + 0.5, 0.0, 1.0), 3.0);

                vec3 accumCol = vec3(0.0);
                float accumAlpha = 0.0;
                float outerDeckAlpha = 0.0;

                for (int i = 0; i < STEPS; i++) {
                    if (t >= tEnd || accumAlpha >= 0.985) break;
                    vec3 pos = uEyePos + rayDir * t;
                    vec3 uvw = worldToUvw(pos, boxSize);
                    vec2 dv = sampleRawRadar(uvw);
                    float dbz = dv.x;

                    if (dbz >= uDbzFloor - 2.0) {
                        float cloudDens = evalCloudDensity(dbz, pos);
                        if (cloudDens > 0.01) {
                            float isEvilCore = smoothstep(36.0, 52.0, dbz);
                            float outerBudget = mix(1.0 - smoothstep(0.46, 0.68, outerDeckAlpha), 1.0, isEvilCore);
                            float sigma = mix(0.20, 0.68, isEvilCore) * cloudDens * outerBudget;
                            float stepAlpha = 1.0 - exp(-sigma * dt);

                            if (stepAlpha > 0.002) {
                                float tauSun = 0.0;
                                for (int s = 1; s <= 4; s++) {
                                    vec3 sp = pos + lightDir * (float(s) * 4.2);
                                    vec3 sUvw = worldToUvw(sp, boxSize);
                                    if (all(greaterThanEqual(sUvw, vec3(0.0))) && all(lessThanEqual(sUvw, vec3(1.0)))) {
                                        float sDbz = sampleRawRadar(sUvw).x;
                                        tauSun += evalCloudDensity(sDbz, sp) * 0.78;
                                    }
                                }

                                vec3 N = evalCloudNormal(dbz, pos, boxSize);
                                float surfDiffuse = clamp(dot(N, lightDir) * 0.62 + 0.38, 0.0, 1.0);

                                float directSun = exp(-tauSun * 2.15) * pow(surfDiffuse, 1.25);
                                float multiScatter = 0.18 * exp(-tauSun * 0.45);
                                float powder = 1.0 - 0.52 * exp(-cloudDens * 4.2);
                                float sunIllum = (directSun + multiScatter) * powder * phase;

                                vec3 ambientSky = mix(vec3(0.05, 0.10, 0.22), vec3(0.18, 0.28, 0.44), clamp(uvw.z * 0.65 + N.y * 0.35, 0.0, 1.0));
                                vec3 sunColor = vec3(0.92, 0.86, 0.78);

                                vec3 albedo = transferCloudAlbedo(dbz);
                                if (uShowVelocity == 1) {
                                    albedo = transferVelocityAlbedo(dv.y, albedo);
                                }

                                float evilGlowStrength = smoothstep(37.0, 56.0, dbz);
                                vec3 evilGlow = albedo * (evilGlowStrength * 0.58);

                                vec3 rawLit = albedo * (ambientSky + sunColor * sunIllum) + evilGlow;
                                vec3 litCol = rawLit / (1.0 + rawLit * 0.28);

                                accumCol += (1.0 - accumAlpha) * litCol * stepAlpha;
                                accumAlpha += (1.0 - accumAlpha) * stepAlpha;
                                outerDeckAlpha += (1.0 - outerDeckAlpha) * stepAlpha * (1.0 - isEvilCore);
                            }
                        }
                    }
                    t += dt;
                }
                return vec4(accumCol, accumAlpha);
            }

            float sampleDisplacedDbz(vec3 pos, vec3 boxSize) {
                vec3 uvw = worldToUvw(pos, boxSize);
                float raw = sampleRawRadar(uvw).x;
                if (raw < 0.0) return raw;
                float lobe = texture(uCloudNoise, vec3(pos.x, pos.y * 0.45, pos.z) * 0.016).r;
                return raw + (lobe - 0.5) * 4.5;
            }

            vec3 computeShellNormal(vec3 pos, vec3 boxSize) {
                float e = 2.2;
                float dx = sampleDisplacedDbz(pos + vec3(e, 0.0, 0.0), boxSize) -
                           sampleDisplacedDbz(pos - vec3(e, 0.0, 0.0), boxSize);
                float dy = sampleDisplacedDbz(pos + vec3(0.0, e, 0.0), boxSize) -
                           sampleDisplacedDbz(pos - vec3(0.0, e, 0.0), boxSize);
                float dz = sampleDisplacedDbz(pos + vec3(0.0, 0.0, e), boxSize) -
                           sampleDisplacedDbz(pos - vec3(0.0, 0.0, e), boxSize);
                vec3 g = vec3(dx, dy, dz);
                float len = length(g);
                return (len > 0.001) ? (-g / len) : vec3(0.0, 1.0, 0.0);
            }

            vec4 renderIrixShells(vec3 rayDir, float tStart, float tEnd, vec3 boxSize, vec3 lightDir, float jitter) {
                const int STEPS = 96;
                float dt = (tEnd - tStart) / float(STEPS);
                float t = tStart + jitter * dt * 0.35;

                float th0 = max(uDbzFloor, 15.0);
                float th1 = max(th0 + 9.0, 29.0);
                float th2 = max(th1 + 10.0, 42.0);
                float th3 = max(th2 + 9.0, 53.0);
                float thresholds[4] = float[4](th0, th1, th2, th3);
                float shellAlphas[4] = float[4](0.28, 0.34, 0.72, 0.96);

                vec3 prevPos = uEyePos + rayDir * t;
                float prevVal = sampleDisplacedDbz(prevPos, boxSize);

                vec3 accumCol = vec3(0.0);
                float accumAlpha = 0.0;

                for (int i = 1; i <= STEPS; i++) {
                    t += dt;
                    if (t >= tEnd || accumAlpha >= 0.985) break;
                    vec3 pos = uEyePos + rayDir * t;
                    float currVal = sampleDisplacedDbz(pos, boxSize);

                    if (max(prevVal, currVal) >= th0) {
                        for (int k = 0; k < 4; k++) {
                            float th = thresholds[k];
                            bool enter = (prevVal < th && currVal >= th);
                            bool exitShell = (prevVal >= th && currVal < th);
                            if (enter || exitShell) {
                                float frac = clamp((th - prevVal) / max(abs(currVal - prevVal), 0.001), 0.0, 1.0);
                                vec3 hitPos = mix(prevPos, pos, frac);
                                vec3 N = computeShellNormal(hitPos, boxSize);
                                if (exitShell) N = -N;

                                vec3 V = -rayDir;
                                vec3 H = normalize(lightDir + V);
                                float ndotl = max(dot(N, lightDir), 0.0);
                                float hemi = N.y * 0.5 + 0.5;
                                float spec = pow(max(dot(N, H), 0.0), 26.0);
                                float fresnel = pow(1.0 - max(dot(N, V), 0.0), 2.0);

                                vec3 shellBase;
                                if (k == 0) shellBase = vec3(0.72, 0.86, 1.00);
                                else if (k == 1) shellBase = vec3(0.20, 0.88, 0.56);
                                else if (k == 2) shellBase = vec3(1.00, 0.52, 0.04);
                                else shellBase = vec3(1.00, 0.03, 0.16);

                                if (uShowVelocity == 1) {
                                    float vel = sampleRawRadar(worldToUvw(hitPos, boxSize)).y;
                                    shellBase = transferVelocityAlbedo(vel, shellBase);
                                }

                                float alpha = shellAlphas[k] * (exitShell ? 0.55 : 1.0);
                                vec3 ambient = shellBase * mix(0.22, 0.44, hemi);
                                vec3 diffuse = shellBase * (ndotl * 0.78);
                                vec3 rim = shellBase * (fresnel * 0.28);
                                vec3 coreEmit = (k >= 2) ? shellBase * 0.28 : vec3(0.0);
                                vec3 shaded = ambient + diffuse + rim + coreEmit + vec3(spec * 0.35);

                                accumCol += (1.0 - accumAlpha) * shaded * alpha;
                                accumAlpha += (1.0 - accumAlpha) * alpha;
                            }
                        }
                    }

                    prevPos = pos;
                    prevVal = currVal;
                }
                return vec4(accumCol, accumAlpha);
            }

            void main() {
                vec3 rayDir = normalize(vWorldPos - uEyePos);
                vec2 hit = intersectBox(uEyePos, rayDir, uBoxMin, uBoxMax);
                if (hit.y <= hit.x || hit.y <= 0.0) {
                    discard;
                }

                float tStart = max(hit.x, 0.0);
                float tEnd = hit.y;
                vec3 boxSize = uBoxMax - uBoxMin;
                vec3 lightDir = normalize(vec3(-0.48, 0.74, 0.46));
                float jitter = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);

                vec4 result = (uRenderStyle == 0)
                    ? renderCfdClouds(rayDir, tStart, tEnd, boxSize, lightDir, jitter)
                    : renderIrixShells(rayDir, tStart, tEnd, boxSize, lightDir, jitter);

                if (result.a < 0.003) {
                    discard;
                }
                fragColor = result;
            }
        """
    }
}

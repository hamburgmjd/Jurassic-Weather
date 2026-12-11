package de.jurassicweather.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.jurassicweather.geo.LocationPreset
import de.jurassicweather.geo.RadarRegion
import de.jurassicweather.geo.RadarSite
import de.jurassicweather.gl.CameraPreset
import de.jurassicweather.gl.CloudRenderStyle
import de.jurassicweather.gl.JurassicGlSurfaceView
import de.jurassicweather.gl.JurassicSceneRenderer
import de.jurassicweather.radar.DataSourceMode
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.roundToInt

private val CrtGlassBg = Color(0xCC040B13)
private val CrtHeaderBg = Color(0xE606121E)
private val PhosphorGreen = Color(0xFF18F288)
private val PhosphorDimGreen = Color(0xFF0E6F45)
private val SgiCyan = Color(0xFF00E5FF)
private val CloudSkyBlue = Color(0xFF5CA8FF)
private val WarningAmber = Color(0xFFFFB800)
private val SevereCrimson = Color(0xFFFF2E4C)
private val VortexMagenta = Color(0xFFFF52E0)
private val TextMuted = Color(0xFF88B8A8)

enum class FoldPostureMode {
    COVER_COMPACT,
    UNFOLDED_TABLET,
    TABLETOP_FLEX
}

data class FoldPostureState(
    val mode: FoldPostureMode = FoldPostureMode.COVER_COMPACT,
    val hingeTopPx: Int = 0
)

@Composable
fun JurassicHudScreen(
    uiState: JurassicUiState,
    timelinePositionFlow: StateFlow<Float>,
    foldPosture: FoldPostureState,
    renderer: JurassicSceneRenderer,
    onSelectLocation: (LocationPreset) -> Unit,
    onSelectMode: (DataSourceMode) -> Unit,
    onToggleCloudStyle: () -> Unit,
    onToggleVelocity: () -> Unit,
    onTogglePlay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onScrub: (Float) -> Unit,
    onDbzFloorChange: (Float) -> Unit,
    onVerticalScaleChange: (Float) -> Unit,
    onSatelliteBrightnessChange: (Float) -> Unit,
    onSelectCameraPreset: (CameraPreset) -> Unit,
    onRefreshLive: () -> Unit,
    onSaveDvr: () -> Unit
) {
    val config = LocalConfiguration.current
    val effectiveMode = when {
        foldPosture.mode == FoldPostureMode.TABLETOP_FLEX && foldPosture.hingeTopPx > 200 ->
            FoldPostureMode.TABLETOP_FLEX
        config.screenWidthDp >= 580 ->
            FoldPostureMode.UNFOLDED_TABLET
        else ->
            FoldPostureMode.COVER_COMPACT
    }

    if (effectiveMode == FoldPostureMode.TABLETOP_FLEX) {
        val hingeDp: Dp = with(LocalDensity.current) { foldPosture.hingeTopPx.toDp() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF040810))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(hingeDp)
            ) {
                GlViewport(renderer = renderer)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    SgiTopHeaderBar(
                        uiState = uiState,
                        compact = false,
                        onSelectLocation = onSelectLocation,
                        onSelectMode = onSelectMode,
                        onRefreshLive = onRefreshLive
                    )
                }
                CompactLeftCameraRail(
                    activePreset = uiState.activeCameraPreset,
                    onSelectCameraPreset = onSelectCameraPreset,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 10.dp)
                )
                SgiLegendOverlay(
                    showVelocity = uiState.showVelocityOverlay,
                    cloudStyle = uiState.cloudRenderStyle,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 10.dp)
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(CrtHeaderBg)
                    .border(1.dp, PhosphorDimGreen)
                    .navigationBarsPadding()
                    .padding(12.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                SgiTelemetryRow(uiState = uiState, onSaveDvr = onSaveDvr)
                SgiBottomControlDeck(
                    uiState = uiState,
                    timelinePositionFlow = timelinePositionFlow,
                    isCompactCover = false,
                    onTogglePlay = onTogglePlay,
                    onCycleSpeed = onCycleSpeed,
                    onScrub = onScrub,
                    onToggleCloudStyle = onToggleCloudStyle,
                    onToggleVelocity = onToggleVelocity,
                    onDbzFloorChange = onDbzFloorChange,
                    onVerticalScaleChange = onVerticalScaleChange,
                    onSatelliteBrightnessChange = onSatelliteBrightnessChange
                )
            }
        }
    } else {
        val isTablet = effectiveMode == FoldPostureMode.UNFOLDED_TABLET

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF040810))
        ) {
            GlViewport(renderer = renderer)

            // Top SGI IRIX System Bar + Location Selector [GPS | BER | ZRH] + Mode Selector
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = if (isTablet) 14.dp else 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SgiTopHeaderBar(
                    uiState = uiState,
                    compact = !isTablet,
                    onSelectLocation = onSelectLocation,
                    onSelectMode = onSelectMode,
                    onRefreshLive = onRefreshLive
                )

                if (uiState.isLoading) {
                    SgiLoadingPanel(
                        message = uiState.loadingMessage,
                        progress = uiState.loadingProgress
                    )
                } else if (uiState.mode == DataSourceMode.LIVE_DWD && uiState.currentFramePeakDbz < 12f) {
                    val cityName = if (uiState.activeRegion == RadarRegion.ZURICH_SWITZERLAND) "ZÜRICH" else "BERLIN"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xD9161002), RoundedCornerShape(4.dp))
                            .border(1.dp, WarningAmber, RoundedCornerShape(4.dp))
                            .clickable { onSelectMode(DataSourceMode.JURASSIC_DEMO_CYCLONE) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "LIVE $cityName SKIES CALM (<12 dBZ) • TAP FOR 3D SUPERCELL SIM",
                            color = WarningAmber,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "[DEMO >>]",
                            color = PhosphorGreen,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                uiState.noticeMessage?.let { notice ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xE6052418), RoundedCornerShape(4.dp))
                            .border(1.dp, PhosphorGreen, RoundedCornerShape(4.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = notice,
                            color = PhosphorGreen,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Left Camera Presets & Telemetry Rail — always accessible on the left!
            if (isTablet) {
                SgiSideTelemetryAndCameraPanel(
                    uiState = uiState,
                    onSelectCameraPreset = onSelectCameraPreset,
                    onSaveDvr = onSaveDvr,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 14.dp)
                )
            } else {
                CompactLeftCameraRail(
                    activePreset = uiState.activeCameraPreset,
                    onSelectCameraPreset = onSelectCameraPreset,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 8.dp, bottom = 52.dp)
                )
            }

            // Right Color Transfer Scale Rail
            SgiLegendOverlay(
                showVelocity = uiState.showVelocityOverlay,
                cloudStyle = uiState.cloudRenderStyle,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = if (isTablet) 14.dp else 8.dp, bottom = if (isTablet) 0.dp else 52.dp)
            )

            // Bottom Control Deck — Always keeps the 3 useful sliders (dBZ Cutoff, 3D Z-Scale, Sat Bright)
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = if (isTablet) 14.dp else 8.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                SgiBottomControlDeck(
                    uiState = uiState,
                    timelinePositionFlow = timelinePositionFlow,
                    isCompactCover = !isTablet,
                    onTogglePlay = onTogglePlay,
                    onCycleSpeed = onCycleSpeed,
                    onScrub = onScrub,
                    onToggleCloudStyle = onToggleCloudStyle,
                    onToggleVelocity = onToggleVelocity,
                    onDbzFloorChange = onDbzFloorChange,
                    onVerticalScaleChange = onVerticalScaleChange,
                    onSatelliteBrightnessChange = onSatelliteBrightnessChange
                )
            }
        }
    }
}

@Composable
private fun GlViewport(renderer: JurassicSceneRenderer) {
    AndroidView(
        factory = { ctx -> JurassicGlSurfaceView(ctx, renderer) },
        modifier = Modifier
            .fillMaxSize()
            .semantics { contentDescription = "3D Jurassic Park Volumetric Radar Viewport" }
    )
}

@Composable
private fun SgiTopHeaderBar(
    uiState: JurassicUiState,
    compact: Boolean,
    onSelectLocation: (LocationPreset) -> Unit,
    onSelectMode: (DataSourceMode) -> Unit,
    onRefreshLive: () -> Unit
) {
    val regionSites = remember(uiState.activeRegion) {
        RadarSite.sitesForRegion(uiState.activeRegion)
    }
    val sectorTitle = when (uiState.activeRegion) {
        RadarRegion.ZURICH_SWITZERLAND -> "ZÜRICH / ALPS"
        RadarRegion.BERLIN_GERMANY -> "BERLIN / BRANDENBURG"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(CrtHeaderBg, RoundedCornerShape(4.dp))
            .border(1.dp, PhosphorGreen.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(
                                if (uiState.currentFramePeakDbz >= 48f) SevereCrimson else PhosphorGreen,
                                RoundedCornerShape(2.dp)
                            )
                    )
                    Text(
                        text = if (compact) "SGI // $sectorTitle" else "SGI IRIX 4D // $sectorTitle 3D DOPPLER",
                        color = PhosphorGreen,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = if (compact) 11.sp else 13.sp,
                        maxLines = 1
                    )
                }
                val terrainTag = when {
                    uiState.isSatelliteLoaded && uiState.isRealDemLoaded -> "SAT+DEM-3D"
                    uiState.isSatelliteLoaded -> "SAT-3D"
                    uiState.isRealDemLoaded -> "DEM-3D"
                    else -> "GRID-3D"
                }
                Text(
                    text = String.format(
                        Locale.US,
                        "%.2fN, %.2fE • 240x240KM • %s",
                        uiState.center.lat,
                        uiState.center.lon,
                        terrainTag
                    ),
                    color = TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }

            // Location Selector [GPS | BER | ZRH] + Data Source [LIVE | JP DEMO]
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LocationPreset.entries.forEach { loc ->
                    SgiPillButton(
                        label = loc.shortLabel,
                        active = uiState.locationPreset == loc,
                        accent = SgiCyan,
                        onClick = { onSelectLocation(loc) }
                    )
                }

                Spacer(modifier = Modifier.width(3.dp))

                SgiPillButton(
                    label = "LIVE",
                    active = uiState.mode == DataSourceMode.LIVE_DWD,
                    accent = PhosphorGreen,
                    onClick = {
                        if (uiState.mode == DataSourceMode.LIVE_DWD) onRefreshLive()
                        else onSelectMode(DataSourceMode.LIVE_DWD)
                    }
                )
                SgiPillButton(
                    label = if (compact) "DEMO" else "JP CYCLONE",
                    active = uiState.mode == DataSourceMode.JURASSIC_DEMO_CYCLONE,
                    accent = WarningAmber,
                    onClick = { onSelectMode(DataSourceMode.JURASSIC_DEMO_CYCLONE) }
                )
            }
        }

        // Active Regional Radar Network Status Strip (BER: PRO/UMD/DRS | ZRH: ALB/FBG/MEM/TUR)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                regionSites.forEach { site ->
                    val online = uiState.activeSites.contains(site)
                    Text(
                        text = "${site.code.uppercase()}:${if (online) "OK" else "--"}",
                        color = if (online) SgiCyan else TextMuted.copy(alpha = 0.5f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text(
                text = uiState.statusBanner,
                color = if (uiState.mode == DataSourceMode.JURASSIC_DEMO_CYCLONE) WarningAmber else PhosphorGreen,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SgiLoadingPanel(message: String, progress: Float) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(CrtHeaderBg, RoundedCornerShape(4.dp))
            .border(1.dp, SgiCyan, RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = message,
                color = SgiCyan,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(
                text = "${(progress * 100).roundToInt()}%",
                color = PhosphorGreen,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
        LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp),
            color = SgiCyan,
            trackColor = Color(0xFF0A2530)
        )
    }
}

/**
 * Compact vertical stack of 1-tap Camera Presets on the left edge for Cover & Flex screens.
 */
@Composable
private fun CompactLeftCameraRail(
    activePreset: CameraPreset,
    onSelectCameraPreset: (CameraPreset) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(CrtGlassBg, RoundedCornerShape(4.dp))
            .border(1.dp, PhosphorDimGreen, RoundedCornerShape(4.dp))
            .padding(5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "CAM",
            color = SgiCyan,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp
        )
        CameraPreset.entries.forEach { preset ->
            SgiPillButton(
                label = preset.label,
                active = activePreset == preset,
                accent = if (preset == CameraPreset.LOW_3D) SevereCrimson else PhosphorGreen,
                onClick = { onSelectCameraPreset(preset) },
                modifier = Modifier.width(56.dp)
            )
        }
    }
}

/**
 * Unfolded 8" Tablet Left Panel featuring prominent 1-tap Camera Preset buttons + live storm telemetry.
 */
@Composable
private fun SgiSideTelemetryAndCameraPanel(
    uiState: JurassicUiState,
    onSelectCameraPreset: (CameraPreset) -> Unit,
    onSaveDvr: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .width(184.dp)
            .background(CrtGlassBg, RoundedCornerShape(4.dp))
            .border(1.dp, PhosphorDimGreen, RoundedCornerShape(4.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = "CAMERA PRESETS",
            color = SgiCyan,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp
        )
        // Row 1: ISO | TOP | LOW 3D
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(CameraPreset.ISO, CameraPreset.TOP, CameraPreset.LOW_3D).forEach { preset ->
                SgiPillButton(
                    label = preset.label,
                    active = uiState.activeCameraPreset == preset,
                    accent = if (preset == CameraPreset.LOW_3D) SevereCrimson else PhosphorGreen,
                    onClick = { onSelectCameraPreset(preset) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
        // Row 2: SOUTH | WEST
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(CameraPreset.SOUTH, CameraPreset.WEST).forEach { preset ->
                SgiPillButton(
                    label = preset.label,
                    active = uiState.activeCameraPreset == preset,
                    accent = SgiCyan,
                    onClick = { onSelectCameraPreset(preset) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "STORM TELEMETRY",
            color = SgiCyan,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp
        )
        TelemetryMetric(
            label = "PEAK / ECHO TOP",
            value = String.format(
                Locale.US,
                "%.1f dBZ • %.1f KM",
                uiState.currentFramePeakDbz,
                uiState.currentFrameEchoTopKm
            ),
            valueColor = if (uiState.currentFramePeakDbz >= 50f) SevereCrimson else PhosphorGreen
        )
        TelemetryMetric(
            label = "RADIAL VELOCITY",
            value = if (uiState.showVelocityOverlay) {
                String.format(Locale.US, "±%.1f M/S", uiState.currentFrameMaxVelMps)
            } else {
                "OFF (Z-ONLY)"
            },
            valueColor = if (uiState.showVelocityOverlay) SgiCyan else TextMuted
        )
        TelemetryMetric(
            label = "1TB STORAGE DVR",
            value = "${uiState.cacheUsedMb} MB (${uiState.savedDvrCount} SAVED)",
            valueColor = WarningAmber
        )

        SgiPillButton(
            label = "SAVE TO 1TB DVR",
            active = false,
            accent = WarningAmber,
            onClick = onSaveDvr,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SgiTelemetryRow(
    uiState: JurassicUiState,
    onSaveDvr: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = String.format(
                Locale.US,
                "%s  |  PEAK: %.1f dBZ  |  TOP: %.1f KM",
                uiState.cloudRenderStyle.shortLabel,
                uiState.currentFramePeakDbz,
                uiState.currentFrameEchoTopKm
            ),
            color = PhosphorGreen,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
        SgiPillButton(
            label = "SAVE 1TB DVR (${uiState.savedDvrCount})",
            active = false,
            accent = WarningAmber,
            onClick = onSaveDvr
        )
    }
}

@Composable
private fun TelemetryMetric(label: String, value: String, valueColor: Color) {
    Column {
        Text(
            text = label,
            color = TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp
        )
        Text(
            text = value,
            color = valueColor,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun SgiLegendOverlay(
    showVelocity: Boolean,
    cloudStyle: CloudRenderStyle,
    modifier: Modifier = Modifier
) {
    val gradient = remember(showVelocity, cloudStyle) {
        Brush.verticalGradient(
            when {
                showVelocity -> listOf(
                    Color(0xFFFF1488),
                    Color(0xFFFF5C1F),
                    Color(0xFF1F4035),
                    Color(0xFF00F0FF),
                    Color(0xFF2962FF)
                )
                cloudStyle == CloudRenderStyle.CFD_CLOUDS -> listOf(
                    VortexMagenta,
                    Color(0xFFF20D1F),
                    Color(0xFFFF520A),
                    Color(0xFFFFC21F),
                    Color(0xFFC4DCF5),
                    Color(0xFF5C9EEB)
                )
                else -> listOf(
                    Color(0xFFFF1447),
                    Color(0xFFFFAD14),
                    Color(0xFF2EEB94),
                    Color(0xFFBCE0FF)
                )
            }
        )
    }

    Column(
        modifier = modifier
            .background(CrtGlassBg, RoundedCornerShape(4.dp))
            .border(1.dp, PhosphorDimGreen, RoundedCornerShape(4.dp))
            .padding(horizontal = 7.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = if (showVelocity) "M/S" else "dBZ",
            color = SgiCyan,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp
        )
        Text(
            text = if (showVelocity) "+45" else "65+",
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp
        )
        Box(
            modifier = Modifier
                .width(12.dp)
                .height(96.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(gradient)
                .border(0.5.dp, Color.White.copy(alpha = 0.4f), RoundedCornerShape(2.dp))
        )
        Text(
            text = if (showVelocity) "-45" else "10",
            color = SgiCyan,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp
        )
    }
}

@Composable
private fun SgiBottomControlDeck(
    uiState: JurassicUiState,
    timelinePositionFlow: StateFlow<Float>,
    isCompactCover: Boolean,
    onTogglePlay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onScrub: (Float) -> Unit,
    onToggleCloudStyle: () -> Unit,
    onToggleVelocity: () -> Unit,
    onDbzFloorChange: (Float) -> Unit,
    onVerticalScaleChange: (Float) -> Unit,
    onSatelliteBrightnessChange: (Float) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(CrtHeaderBg, RoundedCornerShape(4.dp))
            .border(1.dp, PhosphorGreen.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // Isolated timeline row so slider movement NEVER recomposes the rest of the HUD!
        DopplerTimelineRow(
            frameLabels = uiState.frameLabels,
            isPlaying = uiState.isPlaying,
            playbackSpeed = uiState.playbackSpeed,
            cloudRenderStyle = uiState.cloudRenderStyle,
            showVelocityOverlay = uiState.showVelocityOverlay,
            timelinePositionFlow = timelinePositionFlow,
            onTogglePlay = onTogglePlay,
            onCycleSpeed = onCycleSpeed,
            onScrub = onScrub,
            onToggleCloudStyle = onToggleCloudStyle,
            onToggleVelocity = onToggleVelocity
        )

        // All 3 useful bottom sliders preserved across every screen size!
        if (isCompactCover) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LabeledSgiSlider(
                    label = "dBZ: ${uiState.dbzFloor.roundToInt()}",
                    value = uiState.dbzFloor,
                    range = 5f..48f,
                    color = WarningAmber,
                    trackBg = Color(0xFF3A2A05),
                    onChange = onDbzFloorChange,
                    modifier = Modifier.weight(1f)
                )
                LabeledSgiSlider(
                    label = String.format(Locale.US, "Z: %.1fX", uiState.verticalExaggeration),
                    value = uiState.verticalExaggeration,
                    range = 1.5f..8.0f,
                    color = SgiCyan,
                    trackBg = Color(0xFF072B36),
                    onChange = onVerticalScaleChange,
                    modifier = Modifier.weight(1f)
                )
                LabeledSgiSlider(
                    label = "SAT: ${(uiState.satelliteBrightness * 100).roundToInt()}%",
                    value = uiState.satelliteBrightness,
                    range = 0f..1.5f,
                    color = PhosphorGreen,
                    trackBg = Color(0xFF07291A),
                    onChange = onSatelliteBrightnessChange,
                    modifier = Modifier.weight(1f)
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LabeledSgiSlider(
                    label = "dBZ CUTOFF: ${uiState.dbzFloor.roundToInt()} dBZ",
                    value = uiState.dbzFloor,
                    range = 5f..48f,
                    color = WarningAmber,
                    trackBg = Color(0xFF3A2A05),
                    onChange = onDbzFloorChange,
                    modifier = Modifier.weight(1f)
                )
                LabeledSgiSlider(
                    label = String.format(Locale.US, "3D Z-SCALE: %.1fX", uiState.verticalExaggeration),
                    value = uiState.verticalExaggeration,
                    range = 1.5f..8.0f,
                    color = SgiCyan,
                    trackBg = Color(0xFF072B36),
                    onChange = onVerticalScaleChange,
                    modifier = Modifier.weight(1f)
                )
                LabeledSgiSlider(
                    label = "SAT BRIGHT: ${(uiState.satelliteBrightness * 100).roundToInt()}%",
                    value = uiState.satelliteBrightness,
                    range = 0f..1.5f,
                    color = PhosphorGreen,
                    trackBg = Color(0xFF07291A),
                    onChange = onSatelliteBrightnessChange,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun DopplerTimelineRow(
    frameLabels: List<String>,
    isPlaying: Boolean,
    playbackSpeed: Float,
    cloudRenderStyle: CloudRenderStyle,
    showVelocityOverlay: Boolean,
    timelinePositionFlow: StateFlow<Float>,
    onTogglePlay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onScrub: (Float) -> Unit,
    onToggleCloudStyle: () -> Unit,
    onToggleVelocity: () -> Unit
) {
    val framePosition by timelinePositionFlow.collectAsStateWithLifecycle()
    val frameCount = frameLabels.size
    val activeIdx = framePosition.roundToInt().coerceIn(0, (frameCount - 1).coerceAtLeast(0))
    val currentStamp = frameLabels.getOrElse(activeIdx) { "--:-- CET" }
    val minsAgo = ((frameCount - 1 - activeIdx).coerceAtLeast(0)) * 5
    val relLabel = if (minsAgo == 0) "T-00m [LIVE]" else "T-${minsAgo}m"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "60-MIN DOPPLER LOOP",
            color = TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            maxLines = 1
        )
        Text(
            text = "$currentStamp ($relLabel)",
            color = PhosphorGreen,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            maxLines = 1
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        SgiPillButton(
            label = if (isPlaying) "PAUSE" else "PLAY",
            active = isPlaying,
            accent = PhosphorGreen,
            onClick = onTogglePlay
        )
        SgiPillButton(
            label = "${playbackSpeed.toInt()}X",
            active = false,
            accent = SgiCyan,
            onClick = onCycleSpeed
        )

        Slider(
            value = framePosition.coerceIn(0f, (frameCount - 1).coerceAtLeast(1).toFloat()),
            onValueChange = onScrub,
            valueRange = 0f..(frameCount - 1).coerceAtLeast(1).toFloat(),
            modifier = Modifier
                .weight(1f)
                .height(24.dp)
                .semantics { contentDescription = "60 Minute Weather Timeline Scrubber" },
            colors = SliderDefaults.colors(
                thumbColor = PhosphorGreen,
                activeTrackColor = PhosphorGreen,
                inactiveTrackColor = PhosphorDimGreen.copy(alpha = 0.45f)
            )
        )

        val isCfd = cloudRenderStyle == CloudRenderStyle.CFD_CLOUDS
        SgiPillButton(
            label = if (isCfd) "STYLE: CFD" else "STYLE: IRIX",
            active = true,
            accent = if (isCfd) CloudSkyBlue else PhosphorGreen,
            onClick = onToggleCloudStyle
        )

        SgiPillButton(
            label = if (showVelocityOverlay) "VEL V: ON" else "VEL V: OFF",
            active = showVelocityOverlay,
            accent = SgiCyan,
            onClick = onToggleVelocity
        )
    }
}

@Composable
private fun LabeledSgiSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    color: Color,
    trackBg: Color,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            color = color,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            modifier = Modifier.height(22.dp),
            colors = SliderDefaults.colors(
                thumbColor = color,
                activeTrackColor = color,
                inactiveTrackColor = trackBg
            )
        )
    }
}

@Composable
private fun SgiPillButton(
    label: String,
    active: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = if (active) accent.copy(alpha = 0.22f) else Color(0xFF071520)
    val borderCol = if (active) accent else accent.copy(alpha = 0.52f)
    val textCol = if (active) Color.White else accent

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(3.dp))
            .background(bg)
            .border(1.dp, borderCol, RoundedCornerShape(3.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = textCol,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            maxLines = 1
        )
    }
}

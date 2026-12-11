package de.jurassicweather

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import de.jurassicweather.ui.FoldPostureMode
import de.jurassicweather.ui.FoldPostureState
import de.jurassicweather.ui.JurassicHudScreen
import de.jurassicweather.ui.WeatherViewModel
import de.jurassicweather.ui.theme.JurassicWeatherTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        setContent {
            JurassicWeatherTheme(darkTheme = true) {
                val vm: WeatherViewModel = viewModel()
                val uiState by vm.uiState.collectAsStateWithLifecycle()

                val foldPosture by produceState(initialValue = FoldPostureState(), this@MainActivity) {
                    WindowInfoTracker.getOrCreate(this@MainActivity)
                        .windowLayoutInfo(this@MainActivity)
                        .collect { layoutInfo ->
                            val fold = layoutInfo.displayFeatures
                                .filterIsInstance<FoldingFeature>()
                                .firstOrNull()
                            value = when {
                                fold != null &&
                                    fold.state == FoldingFeature.State.HALF_OPENED &&
                                    fold.orientation == FoldingFeature.Orientation.HORIZONTAL -> {
                                    FoldPostureState(
                                        mode = FoldPostureMode.TABLETOP_FLEX,
                                        hingeTopPx = fold.bounds.top
                                    )
                                }
                                fold != null && fold.state == FoldingFeature.State.FLAT -> {
                                    FoldPostureState(mode = FoldPostureMode.UNFOLDED_TABLET)
                                }
                                else -> FoldPostureState(mode = FoldPostureMode.COVER_COMPACT)
                            }
                        }
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    vm.updateDeviceLocation(this@MainActivity)
                }

                LaunchedEffect(Unit) {
                    val hasFine = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                    val hasCoarse = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED

                    if (hasFine || hasCoarse) {
                        vm.updateDeviceLocation(this@MainActivity)
                    } else {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                        )
                    }
                }

                JurassicHudScreen(
                    uiState = uiState,
                    timelinePositionFlow = vm.timelinePosition,
                    foldPosture = foldPosture,
                    renderer = vm.sceneRenderer,
                    onSelectLocation = { preset -> vm.selectLocationPreset(preset, this@MainActivity) },
                    onSelectMode = vm::selectMode,
                    onToggleCloudStyle = vm::toggleCloudRenderStyle,
                    onToggleVelocity = vm::toggleVelocityOverlay,
                    onTogglePlay = vm::togglePlayPause,
                    onCycleSpeed = vm::cyclePlaybackSpeed,
                    onScrub = vm::scrubTimeline,
                    onDbzFloorChange = vm::setDbzFloor,
                    onVerticalScaleChange = vm::setVerticalExaggeration,
                    onSatelliteBrightnessChange = vm::setSatelliteBrightness,
                    onSelectCameraPreset = vm::selectCameraPreset,
                    onRefreshLive = vm::forceRefreshLiveRadar,
                    onSaveDvr = vm::saveCurrentToDvr
                )
            }
        }
    }
}

<p align="center">
  <img src="docs/images/app_icon.png" alt="Jurassic Weather Isla Nublar App Icon" width="136" />
</p>

# Jurassic Weather

**Jurassic Weather** is a native Android 3D volumetric Doppler weather radar visualizer built for the **Samsung Galaxy Z Fold 8** (and Android devices supporting OpenGL ES 3.0+), combining the retro Silicon Graphics (SGI IRIX) storm-tracking aesthetic from *Jurassic Park* (1993) with modern physically-lit 3D volumetric cloud raymarching over **Berlin (`BER`)**, **Zurich (`ZRH`)**, or your **live `GPS` position**.

---

## Visual Gallery

| Zurich & Swiss Alps (`ZRH` • `STYLE: CFD`) | Berlin & Brandenburg (`BER` • `STYLE: CFD`) |
| :---: | :---: |
| ![Zurich & Swiss Alps 3D Cloud Radar](docs/images/zurich_alps_3d.png) | ![Berlin 3D Cumulonimbus Cloud Radar](docs/images/berlin_cfd_clouds.png) |
| **1993 SGI EarthWatch Shells (`STYLE: IRIX`)** | **3D Doppler Wind Shear (`VEL V: ON`)** |
| ![SGI IRIX Nested Isosurface Shells](docs/images/irix_shells_3d.png) | ![Doppler Radial Velocity Vortex Couplet](docs/images/doppler_velocity_3d.png) |

---

## Key Features

### 1. Multi-Region Live 3D Radar Fusion (`GPS` | `BER` | `ZRH`)
* **`BER` — Berlin & Brandenburg (`52.52° N, 13.41° E`):**
  * Fuses live 5-minute 3D C-band polarimetric volume scans (`ODIM_H5/V2_2`, 10 elevation sweeps from `0.5°` to `25.0°`, `180 km` range) from **Deutscher Wetterdienst (DWD) Open Data**:
    * **`PRO` (Prötzel)** — 33.8 km ENE of Berlin (high-resolution near-field low-altitude coverage)
    * **`UMD` (Ummendorf)** — 156.6 km WSW of Berlin (incoming westerly storm track & cone-of-silence upper fill)
    * **`DRS` (Dresden)** — 157.2 km SSE of Berlin (southerly storm track overlap)
* **`ZRH` — Zurich & Swiss Alps (`47.38° N, 8.54° E`):**
  * Cross-border 3D fusion combining **MeteoSwiss Open Government Data** (`data.geo.admin.ch` STAC `ch.meteoschweiz.ogd-radar-precip` `RZC` 1 km composite across **Albis `ALB`** 12 km from central Zurich + the 5-radar Swiss *Rad4Alp* high-Alpine network) with **DWD Southern 3D Polarimetric Doppler Volumes**:
    * **`ALB` (Albis, MeteoSwiss)** — 938 m ridge overlooking Lake Zurich (unblocked Swiss Plateau & Alpine valley precipitation)
    * **`FBG` (Feldberg, DWD)** — 1,516 m Black Forest peak, 68 km NW of Zurich (full 10-sweep 3D reflectivity + radial wind velocity across Zurich, Basel, Bern, and Lucerne)
    * **`MEM` (Memmingen, DWD)** & **`TUR` (Türkheim, DWD)** — eastern/northeastern 3D volume overlap across Winterthur, St. Gallen, and Lake Constance (`Bodensee`)
* **`GPS` — Live Device Location:**
  * Centers the `240 × 240 km` 3D domain on your current GPS coordinate and automatically selects either the **Berlin** or **Zurich** radar network based on proximity.

### 2. Dual Real-Time 3D Volumetric Cloud Engines
Switch instantaneously at 60 FPS with **`STYLE: CFD`** / **`STYLE: IRIX`**:
* **`STYLE: CFD` (Sculpted Volumetric Cumulonimbus Clouds):**
  * Erodes coarse radar voxels with a tileable `64³` 3D Perlin-Worley "cauliflower" noise texture, applies a 4-step directional sun shadow march with Beer–Powder multi-scattering, and budgets outer blue-grey cloud deck opacity (`~66%`) so severe `>38 dBZ` molten-orange, crimson, and violet hail/vortex cores glow visibly inside the storm clouds.
* **`STYLE: IRIX` (1993 SGI *EarthWatch* Nested Isosurface Shells):**
  * Ray-intersects four nested `dBZ` level-set hulls (`15`, `29`, `42`, `53 dBZ`) with analytical gradient normals and Blinn-Phong diffuse/specular lighting so translucent outer ice-white and emerald hulls reveal severe amber and crimson inner storm cores.
* **Toggleable 3D Radial Velocity (`VEL V: ON / OFF`):**
  * Overlays DWD `sweep_vol_v` (`VRADH`, `±45 m/s`) inbound (cyan/blue) and outbound (coral/magenta) Doppler wind velocity shear onto the 3D storm volume.
* **`JP CYCLONE` Simulation Mode:**
  * Built-in 60-minute 3D supercell, hook echo, and Rankine-vortex tornado simulation for testing and enjoying dramatic 3D storm rendering even under clear skies.

### 3. 3D DEM + Satellite Landscape with Real-Time Storm Shadows
* **Terrain Relief & Satellite Draping:** Combines cached Mapzen Terrarium DEM elevation tiles with Zoom-9 (`~185 m/px`) true-color satellite mosaics across the `240 × 240 km` domain, adaptively scaling vertical relief for both Brandenburg's glacial valleys and Switzerland's `3,600 m` Alpine peaks.
* **Projected 3D Cloud Shadows:** The terrain fragment shader marches shadow rays upward through the active 3D radar volume toward the sun vector, casting moving storm shadows onto Berlin, Lake Zurich, and the Alps.
* **Tactical SGI Vector Atlas:** Glowing cyan rivers & lakes (*Spree, Havel, Oder, Elbe, Wannsee, Müggelsee* in `BER`; *Zürichsee, Bodensee, Vierwaldstättersee, Zugersee, Limmat, Rhein, Reuss, Aare* in `ZRH`), amber metropolitan rings (*Ringbahn, A10, Zürich Ring*), 3D radar station pylons, and range rings.

### 4. Samsung Galaxy Z Fold 8 Adaptive UX & 1 TB Storm DVR
* Adapts seamlessly across **Unfolded 8" Tablet Display**, **90° Tabletop Flex Mode** (3D holographic viewport on the upper half, SGI control console on the lower half), and **21:9 Folded Cover Display** without tearing down the OpenGL context.
* **60-Minute Smooth Doppler Loop:** All 13 five-minute `GL_RG8` 3D volume textures remain resident in GPU VRAM, temporally blended on the render thread for 60–120 FPS cloud motion.
* **1 TB Local Cache & Storm DVR:** Caches raw `.hd5` sweeps, baked `.vxl` 3D voxel frames, DEM tiles, and satellite tiles locally, with 1-tap **`SAVE TO 1TB DVR`** archiving of 60-minute storm events.

---

## HUD Controls Reference

| Control | Location | Function |
| :--- | :--- | :--- |
| **`GPS` / `BER` / `ZRH`** | Top Bar | Select live GPS location, Berlin (`52.52°N, 13.41°E`), or Zurich (`47.38°N, 8.54°E`). |
| **`LIVE` / `JP CYCLONE`** | Top Bar | Toggle live 60-minute radar ingestion (tap `LIVE` again to force refresh) vs. 3D supercell simulation. |
| **`ISO` / `TOP` / `LOW 3D` / `SOUTH` / `WEST`** | Left Rail | Smoothly glide the 3D camera to preset tactical viewing angles (1-finger orbit & 2-finger pinch-zoom also supported). |
| **`SAVE TO 1TB DVR`** | Left Rail | Permanently archive the active 60-minute 3D voxel sequence to local device storage. |
| **`PLAY/PAUSE` • `1X/2X/4X` • Scrubber** | Bottom Bar | Play, pause, change loop speed, or scrub manually across the 13 five-minute radar snapshots (`T-60m` to `LIVE`). |
| **`STYLE: CFD` / `STYLE: IRIX`** | Bottom Bar | Switch between physically-lit billowing clouds (`CFD`) and 1993 SGI nested shaded isosurfaces (`IRIX`). |
| **`VEL V: OFF` / `VEL V: ON`** | Bottom Bar | Toggle `sweep_vol_v` (`VRADH`) 3D radial wind velocity shear overlay on or off. |
| **`dBZ CUTOFF` (`5–48 dBZ`)** | Bottom Left Slider | Peel away light outer mist/rain to isolate inner convective towers and hail cores. |
| **`3D Z-SCALE` (`1.5×–8.0×`)** | Bottom Center Slider | Adjust vertical atmospheric exaggeration (`5.0×` default). |
| **`SAT BRIGHT` (`0%–150%`)** | Bottom Right Slider | Adjust true-color 3D satellite terrain brightness (`0%` returns to pure dark SGI contour wireframe). |

---

## Building, Testing & Installing

### Prerequisites
* **JDK 17 or 21** (e.g., Android Studio's bundled `jbr` or OpenJDK 21)
* **Android SDK Platform 36** (`compileSdk = 36`, `minSdk = 29`)

### Build Debug APK

**macOS / Linux:**
```bash
./gradlew assembleDebug
```

**Windows (PowerShell):**
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat assembleDebug
```

The installable APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Install onto Samsung Galaxy Z Fold 8 via ADB
Enable **USB Debugging** (or **Wireless Debugging**) in Developer Options on your Fold 8, then run:
```bash
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

### Run Unit & Live Radar Integration Tests
Runs `ODIM_H5` encoding/decoding tests, 3D multi-radar voxelizer tests, live Berlin (`DWD`) and Zurich (`MeteoSwiss + DWD`) 60-minute ingestion checks, and the multi-cycle heap stability stress test:
```bash
./gradlew testDebugUnitTest
```

---

## Repository Structure

```text
Jurassic-Weather/
├── DESIGN.md                       # Concise 2-page system design specification
├── docs/
│   ├── ARCHITECTURE.md             # Deep-dive radar physics, shaders & memory architecture
│   └── images/                     # Live rendered 3D screenshots (BER & ZRH)
└── app/src/
    ├── main/kotlin/de/jurassicweather/
    │   ├── MainActivity.kt         # Edge-to-edge activity, GPS permissions & Fold posture tracker
    │   ├── geo/
    │   │   ├── GeoModels.kt        # WGS84/ENU math, Swiss LV95 projection, radar sites & BER/ZRH vector atlas
    │   │   └── TerrainRepository.kt# Cached Terrarium DEM elevation & Zoom-9 satellite mosaic builder
    │   ├── radar/
    │   │   ├── RadarModels.kt      # PolarSweep, SwissCompositeGrid, VoxelFrame (RG8) & lightweight VoxelFrameMeta
    │   │   ├── OdimH5Decoder.kt    # In-memory jhdf ODIM_H5 decoder for DWD sweeps & MeteoSwiss RZC grids
    │   │   ├── RadarVoxelizer.kt   # 4/3 Earth-curvature 3D polar-to-Cartesian voxelizer & MeteoSwiss Alpine fusion
    │   │   ├── DwdRadarRepository.kt # Streaming DWD + MeteoSwiss STAC client, 1 TB disk cache & Storm DVR
    │   │   └── DemoCycloneGenerator.kt # 60-minute 3D supercell & Rankine-vortex tornado synthesizer
    │   ├── gl/
    │   │   ├── CloudNoise3D.kt     # Tileable 64x64x64 3D Perlin-Worley cauliflower noise generator
    │   │   ├── GlShaderUtils.kt    # OpenGL ES 3.0+ shader compilation & NIO buffer helpers
    │   │   ├── JurassicGlSurfaceView.kt # DPI-normalized orbit & pinch-zoom GLSurfaceView
    │   │   └── JurassicSceneRenderer.kt # 3D satellite/DEM renderer, cloud shadows & CFD/IRIX raymarching shaders
    │   └── ui/
    │       ├── WeatherViewModel.kt # Leak-free state orchestration, location switching & 5-min auto-refresh
    │       └── JurassicHudScreen.kt# SGI IRIX HUD & adaptive Fold 8 layouts (Cover, Unfolded, Flex Mode)
    └── test/kotlin/de/jurassicweather/
        ├── RadarPipelineTest.kt            # Encoding, voxelizer & live Berlin DWD integration tests
        └── ZurichAndMemoryStabilityTest.kt # Live Zurich (MeteoSwiss + DWD) & 6-cycle heap stability tests
```

## Documentation
* **[Technical Architecture Guide (`docs/ARCHITECTURE.md`)](docs/ARCHITECTURE.md)** — Detailed breakdown of radar geometry, `ODIM_H5` formats, GLSL raymarching equations, and zero-leak memory architecture.
* **[Initial System Design Doc (`DESIGN.md`)](DESIGN.md)** — Concise 2-page design overview.

---

## Data Attribution
* **German Weather Service (Deutscher Wetterdienst — DWD):** 3D radar volume scans (`sweep_vol_z`, `sweep_vol_v`) retrieved from [DWD Open Data](https://opendata.dwd.de/) under GeoNutzV / CC-BY 4.0.
* **Federal Office of Meteorology and Climatology (MeteoSwiss):** Swiss radar precipitation composites (`ch.meteoschweiz.ogd-radar-precip`) retrieved via [geo.admin.ch OGC STAC API](https://data.geo.admin.ch/) under Swiss Open Government Data terms.
* **Elevation & Satellite Basemaps:** Mapzen/AWS Open Data Terrain Tiles (`Terrarium`) and ArcGIS World Imagery / ESA Sentinel-2 Cloudless (`EOX`).

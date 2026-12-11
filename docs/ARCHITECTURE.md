# Jurassic Weather — Technical Architecture Guide

This document details the meteorological data pipelines, 3D coordinate projections, OpenGL ES 3.0+ volumetric raymarching shaders, and memory-safe Android runtime architecture powering **Jurassic Weather**.

---

## 1. End-to-End System Pipeline

```mermaid
flowchart TD
    subgraph Sources["Live Open Weather & Geo Data"]
        DWD["DWD Open Data HTTPS (PRO, UMD, DRS / FBG, MEM, TUR)"]
        MCH["MeteoSwiss STAC API (data.geo.admin.ch RZC Albis + Rad4Alp)"]
        DEM["AWS Terrarium Z7 DEM + Z9 Satellite Tiles"]
    end

    subgraph Ingestion["Streaming Ingestion & In-Memory Decode"]
        Scrape["Streaming Line-by-Line Index Parsers (<16 KB)"]
        Cache["1 TB Local Storage Cache (.hd5 + .vxl + Storm DVR)"]
        Decode["In-Memory jhdf HdfFile.fromBytes (Bounded Semaphore=2)"]
    end

    subgraph Voxel["3D Atmospheric Fusion"]
        Vox["RadarVoxelizer (160x160x40 Cartesian Grid, 240x240x16 km)"]
        Meta["Lightweight VoxelFrameMeta (<1 KB retained on JVM Heap)"]
    end

    subgraph GPU["OpenGL ES 3.0+ 3D Engine (60-120 FPS)"]
        Tex3D["13x Resident GL_RG8 3D Textures (26.6 MB VRAM) + 64^3 Noise 3D"]
        TerrainGL["3D DEM + Satellite Mesh + Projected 3D Cloud Shadows"]
        Raymarch["Dual Raymarcher (STYLE: CFD Clouds | STYLE: IRIX Shells)"]
    end

    DWD --> Scrape
    MCH --> Scrape
    Scrape --> Cache
    Cache --> Decode
    Decode --> Vox
    Vox --> Cache
    Vox --> Meta
    Vox --> Tex3D
    DEM --> TerrainGL
    Tex3D --> TerrainGL
    Tex3D --> Raymarch
```

---

## 2. Radar Ingestion & Multi-Network Fusion

### 2.1 DWD 3D Polarimetric Volume Scans (`sweep_vol_z` & `sweep_vol_v`)
DWD publishes operational 5-minute C-band volume scans under:
* `https://opendata.dwd.de/weather/radar/sites/sweep_vol_z/{site}/hdf5/filter_polarimetric/` (`DBZH` horizontal reflectivity in dBZ)
* `https://opendata.dwd.de/weather/radar/sites/sweep_vol_v/{site}/hdf5/filter_polarimetric/` (`VRADH` horizontal radial velocity in m/s)

Key operational details handled by `DwdRadarRepository` and `OdimH5Decoder`:
1. **5-Minute Cycle Bucketing:** A single 5-minute volume scan consists of 10 elevation sweeps (`_00` through `_09`) captured sequentially over ~4 minutes (e.g., `:00:57` through `:04:02`). File timestamps are floored to their 5-minute UTC cycle boundary (`(epochMinutes / 5) * 5`) so all 10 tilts across all regional radar towers align into 13 coherent snapshots (`T-60m` to `LIVE`).
2. **Non-Monotonic Elevation Ordering & Variable Range Bins:** DWD's `vol5minng01` scan strategy starts at `5.5°` (`_00`), steps *down* to `0.5°` (`_05`), and then climbs to `25.0°` (`_09`), while `nbins` shrinks from `720` (`180 km` at low tilts) to `240` (`60 km` at `25°`). `OdimH5Decoder` reads per-sweep `elangle`, `nbins`, `nrays`, `rscale`, `rstart`, `gain`, and `offset`, and sorts decoded sweeps strictly ascending by `elangle`.
3. **North-Aligned Azimuths:** Inspection of `/dataset1/how/startazA` confirms DWD pre-indexes row `0..359` to `0°..359°` true azimuth (`0° = North`, `90° = East`), so shifting by `a1gate` (chronological transmission start ray) must *not* be applied.

### 2.2 Zurich (`ZRH`) Cross-Border Fusion: MeteoSwiss + DWD South
When centered on **Zurich (`47.3769° N, 8.5417° E`)** or a Swiss GPS coordinate:
1. **DWD Southern 3D Triad (`FBG`, `MEM`, `TUR`):**
   * **Feldberg (`FBG`, `47.8736° N, 8.0036° E`, `1,516 m` MSL)** sits only **68 km NW of Zurich**, providing full 10-sweep 3D volumetric reflectivity (`DBZH`) and radial wind velocity (`VRADH`) across Zurich, Basel, Bern, Lucerne, and Northern/Central Switzerland, supplemented by **Memmingen (`MEM`)** and **Türkheim (`TUR`)** to the northeast.
2. **MeteoSwiss Open Government Data (`data.geo.admin.ch`):**
   * Queries `https://data.geo.admin.ch/api/stac/v1/collections/ch.meteoschweiz.ogd-radar-precip/items/{YYYYMMDD}-ch` for 5-minute `rzcYYDDDHHMM` (`ODIM_H5/V2_4`) Swiss national precipitation composites combining **Albis (`ALB`, 12 km south of Zurich)**, **La Dôle**, **Monte Lema**, **Plaine Morte (`2,937 m`)**, and **Weissfluhjoch (`2,840 m`)**.
   * Converts WGS84 `(lat, lon)` to Swiss `CH1903+ / LV95` meters (`EPSG:2056`) via Swisstopo's official polynomial projection (`SwissLv95Projection`), converts rain rate $R$ (`mm/h`) to `dBZ` via MeteoSwiss's Marshall-Palmer relation ($Z = 316 R^{1.5} \implies \text{dBZ} = 25 + 15 \log_{10} R$), and synthesizes vertical convective columns wherever Alpine ridges shield lower beams from northern radars.

---

## 3. 4/3 Earth-Curvature 3D Voxelization

`RadarVoxelizer` builds a location-centered `160 × 160 × 40` Cartesian grid (`240 × 240 km` horizontally at `1.5 km` pitch; `0.25–16.0 km` altitude at `~400 m` vertical pitch) using inverse spherical projection:

1. For each voxel `(eastM, northM, voxelAltM)` and each radar site `(siteEastM, siteNorthM, siteAltM)`:
   * Ground arc distance $s = \sqrt{\Delta E^2 + \Delta N^2}$ (masking $s < 2000\text{ m}$ to reject near-field radome side-lobe clutter and $s > 180.5\text{ km}$).
   * Effective Earth-curvature + standard atmospheric refraction drop using $R_{\text{eff}} = \frac{4}{3} R_{\text{Earth}} \approx 8,494,667\text{ m}$:
     $$\Delta h = z_{\text{voxel}} - h_{\text{radar}} - \frac{s^2}{2 R_{\text{eff}}}$$
   * Slant range $r = \sqrt{s^2 + \Delta h^2}$ and beam elevation $\alpha = \arctan2(\Delta h, s)$.
2. Linearly interpolates between bracketing elevation sweeps $\alpha_k \le \alpha \le \alpha_{k+1}$ (allowing a $0.65^\circ$ half-beamwidth margin below the lowest tilt) and takes maximum reflectivity across overlapping radars.
3. Packs each voxel into **2 bytes (`GLES30.GL_RG8`)**:
   * **`R` (`DBZH`):** `0` = clear air; `1..255` maps `-5.0 .. +70.0 dBZ` (`~0.295 dBZ` precision).
   * **`G` (`VRADH`):** `128` = `0.0 m/s`; `1..255` maps `-45.0 .. +45.0 m/s` (`~0.35 m/s` precision).

---

## 4. OpenGL ES 3.0+ Rendering Architecture

### 4.1 Dual Volumetric Raymarching Modes (`JurassicSceneRenderer.kt`)
All 13 `GL_RG8` 3D textures (`13 × 2.05 MB = 26.6 MB VRAM`) remain resident on the GPU. Each frame binds `uVolumeA = tex[t0]` and `uVolumeB = tex[t1]`, evaluating `mix(texA, texB, frac)` for hardware-trilinear + temporally continuous 60–120 FPS animation.

* **Mode 0 — `STYLE: CFD` (Sculpted Cumulonimbus Clouds):**
  * Precomputes a tileable `64 × 64 × 64` `GL_RG8` 3D **Perlin-Worley** noise texture (`CloudNoise3D.kt`) once at startup.
  * Erodes the outer `13 dBZ` transition skin of the radar field with multi-octave 3D cauliflower noise while keeping `>38 dBZ` cores solid.
  * Runs a **4-step directional sun shadow march** per sample, combining optical depth $e^{-\tau_{\text{sun}}}$ with local cloud-density gradient normals, Schneider's Beer–Powder term, and filmic highlight rolloff (`raw / (1 + 0.28 * raw)`).
  * **Inner Severe Core Visibility:** Tracks accumulated outer-deck opacity separately (`outerDeckAlpha` capped around `~68%`) while boosting extinction and internal radiance on `>38 dBZ` voxels—allowing fiery orange, crimson, and violet hail/vortex cores to remain visible inside billowing stormy blue-white clouds.

* **Mode 1 — `STYLE: IRIX` (1993 SGI *EarthWatch* Nested Isosurface Shells):**
  * Detects exact ray level-set crossings `(prevDbz - Tk) * (currDbz - Tk) <= 0` across four nested thresholds (`15`, `29`, `42`, `53 dBZ`) with organic low-frequency lobe displacement.
  * Refines hit positions linearly, computes 3D central-difference surface normals, and shades each translucent hull front-to-back with Blinn-Phong diffuse, hemisphere sky ambient, Fresnel rim, and specular highlights.

### 4.2 3D DEM + Satellite Terrain & Projected Cloud Shadows
* `TerrainRepository` stitches Zoom-7 Terrarium DEM tiles (`97 × 97` vertex mesh) and reprojects Zoom-9 true-color satellite tiles (`ArcGIS World Imagery` with `ESA Sentinel-2 Cloudless` fallback) into a `1024 × 1024` local kilometer-aligned `GL_TEXTURE_2D` with trilinear mipmaps.
* Adaptive relief scaling normalizes terrain vertical span (`16×` boost on Brandenburg's `~250 m` glacial relief vs. `~2.1×` on Switzerland's `3,400 m` Alpine relief) so Alpine peaks look dramatic without clipping into mid-level radar echoes.
* `TERRAIN_FS` marches 4 shadow samples along the sun vector through `uVolumeA/B`, projecting moving 3D storm shadows directly onto the satellite terrain.

---

## 5. Zero-Leak Memory & Concurrency Design

Processing 390–780 compressed HDF5 files and 13 multi-megabyte 3D voxel grids on mobile hardware requires strict memory discipline:

1. **In-Memory HDF5 Decoding (`HdfFile.fromBytes`):** Avoids `HdfFile(Path)` / `FileChannel.map`, which creates hundreds of `MappedByteBuffer` (`mmap`) regions that Java NIO does not unmap on `close()`. Concurrent HDF5 decoding is bounded via `Semaphore(2)` so peak transient decode heap stays `< 3 MB`.
2. **Single Reusable Native Upload Buffer:** `JurassicSceneRenderer` reuses **one** `2.05 MB` direct `ByteBuffer` (`voxelUploadScratchBuf`) across all `glTexImage3D` calls instead of allocating `26.7 MB` of off-heap `DirectByteBuffer`s per load.
3. **Zero Heap Retention of Uploaded Voxel Arrays:** Once `pendingFrames.getAndSet(null)` uploads the 13 `VoxelFrame`s into GPU VRAM, `WeatherViewModel` retains only 64-byte `VoxelFrameMeta` summaries (`< 1 KB` total). Disk-backed `.vxl` files handle DVR archiving and rare EGL context restores.
4. **Strict Coroutine Cancellation Propagation:** Every network and synthesis coroutine explicitly rethrows `CancellationException` so rapid location/mode switching never spawns overlapping background generators.
5. **GL-Thread Playback Clock & Isolated Scrubber Flow:** 60–120 FPS frame interpolation runs directly on the GL render thread (`SystemClock.elapsedRealtime()`), while Compose observes a dedicated `6 Hz` `timelinePosition` `StateFlow` isolated to `DopplerTimelineRow`—keeping full-HUD recompositions at **0/sec** between 5-minute boundaries.

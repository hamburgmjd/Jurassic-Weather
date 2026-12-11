# Jurassic Weather — Technical Design Document

**Target Platform:** Samsung Galaxy Z Fold 8 (Android, 1 TB Storage, OpenGL ES 3.0+)  
**Regions & Radar Sources:**
* **Berlin (`BER`):** DWD Open Data 3D Volume Radar (`sweep_vol_z` + `sweep_vol_v`: `pro`, `umd`, `drs`)
* **Zurich (`ZRH`):** MeteoSwiss Open Data (`data.geo.admin.ch` `RZC` Albis + Rad4Alp) fused with DWD Southern 3D Volume Radar (`fbg`, `mem`, `tur`)
* **Live `GPS`:** Dynamic user position automatically routed to the nearest regional radar network

---

## 1. Overview & Visual Design

**Jurassic Weather** renders real-time, 60-minute volumetric 3D weather radar loops above a 3D DEM and true-color satellite landscape centered on **Berlin**, **Zurich**, or the user's **live GPS position**.

Combining the Silicon Graphics (SGI IRIX) tactical storm monitor from *Jurassic Park* (1993) with modern physically-lit volumetric cloud rendering, the application lets users toggle live between two 3D rendering styles:
* **`STYLE: CFD` (Sculpted Volumetric Storm Clouds):** 3D Perlin-Worley cauliflower cloud erosion, 4-step directional sun self-shadowing, real-time cloud shadows projected onto the satellite terrain, and controlled outer cloud translucency so glowing orange/crimson severe cores remain visible inside.
* **`STYLE: IRIX` (1993 SGI *EarthWatch* Shells):** Four nested, Blinn-Phong-lit 3D `dBZ` isosurface hulls (`15`, `29`, `42`, `53 dBZ`).

---

## 2. System Architecture & Data Pipeline

```mermaid
flowchart LR
    DWD["DWD 3D HDF5 (BER: pro/umd/drs | ZRH: fbg/mem/tur)"] --> Fetch["Streaming Parallel Fetcher"]
    MCH["MeteoSwiss STAC HDF5 (ZRH: Albis + Rad4Alp)"] --> Fetch
    Fetch --> Cache["1 TB Storage (Ring Buffer + Storm DVR)"]
    Cache --> HDF["In-Memory jhdf Polar/Grid Decoder"]
    HDF --> Vox["4/3 Earth-Curvature 3D Voxelizer (160x160x40 RG8)"]
    GPS["GPS / BER / ZRH + Cached DEM & Z9 Satellite"] --> GL["GLES 3.0+ 3D Terrain & Dual Cloud Raymarcher"]
    Vox --> GL
```

### Bandwidth, Memory & 1 TB Storage Budget

| Resource | Specification | Footprint |
| :--- | :--- | :--- |
| **60-Min Radar Window** | 13 frames (`5 min` step) × regional 3D sweeps (+ MeteoSwiss `RZC` in `ZRH`) | **23–95 MB** initial fetch (`2–7 MB` / 5 min update) |
| **GPU 3D Voxel Textures** | `160 × 160 × 40` (`GL_RG8`: `DBZH` + `VRADH`, `240 × 240 × 16 km`) × 13 frames | **26.6 MB VRAM** (all 13 frames GPU-resident) |
| **JVM Heap Retention** | Single `2.05 MB` scratch upload buffer + 64-byte `VoxelFrameMeta` summaries | **`~52–66 MB` Java Heap** (flat across repeated loads) |
| **Terrain & Satellite** | Cached Zoom-7 Terrarium DEM + Zoom-9 true-color satellite mosaic (`1024²`) | **~2–5 MB / region** persistent local cache |
| **Storm DVR Archive** | Permanent 1-tap local recording of 60-minute 3D storm volumes on 1 TB storage | **~27 MB / 60-min sequence** saved offline |

---

## 3. 3D Rendering & Foldable UX

* **Adaptive Terrain Relief:** Scales DEM elevation relief automatically so Brandenburg's gentle glacial valleys (`30–200 m`) and Switzerland's high Alps (`400–3,600 m`) both render proportionally beneath the `0.25–16 km` atmospheric volume, overlaid with regional rivers, lakes, rings, and radar beacons.
* **Samsung Galaxy Z Fold 8 Postures:** Seamless posture transitions (`configChanges` + `WindowInfoTracker`) across **Unfolded 8" Tablet View**, **90° Tabletop Flex Mode**, and **21:9 Cover Screen**.
* **Controls:**
  * **Top Bar:** **`[ GPS | BER | ZRH ]`** location selector and **`[ LIVE | JP CYCLONE ]`** mode selector.
  * **Left Rail:** Smoothly animated camera presets (**`ISO`**, **`TOP`**, **`LOW 3D`**, **`SOUTH`**, **`WEST`**) + **`SAVE TO 1TB DVR`**.
  * **Bottom Deck:** 60-minute Doppler playback scrubber (`PLAY/PAUSE`, `1×/2×/4×`), **`STYLE: CFD / IRIX`** toggle, **`VEL V: ON / OFF`** (`sweep_vol_v`) velocity toggle, and three real-time sliders: **`dBZ CUTOFF`**, **`3D Z-SCALE`**, and **`SAT BRIGHT` (`0%–150%`)**.

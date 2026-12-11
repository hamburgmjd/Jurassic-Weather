package de.jurassicweather.geo

import kotlin.math.*

data class LatLon(
    val lat: Double,
    val lon: Double
) {
    /**
     * Converts geographic coordinate to local East-North-Up km offset relative to [origin].
     * X = East (km), Y = North (km).
     */
    fun toLocalKm(origin: LatLon): Pair<Float, Float> {
        val degToKmLat = 111.132
        val degToKmLon = 111.320 * cos(Math.toRadians(origin.lat))
        val eastKm = ((lon - origin.lon) * degToKmLon).toFloat()
        val northKm = ((lat - origin.lat) * degToKmLat).toFloat()
        return eastKm to northKm
    }

    fun distanceKmTo(other: LatLon): Double {
        val r = 6371.0
        val dLat = Math.toRadians(other.lat - lat)
        val dLon = Math.toRadians(other.lon - lon)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat)) * cos(Math.toRadians(other.lat)) * sin(dLon / 2).pow(2)
        return 2.0 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    companion object {
        val BERLIN_CENTER = LatLon(52.5200, 13.4050)
        val ZURICH_CENTER = LatLon(47.3769, 8.5417)

        fun fromLocalKm(origin: LatLon, eastKm: Float, northKm: Float): LatLon {
            val degToKmLat = 111.132
            val degToKmLon = 111.320 * cos(Math.toRadians(origin.lat))
            return LatLon(
                lat = origin.lat + northKm / degToKmLat,
                lon = origin.lon + eastKm / degToKmLon
            )
        }
    }
}

enum class RadarRegion {
    BERLIN_GERMANY,
    ZURICH_SWITZERLAND
}

enum class LocationPreset(val shortLabel: String) {
    GPS("GPS"),
    BER("BER"),
    ZRH("ZRH")
}

enum class RadarSite(
    val code: String,
    val displayName: String,
    val wmoId: String,
    val location: LatLon,
    val antennaAltMeters: Float,
    val region: RadarRegion,
    val isDwd3dSweepSite: Boolean = true
) {
    // Berlin / Eastern Germany DWD 3D Volume Triad
    PRO("pro", "PRÖTZEL", "10392", LatLon(52.6486, 13.8583), 193f, RadarRegion.BERLIN_GERMANY),
    UMD("umd", "UMMENDORF", "10356", LatLon(52.1601, 11.1761), 185f, RadarRegion.BERLIN_GERMANY),
    DRS("drs", "DRESDEN", "10488", LatLon(51.1246, 13.7686), 263f, RadarRegion.BERLIN_GERMANY),

    // Zurich / Switzerland MeteoSwiss Rad4Alp Core + DWD Southern 3D Volume Triad
    ALB("alb", "ALBIS (MCH)", "06699", LatLon(47.2843, 8.5120), 938f, RadarRegion.ZURICH_SWITZERLAND, isDwd3dSweepSite = false),
    FBG("fbg", "FELDBERG", "10908", LatLon(47.8736, 8.0036), 1516f, RadarRegion.ZURICH_SWITZERLAND),
    MEM("mem", "MEMMINGEN", "10950", LatLon(48.0421, 10.2192), 724f, RadarRegion.ZURICH_SWITZERLAND),
    TUR("tur", "TÜRKHEIM", "10832", LatLon(48.5853, 9.7828), 767f, RadarRegion.ZURICH_SWITZERLAND);

    companion object {
        fun sitesForRegion(region: RadarRegion): List<RadarSite> =
            entries.filter { it.region == region }

        fun dwd3dSitesForRegion(region: RadarRegion): List<RadarSite> =
            entries.filter { it.region == region && it.isDwd3dSweepSite }

        fun regionForCoordinate(coord: LatLon): RadarRegion {
            val dBer = coord.distanceKmTo(LatLon.BERLIN_CENTER)
            val dZrh = coord.distanceKmTo(LatLon.ZURICH_CENTER)
            return if (dZrh < dBer) RadarRegion.ZURICH_SWITZERLAND else RadarRegion.BERLIN_GERMANY
        }
    }
}

/**
 * Official Swisstopo WGS84 (degrees) -> Swiss CH1903+ / LV95 (meters) projection,
 * used to sample MeteoSwiss ODIM_H5 radar grids (1 km posting) with <50 m accuracy.
 */
object SwissLv95Projection {
    // MeteoSwiss RZC 710x640 grid bounds in CH1903+ / LV95 meters (1000 m per pixel)
    const val RZC_ORIGIN_EAST_M = 2_255_000.0
    const val RZC_TOP_NORTH_M = 1_480_000.0
    const val RZC_PIXEL_SIZE_M = 1_000.0

    fun wgs84ToLv95(latDeg: Double, lonDeg: Double): Pair<Double, Double> {
        val phiAux = (latDeg * 3600.0 - 169028.66) / 10000.0
        val lamAux = (lonDeg * 3600.0 - 26782.5) / 10000.0

        val phi2 = phiAux * phiAux
        val phi3 = phi2 * phiAux
        val lam2 = lamAux * lamAux
        val lam3 = lam2 * lamAux

        val east = 2600072.37 +
            211455.93 * lamAux -
            10938.51 * lamAux * phiAux -
            0.36 * lamAux * phi2 -
            44.54 * lam3

        val north = 1200147.07 +
            308807.95 * phiAux +
            3745.25 * lam2 +
            76.63 * phi2 -
            194.56 * lam2 * phiAux +
            119.79 * phi3

        return east to north
    }
}

enum class VectorLayerKind {
    WATERWAY,
    LAKE,
    TRANSIT_RING,
    HIGHWAY_RING,
    BORDER
}

data class GeoPolyline(
    val name: String,
    val kind: VectorLayerKind,
    val points: List<LatLon>,
    val closed: Boolean = false
)

/**
 * Authentic geographic polylines for BOTH Berlin/Brandenburg AND Zurich/Switzerland
 * so switching between BER, ZRH, and GPS renders crisp local rivers, lakes, and transit rings.
 */
object RegionalVectorAtlas {

    val polylines: List<GeoPolyline> = listOf(
        // ==================== BERLIN & BRANDENBURG ====================
        GeoPolyline(
            name = "Spree",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(51.758, 14.334),
                LatLon(51.892, 14.053),
                LatLon(52.070, 13.945),
                LatLon(52.226, 14.072),
                LatLon(52.356, 14.062),
                LatLon(52.392, 13.805),
                LatLon(52.444, 13.655),
                LatLon(52.446, 13.575),
                LatLon(52.492, 13.485),
                LatLon(52.515, 13.406),
                LatLon(52.521, 13.370),
                LatLon(52.519, 13.302),
                LatLon(52.535, 13.208)
            )
        ),
        GeoPolyline(
            name = "Havel",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(52.955, 13.290),
                LatLon(52.754, 13.242),
                LatLon(52.618, 13.222),
                LatLon(52.568, 13.235),
                LatLon(52.535, 13.208),
                LatLon(52.456, 13.180),
                LatLon(52.422, 13.145),
                LatLon(52.392, 13.065),
                LatLon(52.378, 12.942),
                LatLon(52.411, 12.553),
                LatLon(52.604, 12.333),
                LatLon(52.825, 12.085)
            )
        ),
        GeoPolyline(
            name = "Oder",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(52.055, 14.715),
                LatLon(52.347, 14.555),
                LatLon(52.585, 14.620),
                LatLon(52.790, 14.170),
                LatLon(53.040, 14.300),
                LatLon(53.320, 14.450)
            )
        ),
        GeoPolyline(
            name = "Elbe",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(51.560, 13.005),
                LatLon(51.862, 12.646),
                LatLon(51.885, 12.240),
                LatLon(52.125, 11.638),
                LatLon(52.440, 11.980),
                LatLon(52.850, 11.960),
                LatLon(53.010, 11.720)
            )
        ),
        GeoPolyline(
            name = "Müggelsee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(52.452, 13.615),
                LatLon(52.454, 13.668),
                LatLon(52.435, 13.682),
                LatLon(52.427, 13.642),
                LatLon(52.436, 13.610)
            )
        ),
        GeoPolyline(
            name = "Wannsee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(52.442, 13.166),
                LatLon(52.435, 13.185),
                LatLon(52.415, 13.175),
                LatLon(52.419, 13.155)
            )
        ),
        GeoPolyline(
            name = "Schwielowsee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(52.345, 12.942),
                LatLon(52.340, 12.978),
                LatLon(52.302, 12.950),
                LatLon(52.312, 12.918)
            )
        ),
        GeoPolyline(
            name = "Berlin Ringbahn",
            kind = VectorLayerKind.TRANSIT_RING,
            closed = true,
            points = listOf(
                LatLon(52.549, 13.388),
                LatLon(52.540, 13.441),
                LatLon(52.503, 13.469),
                LatLon(52.476, 13.442),
                LatLon(52.470, 13.385),
                LatLon(52.478, 13.352),
                LatLon(52.495, 13.284),
                LatLon(52.536, 13.328),
                LatLon(52.548, 13.356)
            )
        ),
        GeoPolyline(
            name = "A10 Berliner Ring",
            kind = VectorLayerKind.HIGHWAY_RING,
            closed = true,
            points = listOf(
                LatLon(52.712, 13.315),
                LatLon(52.708, 13.562),
                LatLon(52.565, 13.792),
                LatLon(52.352, 13.760),
                LatLon(52.312, 13.452),
                LatLon(52.305, 13.105),
                LatLon(52.318, 12.910),
                LatLon(52.538, 12.968),
                LatLon(52.692, 13.095)
            )
        ),

        // ==================== ZURICH & SWITZERLAND ====================
        // Lake Zurich (Zürichsee + Obersee)
        GeoPolyline(
            name = "Zürichsee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(47.366, 8.541), // Zürich Bürkliplatz
                LatLon(47.315, 8.580), // Küsnacht / Erlenbach
                LatLon(47.258, 8.694), // Meilen / Männedorf
                LatLon(47.224, 8.818), // Rapperswil
                LatLon(47.216, 8.932), // Schmerikon (Obersee)
                LatLon(47.194, 8.895), // Lachen
                LatLon(47.202, 8.778), // Pfäffikon SZ
                LatLon(47.232, 8.672), // Wädenswil
                LatLon(47.292, 8.562), // Thalwil
                LatLon(47.345, 8.532)  // Wollishofen
            )
        ),
        // Lake Constance (Bodensee)
        GeoPolyline(
            name = "Bodensee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(47.662, 9.178), // Konstanz
                LatLon(47.765, 9.160), // Überlingen
                LatLon(47.658, 9.480), // Friedrichshafen
                LatLon(47.548, 9.685), // Lindau / Bregenz
                LatLon(47.482, 9.555), // Rorschach
                LatLon(47.558, 9.375), // Romanshorn
                LatLon(47.648, 9.210)  // Kreuzlingen
            )
        ),
        // Lake Lucerne (Vierwaldstättersee)
        GeoPolyline(
            name = "Vierwaldstättersee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(47.050, 8.312), // Luzern
                LatLon(47.080, 8.435), // Küssnacht
                LatLon(47.005, 8.485), // Vitznau
                LatLon(46.988, 8.605), // Brunnen
                LatLon(46.895, 8.618), // Flüelen
                LatLon(46.972, 8.425), // Beckenried
                LatLon(47.005, 8.335)  // Hergiswil
            )
        ),
        // Lake Zug (Zugersee)
        GeoPolyline(
            name = "Zugersee",
            kind = VectorLayerKind.LAKE,
            closed = true,
            points = listOf(
                LatLon(47.175, 8.512), // Zug
                LatLon(47.105, 8.528), // Walchwil
                LatLon(47.065, 8.522), // Arth
                LatLon(47.122, 8.478), // Immensee
                LatLon(47.178, 8.468)  // Cham
            )
        ),
        // River Limmat -> Aare -> Rhine
        GeoPolyline(
            name = "Limmat",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(47.367, 8.542), // Zürich Bellevue
                LatLon(47.392, 8.512), // Höngg
                LatLon(47.420, 8.400), // Dietikon
                LatLon(47.475, 8.308), // Baden
                LatLon(47.502, 8.236)  // Turgi / Aare confluence
            )
        ),
        // River Rhine (Bodensee -> Schaffhausen -> Zurzach -> Basel -> Upper Rhine)
        GeoPolyline(
            name = "Rhein",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(47.665, 9.172), // Konstanz
                LatLon(47.658, 8.858), // Stein am Rhein
                LatLon(47.692, 8.634), // Schaffhausen / Rheinfall
                LatLon(47.578, 8.472), // Eglisau
                LatLon(47.588, 8.292), // Bad Zurzach
                LatLon(47.608, 8.218), // Koblenz (Aare confluence)
                LatLon(47.558, 7.952), // Bad Säckingen
                LatLon(47.548, 7.655), // Rheinfelden
                LatLon(47.560, 7.588), // Basel
                LatLon(47.820, 7.540)  // Upper Rhine North
            )
        ),
        // River Aare (Lake Thun / Bern -> Biel -> Olten -> Brugg -> Koblenz)
        GeoPolyline(
            name = "Aare",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(46.755, 7.628), // Thun
                LatLon(46.948, 7.447), // Bern
                LatLon(47.135, 7.245), // Biel
                LatLon(47.208, 7.538), // Solothurn
                LatLon(47.350, 7.904), // Olten
                LatLon(47.392, 8.045), // Aarau
                LatLon(47.485, 8.208), // Brugg
                LatLon(47.608, 8.218)  // Koblenz (Rhine confluence)
            )
        ),
        // River Reuss (Gotthard/Flüelen -> Luzern -> Bremgarten -> Turgi)
        GeoPolyline(
            name = "Reuss",
            kind = VectorLayerKind.WATERWAY,
            points = listOf(
                LatLon(47.052, 8.305), // Luzern outflow
                LatLon(47.162, 8.395), // Gisikon
                LatLon(47.351, 8.341), // Bremgarten
                LatLon(47.442, 8.268), // Mellingen
                LatLon(47.498, 8.236)  // Windisch / Aare confluence
            )
        ),
        // Zürich Inner City & Airport Ring (Zürich City + Gubrist/Uetliberg A1/A3/A4 Ring)
        GeoPolyline(
            name = "Zürich City Ring",
            kind = VectorLayerKind.TRANSIT_RING,
            closed = true,
            points = listOf(
                LatLon(47.412, 8.544), // Oerlikon
                LatLon(47.394, 8.596), // Wallisellen / Stettbach
                LatLon(47.358, 8.562), // Tiefenbrunnen
                LatLon(47.338, 8.522), // Wollishofen / Brunau
                LatLon(47.368, 8.486), // Uetliberg / Triemli
                LatLon(47.392, 8.484), // Altstetten
                LatLon(47.428, 8.498)  // Affoltern / Gubrist
            )
        ),
        // Greater Zurich Metropolitan Belt (Winterthur - Kloten ZRH - Baden - Zug - Rapperswil)
        GeoPolyline(
            name = "Greater Zürich Metro Ring",
            kind = VectorLayerKind.HIGHWAY_RING,
            closed = true,
            points = listOf(
                LatLon(47.458, 8.555), // ZRH Airport Kloten
                LatLon(47.500, 8.724), // Winterthur
                LatLon(47.345, 8.795), // Wetzikon / Uster
                LatLon(47.224, 8.818), // Rapperswil
                LatLon(47.175, 8.515), // Zug
                LatLon(47.352, 8.342), // Bremgarten
                LatLon(47.473, 8.308), // Baden
                LatLon(47.445, 8.435)  // Regensdorf
            )
        )
    )
}

package com.toothless.collar

/**
 * One named area drawn on the map page, with its own timing and alerts.
 * Alert levels are ntfy priorities: 0 = no alert, 2 = quiet, 3 = normal, 4 = high, 5 = urgent.
 */
data class ZoneDef(
    val id: String,
    val name: String,
    val polygon: Polygon,
    val gpsSec: Int,      // GPS reading interval while he's in this zone
    val uploadSec: Int,   // how often stored readings are sent to the map while he's in this zone
    val alertEnter: Int,
    val alertExit: Int,
)

/** A daily time range in minutes after midnight (watch's clock). May wrap past midnight, e.g. 21:00–07:00. */
data class TimeWindow(val startMin: Int, val endMin: Int) {
    fun contains(minuteOfDay: Int): Boolean = when {
        startMin == endMin -> false
        startMin < endMin -> minuteOfDay in startMin until endMin
        else -> minuteOfDay >= startMin || minuteOfDay < endMin
    }

    companion object {
        /** `{start: "HH:MM", end: "HH:MM"}` from Firestore. */
        fun parse(raw: Any?): TimeWindow? {
            val m = raw as? Map<*, *> ?: return null
            val s = hhmm(m["start"]) ?: return null
            val e = hhmm(m["end"]) ?: return null
            return if (s == e) null else TimeWindow(s, e)
        }

        private fun hhmm(v: Any?): Int? {
            val parts = (v as? String)?.trim()?.split(":") ?: return null
            if (parts.size != 2) return null
            val h = parts[0].toIntOrNull() ?: return null
            val m = parts[1].toIntOrNull() ?: return null
            return if (h in 0..23 && m in 0..59) h * 60 + m else null
        }

        fun format(min: Int) = "%02d:%02d".format(min / 60, min % 60)
    }
}

/**
 * Settings and zones, edited on the map page and stored in Firestore at config/collar.
 * Defaults here must match DEFAULTS / ZONE_DEFAULTS in firebase/web/app.js.
 */
data class CollarConfig(
    val zones: List<ZoneDef> = emptyList(),
    val catName: String = BuildConfig.CAT_NAME.ifBlank { "Toothless" },

    // Timing when he's outside every zone ("Everywhere else" on the map page)
    val outsideGpsSec: Int = 180,
    val outsideUploadSec: Int = 1800,

    // GPS accuracy: keep GPS on this long per reading and use the most accurate position (0 = just
    // take the first one), stopping early once it's at least this good.
    val settleSec: Int = 20,
    val goodAccuracyM: Double = 8.0,

    // Detection
    val fastIntervalSec: Int = 30,    // confirming a change, just started moving, or (if edgeBoost) near an edge
    // Speed up near zone edges. Off by default: with small zones and ±10–15 m GPS error, most of a
    // zone counts as "near an edge", which overrode the zone's own GPS time almost all the time.
    val edgeBoost: Boolean = false,
    val edgeBufferM: Double = 20.0,
    val maxAccuracyM: Double = 35.0,
    val confirmFixes: Int = 2,
    val motionBoost: Boolean = true,
    // Also upload right away when the zone changes (the radio is already awake for the alert).
    val uploadOnZoneChange: Boolean = true,

    // Alerts
    val ntfyServer: String = "https://ntfy.sh",
    val ntfyTopic: String = BuildConfig.NTFY_TOPIC,

    // Optional beacon: a strong hit means "in this zone" without GPS
    val beaconAddress: String = "",
    val beaconRssi: Int = -75,
    val beaconZone: String = "house",

    // Schedule. Night timing replaces every zone's; off times stop monitoring entirely.
    val nightEnabled: Boolean = false,
    val night: TimeWindow = TimeWindow(21 * 60, 7 * 60),
    val nightGpsSec: Int = 600,
    val nightUploadSec: Int = 3600,
    val nightAlerts: String = "same",   // same | quiet | off
    val offTimes: List<TimeWindow> = emptyList(),
    val pauseWhileCharging: Boolean = false,
) {
    fun zone(id: String?): ZoneDef? = zones.firstOrNull { it.id == id }

    companion object {
        const val OUTSIDE = "O"
        const val UNKNOWN = "?"

        fun from(data: Map<String, Any?>?): CollarConfig {
            val def = CollarConfig()
            val d: Map<String, Any?> = data ?: return def

            fun num(m: Map<*, *>, k: String) = (m[k] as? Number)
            fun int(k: String, fallback: Int) = num(d, k)?.toInt()?.takeIf { it > 0 } ?: fallback
            fun dbl(k: String, fallback: Double) = num(d, k)?.toDouble()?.takeIf { it > 0 } ?: fallback
            fun bool(k: String, fallback: Boolean) = d[k] as? Boolean ?: fallback
            fun str(k: String, fallback: String) = (d[k] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
            fun poly(raw: Any?): Polygon? {
                val list = raw as? List<*> ?: return null
                val pts = list.mapNotNull { item ->
                    val m = item as? Map<*, *> ?: return@mapNotNull null
                    val lat = (m["lat"] as? Number)?.toDouble()
                    val lng = (m["lng"] as? Number)?.toDouble()
                    if (lat != null && lng != null) LatLng(lat, lng) else null
                }
                return if (pts.size >= 3) Polygon(pts) else null
            }
            fun level(v: Any?, fallback: Int) = ((v as? Number)?.toInt() ?: fallback).coerceIn(0, 5)

            val zones = if (d["zones"] is List<*>) {
                (d["zones"] as List<*>).mapNotNull { item ->
                    val m = item as? Map<*, *> ?: return@mapNotNull null
                    val id = (m["id"] as? String)?.takeIf { it.isNotBlank() && it != OUTSIDE && it != UNKNOWN }
                        ?: return@mapNotNull null
                    val polygon = poly(m["points"]) ?: return@mapNotNull null
                    ZoneDef(
                        id = id,
                        name = (m["name"] as? String)?.trim()?.ifEmpty { null } ?: "Zone",
                        polygon = polygon,
                        gpsSec = (num(m, "gpsSec")?.toInt() ?: 300).coerceAtLeast(10),
                        uploadSec = (num(m, "uploadSec")?.toInt() ?: 1800).coerceAtLeast(60),
                        alertEnter = level(m["alertEnter"], 3),
                        alertExit = level(m["alertExit"], 0),
                    )
                }
            } else {
                legacyZones(d, ::poly)
            }

            return CollarConfig(
                zones = zones,
                catName = str("catName", def.catName),
                outsideGpsSec = int("outsideGpsSec", int("awayIntervalSec", def.outsideGpsSec)).coerceAtLeast(10),
                outsideUploadSec = int("outsideUploadSec", int("uploadIntervalSec", def.outsideUploadSec)).coerceAtLeast(60),
                settleSec = (num(d, "settleSec")?.toInt() ?: def.settleSec).coerceIn(0, 60),
                goodAccuracyM = dbl("goodAccuracyM", def.goodAccuracyM),
                fastIntervalSec = int("fastIntervalSec", def.fastIntervalSec).coerceAtLeast(5),
                edgeBoost = bool("edgeBoost", def.edgeBoost),
                edgeBufferM = dbl("edgeBufferM", def.edgeBufferM),
                maxAccuracyM = dbl("maxAccuracyM", def.maxAccuracyM),
                confirmFixes = int("confirmFixes", def.confirmFixes).coerceIn(1, 10),
                motionBoost = bool("motionBoost", def.motionBoost),
                uploadOnZoneChange = bool("uploadOnZoneChange", def.uploadOnZoneChange),
                ntfyServer = str("ntfyServer", def.ntfyServer),
                ntfyTopic = str("ntfyTopic", def.ntfyTopic),
                beaconAddress = (d["beaconAddress"] as? String)?.trim().orEmpty(),
                beaconRssi = (d["beaconRssi"] as? Number)?.toInt() ?: def.beaconRssi,
                beaconZone = str("beaconZone", def.beaconZone),
                nightEnabled = bool("nightEnabled", def.nightEnabled),
                night = TimeWindow.parse(d["night"]) ?: def.night,
                nightGpsSec = int("nightGpsSec", def.nightGpsSec).coerceAtLeast(10),
                nightUploadSec = int("nightUploadSec", def.nightUploadSec).coerceAtLeast(60),
                nightAlerts = str("nightAlerts", def.nightAlerts).takeIf { it in setOf("same", "quiet", "off") } ?: def.nightAlerts,
                offTimes = (d["offTimes"] as? List<*>)?.mapNotNull { TimeWindow.parse(it) } ?: emptyList(),
                pauseWhileCharging = bool("pauseWhileCharging", def.pauseWhileCharging),
            )
        }

        /** Old format (before named zones): fixed `barn` and `house` polygons with global timings. */
        private fun legacyZones(d: Map<String, Any?>, poly: (Any?) -> Polygon?): List<ZoneDef> {
            fun sec(k: String, fallback: Int) = ((d[k] as? Number)?.toInt()?.takeIf { it > 0 } ?: fallback)
            val upload = sec("uploadIntervalSec", 1800).coerceAtLeast(60)
            val out = mutableListOf<ZoneDef>()
            poly(d["barn"])?.let {
                out += ZoneDef("barn", "Barn", it, sec("slowIntervalSec", 300).coerceAtLeast(10), upload, alertEnter = 2, alertExit = 4)
            }
            poly(d["house"])?.let {
                out += ZoneDef("house", "House", it, sec("awayIntervalSec", 60).coerceAtLeast(10), upload, alertEnter = 4, alertExit = 3)
            }
            return out
        }
    }
}

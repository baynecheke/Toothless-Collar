package com.toothless.collar

import kotlin.math.cos
import kotlin.math.hypot

data class LatLng(val lat: Double, val lng: Double)

/**
 * A zone drawn on the map page. Math is done in a flat local projection in metres,
 * which is very accurate for areas a few hundred metres across.
 */
class Polygon(val points: List<LatLng>) {
    init {
        require(points.size >= 3) { "A zone needs at least 3 points" }
    }

    private val refLat = points.map { it.lat }.average()
    private val refLng = points.map { it.lng }.average()
    private val metresPerDegLat = 111_320.0
    private val metresPerDegLng = 111_320.0 * cos(Math.toRadians(refLat))
    private val xs = DoubleArray(points.size) { (points[it].lng - refLng) * metresPerDegLng }
    private val ys = DoubleArray(points.size) { (points[it].lat - refLat) * metresPerDegLat }

    /** Area in square metres (shoelace formula). Used to let the smaller zone win where zones overlap. */
    val area: Double by lazy {
        var s = 0.0
        for (i in xs.indices) {
            val j = (i + 1) % xs.size
            s += xs[i] * ys[j] - xs[j] * ys[i]
        }
        kotlin.math.abs(s) / 2
    }

    private fun x(p: LatLng) = (p.lng - refLng) * metresPerDegLng
    private fun y(p: LatLng) = (p.lat - refLat) * metresPerDegLat

    /** Ray-casting point-in-polygon test. */
    fun contains(p: LatLng): Boolean {
        val px = x(p)
        val py = y(p)
        var inside = false
        var j = xs.size - 1
        for (i in xs.indices) {
            val crosses = (ys[i] > py) != (ys[j] > py) &&
                px < (xs[j] - xs[i]) * (py - ys[i]) / (ys[j] - ys[i]) + xs[i]
            if (crosses) inside = !inside
            j = i
        }
        return inside
    }

    /** Distance in metres from p to the nearest edge of the zone (inside or outside). */
    fun distanceToEdge(p: LatLng): Double {
        val px = x(p)
        val py = y(p)
        var best = Double.MAX_VALUE
        for (i in xs.indices) {
            val ax = xs[i]
            val ay = ys[i]
            val bx = xs[(i + 1) % xs.size]
            val by = ys[(i + 1) % ys.size]
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0.0, 1.0)
            val d = hypot(px - (ax + t * dx), py - (ay + t * dy))
            if (d < best) best = d
        }
        return best
    }
}

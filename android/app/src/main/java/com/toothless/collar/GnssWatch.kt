package com.toothless.collar

import android.annotation.SuppressLint
import android.location.GnssStatus
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executor

/**
 * Satellite counts and signal strength while GPS is on, for the debug info on each reading.
 * (The "satellites" extra on GPS locations stays 0 unless some app listens for satellite status.)
 * Costs nothing when GPS is off: Android only reports status while GPS is running.
 */
class GnssWatch(private val locationManager: LocationManager) : GnssStatus.Callback() {

    /** [used] satellites in the fix, [inView] heard at all, [signal] mean dB-Hz of the 4 strongest used (or heard). */
    data class Snapshot(val used: Int, val inView: Int, val signal: Int, val atMs: Long)

    @Volatile
    private var last: Snapshot? = null
    private var registered = false

    @SuppressLint("MissingPermission") // CollarService checks location permission first
    fun start(executor: Executor) {
        if (registered) return
        registered = runCatching { locationManager.registerGnssStatusCallback(executor, this) }
            .onFailure { Log.w("GnssWatch", "couldn't watch satellites", it) }
            .getOrDefault(false)
    }

    fun stop() {
        if (registered) locationManager.unregisterGnssStatusCallback(this)
        registered = false
    }

    /** The latest status if it's at most [maxAgeMs] old (i.e. from around the reading). */
    fun recent(maxAgeMs: Long = 15_000L): Snapshot? =
        last?.takeIf { SystemClock.elapsedRealtime() - it.atMs <= maxAgeMs }

    override fun onSatelliteStatusChanged(status: GnssStatus) {
        val n = status.satelliteCount
        val used = (0 until n).filter { status.usedInFix(it) }.map { status.getCn0DbHz(it) }
        val heard = (0 until n).map { status.getCn0DbHz(it) }.filter { it > 0f }
        val pool = used.ifEmpty { heard }
        val signal = pool.sortedDescending().take(4).takeIf { it.isNotEmpty() }?.average()?.toInt() ?: 0
        last = Snapshot(used.size, heard.size, signal, SystemClock.elapsedRealtime())
    }
}

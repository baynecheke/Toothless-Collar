package com.toothless.collar

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * One GPS reading. When the GPS chip wakes from a long interval, its first position is often rough,
 * so this keeps GPS running briefly (a position every second), and reports only the most accurate one.
 * It stops early once a position is accurate enough, so a clear sky costs little extra battery.
 *
 * Runs next to CollarService's regular interval request, which still decides *when* readings happen.
 * All calls must be on the main thread. The caller must hold a wake lock for [maxHoldMs].
 */
class GpsReading(
    private val locationManager: LocationManager,
    first: Location,
    private val settleSec: Int,
    private val goodAccuracyM: Double,
    var forceUpload: Boolean,
    private val onDone: (Result) -> Unit,
) : LocationListener {

    /** What one reading did, for the debug info on the map page. */
    data class Result(
        val best: Location,
        val firstAccM: Double,
        val positions: Int,     // positions considered, including the first
        val heldMs: Long,       // how long GPS was kept on after the first position
        val forceUpload: Boolean,
    )

    companion object {
        private const val TAG = "GpsReading"

        fun accuracyOf(loc: Location): Double = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 999.0

        /** Shorter than this isn't worth a separate burst. */
        private const val MIN_SETTLE_SEC = 3

        /** How long to settle when reading every [intervalSec] s (0 = GPS is off; an on-demand reading). */
        fun settleFor(settleSec: Int, intervalSec: Int): Int {
            val s = if (intervalSec > 0) minOf(settleSec, intervalSec / 2) else settleSec
            return if (s < MIN_SETTLE_SEC) 0 else s
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val firstAcc = accuracyOf(first)
    private var best = first
    private var count = 1
    private var running = false
    private var ended = false
    private val timeout = Runnable { finish() }
    private val startedMs = SystemClock.elapsedRealtime()

    val maxHoldMs: Long get() = (settleSec + 30) * 1000L

    @SuppressLint("MissingPermission") // CollarService checked it before asking for the first fix
    fun start() {
        if (settleSec <= 0 || firstAcc <= goodAccuracyM) {
            finish()
            return
        }
        running = true
        handler.postDelayed(timeout, settleSec * 1000L)
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: Exception) {
            Log.w(TAG, "couldn't keep GPS on; using the first position", e)
            finish()
        }
    }

    /** Android can re-deliver a position we already have; only newer ones count. */
    override fun onLocationChanged(location: Location) {
        if (ended || location.elapsedRealtimeNanos <= newestNs) return
        newestNs = location.elapsedRealtimeNanos
        count++
        if (accuracyOf(location) <= accuracyOf(best)) best = location // ties: the newer one
        if (accuracyOf(best) <= goodAccuracyM) finish()
    }

    /** Newest position seen, even if it wasn't the most accurate. */
    var newestNs: Long = first.elapsedRealtimeNanos
        private set

    /** Stop and report the best position so far. */
    fun finish() {
        if (ended) return
        cancel()
        val heldMs = SystemClock.elapsedRealtime() - startedMs
        Log.i(TAG, "best of $count in ${heldMs / 1000} s: ±%.0f m (first was ±%.0f m)".format(accuracyOf(best), firstAcc))
        onDone(Result(best, firstAcc, count, heldMs, forceUpload))
    }

    /** Stop without reporting anything. */
    fun cancel() {
        ended = true
        handler.removeCallbacks(timeout)
        if (running) locationManager.removeUpdates(this)
        running = false
    }

    override fun onProviderDisabled(provider: String) = finish()
}

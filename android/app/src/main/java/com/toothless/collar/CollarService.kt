package com.toothless.collar

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.toothless.collar.CollarConfig.Companion.OUTSIDE
import com.toothless.collar.CollarConfig.Companion.UNKNOWN
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Runs in the foreground (screen can stay off) and:
 *  - takes watch-GPS readings on a schedule set per zone (faster when a zone change may be happening),
 *    keeping the most accurate position of each reading (see [GpsReading]),
 *  - decides which named zone he's in (or "outside") with accuracy checks and confirmation,
 *  - sends that zone's arrive/leave alerts through ntfy immediately, and
 *  - stores points on the watch and uploads them to Firestore in batches at the zone's upload
 *    interval, picking up new settings at each upload.
 *
 * Uses LocationManager.GPS_PROVIDER on purpose: on Wear OS the fused provider can hand back
 * the PAIRED PHONE's location while the phone is in Bluetooth range — which would put the cat
 * wherever the phone is.
 */
class CollarService : Service(), LocationListener {

    companion object {
        private const val TAG = "CollarService"
        private const val CHANNEL_ID = "collar_status"
        private const val NOTIF_ID = 1
        const val PREFS = "collar"
        const val ACTION_TEST_ALERT = "com.toothless.collar.TEST_ALERT"
        /** Get a GPS fix now, upload everything, and re-read settings (watch button, or adb via CommandReceiver). */
        const val ACTION_SYNC_NOW = "com.toothless.collar.SYNC_NOW"
        /** Alarm: upload on schedule even when GPS can't get a fix (e.g. under the barn roof). */
        private const val ACTION_HEARTBEAT = "com.toothless.collar.HEARTBEAT"
        /** How long "Sync now" waits for a first GPS position. */
        private const val SYNC_GPS_WAIT_MS = 60_000L

        @Volatile
        var statusText: String = "Not running"
            private set

        fun start(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
            ContextCompat.startForegroundService(context, Intent(context, CollarService::class.java))
        }

        fun stop(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
            context.stopService(Intent(context, CollarService::class.java))
        }
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var locationManager: LocationManager
    private lateinit var buffer: PointBuffer
    private lateinit var gnss: GnssWatch
    private lateinit var beacon: BeaconWatcher
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var alarmManager: AlarmManager
    private val heartbeatIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this, 1, Intent(this, CollarService::class.java).setAction(ACTION_HEARTBEAT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private var sensorManager: SensorManager? = null
    private var sigMotion: Sensor? = null
    private val handler = Handler(Looper.getMainLooper())
    private val db: FirebaseFirestore by lazy { FirebaseFirestore.getInstance() }
    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }
    private var started = false

    private var cfg = CollarConfig()
    private var zone: String = UNKNOWN        // a zone id, OUTSIDE, or UNKNOWN
    private var candidate: String = UNKNOWN
    private var candidateCount = 0
    private var gpsSec = 0                    // interval currently requested from the GPS
    private var fastMode = false
    private var reading: GpsReading? = null   // a reading in progress (GPS kept on to settle)
    private var newestFixNs = 0L              // newest position handled; Android may re-deliver old ones
    private var lastFix: Location? = null
    private var lastUploadMs = 0L
    private var fixUploaded = false   // send the first fix right away so the map shows him after a (re)start
    private var signingIn = false
    private var motionUntilMs = 0L
    private var lowBatteryAlerted = false

    // Debugging (Debug box on the map page's Settings tab; also `adb logcat -s CollarDebug`)
    private val startedAtMs = System.currentTimeMillis()
    private var readings = 0
    private var uploads = 0
    private var uploadFails = 0
    private var lastReading: Map<String, Any>? = null
    private var noFixSinceLogged = false   // "no GPS fix for a while" already logged for this stretch
    private var configSummary = ""

    /** Schedule state from the map page's Schedule tab. */
    private enum class Period { DAY, NIGHT, PAUSED }
    private var period = Period.DAY
    private var charging = false

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            charging = intent.action == Intent.ACTION_POWER_CONNECTED
            DebugLog.event(if (charging) "Charger connected" else "Charger disconnected")
            chooseMode()
            refreshStatus()
        }
    }

    private val motionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            if (cfg.motionBoost) {
                motionUntilMs = System.currentTimeMillis() + 60_000L
                chooseMode()
            }
            armMotionSensor() // significant-motion is one-shot; re-arm
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        DebugLog.init(this)
        locationManager = getSystemService(LocationManager::class.java)
        buffer = PointBuffer(this)
        gnss = GnssWatch(locationManager)
        beacon = BeaconWatcher(this) { handler.post { onBeaconSeen() } }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "collar:work")
            .apply { setReferenceCounted(false) }
        alarmManager = getSystemService(AlarmManager::class.java)
        zone = migrateSavedZone(prefs.getString("zone", null))

        createChannel()
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification("Starting…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            DebugLog.event("Couldn't start: ${e.javaClass.simpleName} ${e.message}")
            statusText = "Can't start: grant location permission first"
            stopSelf()
            return
        }
        started = true
        val upMin = SystemClock.elapsedRealtime() / 60_000
        DebugLog.event("Service started, v${BuildConfig.VERSION_NAME} built ${BuildConfig.BUILD_TIME}; " +
            "watch up ${upMin / 60}h${upMin % 60}m; ${buffer.size} unsent points")

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            gnss.start(mainExecutor)
        }

        sensorManager = getSystemService(SensorManager::class.java)
        sigMotion = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        armMotionSensor()

        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        ContextCompat.registerReceiver(
            this, powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        period = currentPeriod()

        signIn()
        chooseMode()
        scheduleHeartbeat()
        refreshStatus()
    }

    /**
     * Uploads normally happen right after a GPS fix. If GPS can't get one (under a roof), or GPS is
     * off for an off time, this alarm still uploads battery + "alive" status and fetches new
     * settings at the current send interval. It also wakes the watch at schedule boundaries (night
     * start/end, off times) so it switches mode on time. Re-armed after every upload.
     */
    private fun scheduleHeartbeat(dueInMs: Long = uploadEverySec() * 1000L) {
        // Inexact alarms may fire up to ~75% of the delay late, so aim at half of the remaining time
        // and re-check when it fires; a few cheap CPU wakeups (no radio) keep things close to on time.
        val target = minOf(dueInMs, msToNextScheduleBoundary())
        val delay = (target / 2).coerceAtLeast(60_000L)
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delay,
            heartbeatIntent,
        )
    }

    private fun onHeartbeat() {
        wakeLock.acquire(60_000L)
        Log.i(TAG, "heartbeat (last fix ${lastFix?.let { (System.currentTimeMillis() - it.time) / 60_000 } ?: "never"} min ago)")
        chooseMode() // picks up night / off-time boundaries
        checkGpsSilence()
        if (!maybeUpload(force = false)) {
            scheduleHeartbeat(lastUploadMs + uploadEverySec() * 1000L - System.currentTimeMillis())
        }
        refreshStatus()
    }

    /** Zone saved by older versions (BARN/AWAY/HOUSE/UNKNOWN) → zone ids. */
    private fun migrateSavedZone(s: String?): String = when (s) {
        null, "UNKNOWN" -> UNKNOWN
        "BARN" -> "barn"
        "HOUSE" -> "house"
        "AWAY" -> OUTSIDE
        else -> s
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TEST_ALERT ->
                alert("Test alert from ${cfg.catName}'s collar", "If you can read this, collar alerts work.", 3, "white_check_mark")
            ACTION_SYNC_NOW -> if (started) syncNow()
            ACTION_HEARTBEAT -> if (started) onHeartbeat()
        }
        return START_STICKY
    }

    /** On-demand check: settings now, upload what's stored now, then a fresh GPS fix and upload it. */
    @SuppressLint("MissingPermission")
    private fun syncNow() {
        DebugLog.event("Sync now requested")
        wakeLock.acquire(SYNC_GPS_WAIT_MS + 30_000L)
        fetchConfig()
        maybeUpload(force = true)
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        if (syncListener != null) return // already waiting for a position
        // Our own wait: getCurrentLocation() is capped at 30 s, too short for a cold GPS.
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) = endSyncWait(location)
            override fun onProviderDisabled(provider: String) = endSyncWait(null)
        }
        syncListener = listener
        handler.postDelayed(syncTimeout, SYNC_GPS_WAIT_MS)
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
    }

    private var syncListener: LocationListener? = null
    private val syncTimeout = Runnable { endSyncWait(null) }

    /** First position for "Sync now" (or null: gave up), then a normal settling reading from it. */
    private fun endSyncWait(loc: Location?) {
        val listener = syncListener ?: return
        syncListener = null
        handler.removeCallbacks(syncTimeout)
        locationManager.removeUpdates(listener)
        if (loc == null) {
            DebugLog.event("Sync now: no GPS fix in ${SYNC_GPS_WAIT_MS / 1000}s")
            updateStatus("Sync: no GPS fix (needs a view of the sky)")
            return
        }
        beginReading(loc, forceUpload = true)
    }

    override fun onDestroy() {
        if (started) {
            syncListener?.let { locationManager.removeUpdates(it) }
            syncListener = null
            handler.removeCallbacks(syncTimeout)
            reading?.finish() // keep what it has so far; may re-request GPS, so before removeUpdates
            locationManager.removeUpdates(this)
            gnss.stop()
            runCatching { unregisterReceiver(powerReceiver) }
            sigMotion?.let { sensorManager?.cancelTriggerSensor(motionListener, it) }
            beacon.stop()
            DebugLog.event("Service stopped")
            maybeUpload(force = true)
            alarmManager.cancel(heartbeatIntent) // last: uploading re-arms it, which would restart tracking
        }
        statusText = "Stopped"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- location

    @SuppressLint("MissingPermission")
    private fun setGpsInterval(seconds: Int) {
        if (seconds == gpsSec) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("Location permission missing")
            DebugLog.event("Location permission missing")
            return
        }
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            updateStatus("Location is turned off in watch Settings")
            DebugLog.event("Location is turned off in watch Settings")
        }
        gpsSec = seconds
        locationManager.removeUpdates(this)
        // Android duty-cycles the GPS for long intervals and gives up on a fix after ~60 s
        // (e.g. under a metal roof), so slow intervals stay cheap even indoors. Its first position
        // after waking is often rough; GpsReading then keeps GPS on a little longer.
        locationManager.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, seconds * 1000L, 0f, this, Looper.getMainLooper()
        )
        DebugLog.event("GPS every ${fmtSec(seconds)}${if (fastMode) " (fast check)" else ""}, ${zoneLabel(zone)}, ${period.name.lowercase()}")
    }

    private fun stopGps() {
        if (gpsSec == 0) return
        gpsSec = 0
        locationManager.removeUpdates(this)
        reading?.cancel()
        reading = null
        DebugLog.event("GPS off (${periodLabel()})")
    }

    // ---------------------------------------------------------------- schedule

    private fun minuteOfDay(): Int {
        val c = Calendar.getInstance()
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    private fun currentPeriod(): Period {
        val m = minuteOfDay()
        if (cfg.offTimes.any { it.contains(m) } || (cfg.pauseWhileCharging && charging)) return Period.PAUSED
        if (cfg.nightEnabled && cfg.night.contains(m)) return Period.NIGHT
        return Period.DAY
    }

    /** "06:00" for the off time / night we're in, or null (e.g. paused because it's charging). */
    private fun periodUntil(): String? {
        val m = minuteOfDay()
        return when (period) {
            Period.PAUSED -> cfg.offTimes.firstOrNull { it.contains(m) }?.let { TimeWindow.format(it.endMin) }
            Period.NIGHT -> TimeWindow.format(cfg.night.endMin)
            Period.DAY -> null
        }
    }

    private fun periodLabel(): String = when (period) {
        Period.DAY -> "Day"
        Period.NIGHT -> "Night until ${periodUntil()}"
        Period.PAUSED -> periodUntil()?.let { "Paused until $it" } ?: "Paused (charging)"
    }

    private fun msToNextScheduleBoundary(): Long {
        val windows = cfg.offTimes + if (cfg.nightEnabled) listOf(cfg.night) else emptyList()
        if (windows.isEmpty()) return Long.MAX_VALUE
        val c = Calendar.getInstance()
        val nowMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val minutes = windows.flatMap { listOf(it.startMin, it.endMin) }
            .minOf { b -> ((b - nowMin + 1440) % 1440).let { if (it == 0) 1440 else it } }
        return minutes * 60_000L - c.get(Calendar.SECOND) * 1000L
    }

    private fun onPeriodChanged(from: Period) {
        DebugLog.event("Schedule ${from.name.lowercase()} -> ${period.name.lowercase()}")
        candidate = UNKNOWN
        candidateCount = 0
        if (from == Period.PAUSED) fixUploaded = false // first fix after a pause goes up right away
        maybeUpload(force = true) // map shows "paused" / "night" right away
    }

    /** The regular interval request delivered a position: the start of a reading. */
    override fun onLocationChanged(location: Location) {
        val current = reading
        if (current != null) {
            current.onLocationChanged(location)
        } else if (location.elapsedRealtimeNanos > newestFixNs) { // not one we've already handled
            beginReading(location, forceUpload = false)
        }
    }

    /** Keeps GPS on for up to `settleSec`, then handles the most accurate position. */
    private fun beginReading(first: Location, forceUpload: Boolean) {
        reading?.let { // already taking one: join it
            it.forceUpload = it.forceUpload || forceUpload
            it.onLocationChanged(first)
            return
        }
        val r = GpsReading(
            locationManager, first,
            settleSec = GpsReading.settleFor(cfg.settleSec, gpsSec),
            goodAccuracyM = cfg.goodAccuracyM,
            forceUpload = forceUpload,
        ) { onReadingDone(it) }
        wakeLock.acquire(r.maxHoldMs)
        reading = r
        r.start()
    }

    private fun onReadingDone(r: GpsReading.Result) {
        val best = r.best
        newestFixNs = maxOf(newestFixNs, reading?.newestNs ?: best.elapsedRealtimeNanos)
        reading = null
        wakeLock.acquire(60_000L) // stay awake long enough to process and upload
        try {
            if (best.elapsedRealtimeNanos != lastFix?.elapsedRealtimeNanos) noteReading(r)
            handleFix(best, readingExtras(r))
            if (r.forceUpload) maybeUpload(force = true)
        } catch (e: Exception) {
            Log.e(TAG, "fix handling failed", e)
        }
    }

    /** Debug fields stored with each point: first accuracy, positions tried, seconds held, satellites, signal. */
    private fun readingExtras(r: GpsReading.Result): Map<String, Any> = buildMap {
        put("a0", (r.firstAccM * 10).roundToInt() / 10.0)
        put("n", r.positions)
        put("hs", ((r.heldMs + 500) / 1000).toInt())
        gnss.recent()?.let {
            put("sv", it.used)     // satellites used in the fix
            put("vis", it.inView)  // satellites heard at all
            put("cn", it.signal)   // dB-Hz, 4 strongest
        }
        val n = NetInfo.now(this@CollarService)
        put("net", n.net)                        // connection at the time of the reading
        if (n.cellLevel >= 0) put("lv", n.cellLevel)
        if (n.rsrp != 0) put("rsrp", n.rsrp)
    }

    private fun noteReading(r: GpsReading.Result) {
        readings++
        val gapMin = lastFix?.let { (r.best.time - it.time) / 60_000 }
        if (noFixSinceLogged) DebugLog.event("GPS fix again after ${gapMin ?: "?"} min")
        noFixSinceLogged = false
        lastReading = readingExtras(r) + mapOf("t" to r.best.time, "acc" to accuracyOf(r.best))
        DebugLog.event(
            "Reading ±${r.firstAccM.roundToInt()} -> ±${accuracyOf(r.best).roundToInt()} m, " +
                "${r.positions} pos in ${(r.heldMs + 500) / 1000}s" +
                (gnss.recent()?.let { ", ${it.used} of ${it.inView} sats, signal ${it.signal} dB-Hz" } ?: ", no satellite info") +
                "; net ${NetInfo.now(this).describe()}"
        )
    }

    /** Logs once when GPS has been on but gave no fix for a while (roof, body, or watch trouble). */
    private fun checkGpsSilence() {
        if (gpsSec == 0 || noFixSinceLogged) return
        val sinceMs = System.currentTimeMillis() - (lastFix?.time ?: startedAtMs)
        if (sinceMs > maxOf(3L * gpsSec, 600L) * 1000L) {
            noFixSinceLogged = true
            DebugLog.event("No GPS fix for ${sinceMs / 60_000} min (GPS every ${fmtSec(gpsSec)})")
        }
    }

    private fun handleFix(loc: Location, extra: Map<String, Any> = emptyMap()) {
        // "Sync now" can return the position we already stored; don't store or count it twice.
        if (loc.elapsedRealtimeNanos == lastFix?.elapsedRealtimeNanos) return
        val p = LatLng(loc.latitude, loc.longitude)
        val acc = accuracyOf(loc)
        lastFix = loc

        considerZone(classify(p, acc))

        val bat = batteryPercent()
        buffer.add(loc.time, loc.latitude, loc.longitude, acc, bat, zone, extra)

        checkBattery(bat)
        chooseMode()
        maybeUpload(force = !fixUploaded)
        refreshStatus()
    }

    private fun accuracyOf(loc: Location) = GpsReading.accuracyOf(loc)

    // ---------------------------------------------------------------- zones

    private fun beaconHit(): Boolean =
        cfg.beaconAddress.isNotBlank() && cfg.zone(cfg.beaconZone) != null && beacon.seenRecently(cfg.beaconRssi)

    /** What this one fix says: a zone id, OUTSIDE, or UNKNOWN if it can't tell. */
    private fun classify(p: LatLng, acc: Double): String {
        if (beaconHit()) return cfg.beaconZone
        if (acc > cfg.maxAccuracyM) return UNKNOWN
        // Inside a zone? Where zones overlap, the smaller one wins.
        cfg.zones.filter { it.polygon.contains(p) }.minByOrNull { it.polygon.area }?.let { return it.id }
        // Outside every zone — but only say so once the whole error circle has left the zone he was in.
        val current = cfg.zone(zone)
        if (current != null && current.polygon.distanceToEdge(p) <= acc) return UNKNOWN
        return OUTSIDE
    }

    /** Requires [CollarConfig.confirmFixes] agreeing fixes in a row before changing zone. */
    private fun considerZone(guess: String) {
        if (guess == UNKNOWN) return
        if (guess == zone) {
            candidate = UNKNOWN
            candidateCount = 0
            return
        }
        if (guess == candidate) candidateCount++ else {
            candidate = guess
            candidateCount = 1
        }
        if (candidateCount < cfg.confirmFixes) DebugLog.event("Maybe ${zoneLabel(guess)} ($candidateCount of ${cfg.confirmFixes})")
        if (candidateCount >= cfg.confirmFixes) transition(guess)
    }

    private fun onBeaconSeen() {
        if (!beaconHit() || zone == cfg.beaconZone) return
        wakeLock.acquire(60_000L)
        transition(cfg.beaconZone) // a strong beacon hit is trusted immediately
        refreshStatus()
    }

    private fun zoneLabel(id: String): String = cfg.zone(id)?.name ?: when (id) {
        OUTSIDE -> "Outside zones"
        UNKNOWN -> "Unknown"
        else -> "Unknown zone"
    }

    private fun transition(to: String) {
        val from = zone
        if (from == to) return
        zone = to
        candidate = UNKNOWN
        candidateCount = 0
        prefs.edit().putString("zone", to).apply()
        DebugLog.event("Zone ${zoneLabel(from)} -> ${zoneLabel(to)}")

        // No alerts for the very first decision after install (we don't know where he came from).
        if (from != UNKNOWN) sendZoneAlert(cfg.zone(from), cfg.zone(to))

        chooseMode()
        maybeUpload(force = cfg.uploadOnZoneChange)
    }

    /** One alert per move, at the louder of the two zones' levels ("left X" and/or "at Y"). */
    private fun sendZoneAlert(fromZ: ZoneDef?, toZ: ZoneDef?) {
        val exitLevel = fromZ?.alertExit ?: 0
        val enterLevel = toZ?.alertEnter ?: 0
        val name = cfg.catName
        val title = when {
            exitLevel > 0 && enterLevel > 0 -> "$name left ${fromZ!!.name}, now at ${toZ!!.name}"
            exitLevel > 0 -> if (toZ != null) "$name left ${fromZ!!.name}, now at ${toZ.name}" else "$name left ${fromZ!!.name}"
            enterLevel > 0 -> "$name is at ${toZ!!.name}"
            else -> return
        }
        var level = maxOf(exitLevel, enterLevel)
        if (period == Period.NIGHT) level = when (cfg.nightAlerts) {
            "off" -> 0
            "quiet" -> minOf(level, 2)
            else -> level
        }
        if (level <= 0) return
        val fix = lastFix
        val detail = buildString {
            append("Battery ${batteryPercent()}%")
            if (fix != null) {
                append(" · GPS ±${accuracyOf(fix).roundToInt()} m")
                append("\nhttps://maps.google.com/?q=${fix.latitude},${fix.longitude}")
            }
        }
        alert(title, detail, level, if (level >= 4) "warning,cat" else "cat")
    }

    /**
     * GPS interval: off during an off time; the night setting at night; otherwise the current zone's
     * (or "everywhere else"). Sped up while a zone change may be happening.
     */
    private fun chooseMode() {
        val newPeriod = currentPeriod()
        if (newPeriod != period) {
            val from = period
            period = newPeriod
            onPeriodChanged(from)
        }
        if (period == Period.PAUSED) {
            fastMode = false
            stopGps()
            return
        }
        val base = if (period == Period.NIGHT) cfg.nightGpsSec else (cfg.zone(zone)?.gpsSec ?: cfg.outsideGpsSec)
        val fix = lastFix
        val changing = candidateCount > 0 ||                      // confirming a possible change
            System.currentTimeMillis() < motionUntilMs ||          // just started moving
            (cfg.edgeBoost && fix != null && nearZoneEdge(fix))
        fastMode = changing && cfg.fastIntervalSec < base
        setGpsInterval(if (fastMode) cfg.fastIntervalSec else base)
    }

    private fun nearZoneEdge(fix: Location): Boolean {
        val acc = accuracyOf(fix)
        if (acc > cfg.maxAccuracyM) return false
        val p = LatLng(fix.latitude, fix.longitude)
        val margin = cfg.edgeBufferM + acc
        val current = cfg.zone(zone)
        if (current != null) return !current.polygon.contains(p) || current.polygon.distanceToEdge(p) < margin
        // Outside (or unknown): about to enter some zone?
        return cfg.zones.any { it.polygon.contains(p) || it.polygon.distanceToEdge(p) < margin }
    }

    private fun uploadEverySec(): Int = when (period) {
        Period.PAUSED -> 3600 // just an hourly check-in so schedule changes still arrive
        Period.NIGHT -> cfg.nightUploadSec
        Period.DAY -> cfg.zone(zone)?.uploadSec ?: cfg.outsideUploadSec
    }

    // ---------------------------------------------------------------- battery, alerts

    private fun checkBattery(pct: Int) {
        if (pct in 0..15 && !lowBatteryAlerted) {
            lowBatteryAlerted = true
            alert("${cfg.catName}'s collar battery is low", "Battery $pct%. Charge it soon.", 4, "battery")
        }
        if (pct >= 30) lowBatteryAlerted = false
    }

    private fun alert(title: String, body: String, priority: Int, tags: String) {
        wakeLock.acquire(90_000L)
        Ntfy.send(
            server = cfg.ntfyServer,
            topic = cfg.ntfyTopic.ifBlank { BuildConfig.NTFY_TOPIC },
            title = title,
            body = body,
            priority = priority,
            tags = tags,
            clickUrl = BuildConfig.MAP_URL,
        )
    }

    private fun batteryPercent(): Int =
        getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

    private fun armMotionSensor() {
        val s = sigMotion ?: return
        sensorManager?.requestTriggerSensor(motionListener, s)
    }

    // ---------------------------------------------------------------- Firebase

    private fun signIn() {
        if (auth.currentUser != null) {
            fetchConfig()
            return
        }
        if (signingIn) return
        if (BuildConfig.COLLAR_EMAIL.isBlank()) {
            updateStatus("No collar login in local.properties")
            return
        }
        signingIn = true
        auth.signInWithEmailAndPassword(BuildConfig.COLLAR_EMAIL, BuildConfig.COLLAR_PASSWORD)
            .addOnSuccessListener {
                signingIn = false
                fetchConfig()
                maybeUpload(force = true)
            }
            .addOnFailureListener { e ->
                signingIn = false
                Log.w(TAG, "sign-in failed", e)
                DebugLog.event("Sign-in failed: ${e.message}")
                updateStatus("Sign-in failed: ${e.message}")
            }
    }

    private fun fetchConfig() {
        if (auth.currentUser == null) return
        db.collection("config").document("collar").get()
            .addOnSuccessListener { snap -> applyConfig(CollarConfig.from(snap.data)) }
            .addOnFailureListener { e ->
                Log.w(TAG, "config fetch failed", e)
                DebugLog.event("Settings fetch failed: ${e.message}")
            }
    }

    private fun applyConfig(newCfg: CollarConfig) {
        cfg = newCfg
        val summary = "${cfg.zones.size} zones (" +
            cfg.zones.joinToString { "${it.name} ${fmtSec(it.gpsSec)}/${fmtSec(it.uploadSec)}" } +
            "), elsewhere ${fmtSec(cfg.outsideGpsSec)}/${fmtSec(cfg.outsideUploadSec)}, " +
            "settle ${cfg.settleSec}s to ${cfg.goodAccuracyM.roundToInt()} m, fast ${fmtSec(cfg.fastIntervalSec)}, " +
            "confirm ${cfg.confirmFixes}, motion ${cfg.motionBoost}, edge ${cfg.edgeBoost}, " +
            "pause on charger ${cfg.pauseWhileCharging}, night ${cfg.nightEnabled}"
        if (summary != configSummary) {
            configSummary = summary
            DebugLog.event("Settings: $summary")
        }
        beacon.configure(cfg.beaconAddress)
        // A zone that was deleted or redrawn: re-decide from the next fix.
        if (zone != OUTSIDE && zone != UNKNOWN && cfg.zone(zone) == null) zone = UNKNOWN
        chooseMode()
        refreshStatus()
    }

    /**
     * Points pile up in [buffer] (on the watch) and go to Firestore in one batch at the current
     * zone's upload interval. Keeping the LTE radio asleep between batches is the main battery
     * saving. Settings are re-read at each upload, so changes made on the map page reach the
     * watch within one upload interval (or right away with "Sync now").
     */
    /** @return true if an upload was started. */
    private fun maybeUpload(force: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - lastUploadMs < uploadEverySec() * 1000L) return false
        if (auth.currentUser == null) {
            signIn() // points stay buffered until we're signed in
            return false
        }
        lastUploadMs = now
        if (lastFix != null) fixUploaded = true
        wakeLock.acquire(60_000L)
        scheduleHeartbeat() // next one a full interval from now

        // One document per day holding that day's points (cheap for the map page to read).
        val points = buffer.drain()
        points.groupBy { dayKey(it["t"] as Long) }.forEach { (day, list) ->
            db.collection("tracks").document(day)
                .set(mapOf("points" to FieldValue.arrayUnion(*list.toTypedArray())), SetOptions.merge())
                .addOnFailureListener { e -> uploadFailed("track", e) }
        }

        val status = hashMapOf<String, Any>(
            "zone" to zone,
            "zoneName" to zoneLabel(zone),
            "mode" to if (fastMode) "fast" else "normal",
            "gpsSec" to gpsSec,
            "bat" to batteryPercent(),
            "seen" to FieldValue.serverTimestamp(),
            "deviceTime" to now,
            "uploadIntervalSec" to uploadEverySec(), // lets the map tell "late" from "not due yet"
            "period" to period.name.lowercase(),     // day | night | paused
            "periodUntil" to (periodUntil() ?: ""),
            "charging" to charging,
        )
        uploads++
        val netNow = NetInfo.now(this)
        DebugLog.event("Upload: ${points.size} points${if (force) " (now)" else ""} via ${netNow.describe()}")
        status["debug"] = debugInfo()
        lastFix?.let {
            status["lat"] = it.latitude
            status["lng"] = it.longitude
            status["acc"] = accuracyOf(it)
            status["fixTime"] = it.time
        }
        db.collection("status").document("collar").set(status, SetOptions.merge())
            .addOnFailureListener { e -> uploadFailed("status", e) }

        fetchConfig() // same radio wake-up: pick up any settings changed on the map page
        return true
    }

    private fun uploadFailed(what: String, e: Exception) {
        uploadFails++
        Log.w(TAG, "$what upload failed", e)
        DebugLog.event("Upload failed ($what) via ${NetInfo.now(this).describe()}: ${e.message}")
    }

    /** Watch health for the map page's Debug box. */
    private fun debugInfo(): Map<String, Any> {
        val pm = getSystemService(PowerManager::class.java)
        return buildMap {
            put("version", BuildConfig.VERSION_NAME)
            put("build", BuildConfig.BUILD_TIME)
            put("startedAt", startedAtMs)
            put("bootAt", System.currentTimeMillis() - SystemClock.elapsedRealtime())
            put("powerSave", pm?.isPowerSaveMode == true)
            put("batteryExempt", pm?.isIgnoringBatteryOptimizations(packageName) == true)
            put("locationOn", locationManager.isLocationEnabled)
            put("readings", readings)
            put("uploads", uploads)
            put("uploadFails", uploadFails)
            put("unsent", buffer.size)
            NetInfo.now(this@CollarService).let {
                put("net", it.net)
                put("netText", it.describe())
            }
            lastReading?.let { put("lastReading", it) }
            put("log", DebugLog.recent(40))
        }
    }

    private fun dayKey(t: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(t))

    // ---------------------------------------------------------------- status display

    private fun refreshStatus() {
        val fix = lastFix
        val fixLine = if (fix == null) "No GPS fix yet" else {
            val mins = (System.currentTimeMillis() - fix.time) / 60_000
            "Fix ${mins}m ago, ±${accuracyOf(fix).roundToInt()} m"
        }
        val bat = batteryPercent()
        statusText = buildString {
            appendLine("Zone: ${zoneLabel(zone)}")
            appendLine("Schedule: ${periodLabel()}")
            appendLine(if (gpsSec == 0) "GPS: off" else "GPS: every ${fmtSec(gpsSec)}${if (fastMode) " (fast)" else ""}")
            appendLine(fixLine)
            lastReading?.let {
                append("Last reading: ±${(it["a0"] as Number).toInt()}→±${(it["acc"] as Number).toInt()} m")
                appendLine((it["sv"] as? Number)?.let { s -> ", $s of ${it["vis"]} sats" } ?: "")
            }
            appendLine("Battery: $bat%")
            val nextMin = ((lastUploadMs + uploadEverySec() * 1000L - System.currentTimeMillis()) / 60_000)
                .coerceAtLeast(0)
            appendLine("Stored: ${buffer.size} pts, upload in ~${nextMin}m")
            append("Zones loaded: ${cfg.zones.size}")
            if (auth.currentUser == null) append("\nNot signed in")
            append("\nApp v${BuildConfig.VERSION_NAME}, ${BuildConfig.BUILD_TIME}")
        }
        notifyStatus(if (period == Period.PAUSED) "${periodLabel()} · $bat%" else "${zoneLabel(zone)} · $bat%")
    }

    private fun fmtSec(s: Int) = if (s >= 60 && s % 60 == 0) "${s / 60}m" else "${s}s"

    private fun updateStatus(message: String) {
        statusText = message
        notifyStatus(message)
    }

    private fun notifyStatus(text: String) {
        if (!started) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Collar status", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle("${cfg.catName} collar")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}

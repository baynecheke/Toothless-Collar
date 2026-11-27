# Cat GPS collar — project notes for Claude Code

A spare **Pixel Watch 2 (LTE)** worn on a breakaway collar by **Toothless**, a friendly barn cat.
Goal: keep him anchored to the barn and know immediately when he heads to the house,
which is only **~73 m** from the barn. He visits the house for human attention (not food or warmth).
The watch is charged nightly. Full setup steps are in `README.md`.

## Architecture
- `android/` — Wear OS app (Kotlin, plain Views, no Compose). Package `com.toothless.collar`, minSdk 30, targetSdk 34.
  - `CollarService.kt` — foreground location service: per-zone GPS timing (sped up to `fastIntervalSec`
    near edges / while confirming / after motion), named-zone state machine (zone id, `O` = outside all
    zones, `?` = unknown), per-zone ntfy alerts, batched Firestore uploads. Core logic lives here.
  - `GpsReading.kt` — one reading: after the interval request's first position, keeps GPS on (1 s updates)
    for up to `settleSec` and reports only the most accurate position, stopping early at `goodAccuracyM`.
  - `DebugLog.kt` — short event history (file-backed, survives restarts, logcat tag `CollarDebug`); the
    newest 40 go up in `status/collar.debug` with every upload and show in the map's Settings → Debug box.
  - `GnssWatch.kt` — satellite status listener (used / heard / signal of the 4 strongest). The GPS
    location's "satellites" extra stays 0 unless an app listens, so readings take it from here.
  - `NetInfo.kt` — current connection (wifi / cell / phone-Bluetooth / none) and LTE bars + RSRP, stored
    per reading (`net`, `lv`, `rsrp`) and logged with each upload; cell signal is unknown while the watch
    parks its cellular radio (on Wi-Fi / near the phone).
  - `Geo.kt` (polygon contains/edge distance/area), `CollarConfig.kt` (settings + `ZoneDef` list parsed
    from Firestore; also reads the old `barn`/`house` format),
    `PointBuffer.kt` (unsent points persisted to a file), `Ntfy.kt`, `BeaconWatcher.kt`
    (optional BLE beacon at the house), `BootReceiver.kt`, `MainActivity.kt` (setup screen).
  - Secrets/settings come from `android/local.properties` (see `local.properties.example`) via BuildConfig.
  - Needs `android/app/google-services.json` from the Firebase console.
- `firebase/` — free Spark plan. `firestore.rules` (gitignored: lists family emails; `firestore.rules.example` is the committed copy), `firebase.json`, and `web/` (static map page:
  Leaflet + Firebase JS SDK from CDNs, no build step). `web/geo.js` mirrors the Kotlin geometry.
  - App icon: a fierce low-poly black cat, "Signal" palette (teal #0c6a5d, chartreuse eyes, no fangs).
    Source of truth is `firebase/tools/make-icons.mjs`, which writes `web/icons/icon.svg` (rounded) and
    `icon-full.svg` (full-bleed, for maskable/iPhone); PNGs are rendered from those (see README).
    The live map marker stays the 🐈‍⬛ emoji (owner's choice), not the icon.
    `web/manifest.webmanifest` makes the map installable.
- Alerts go through **ntfy.sh** directly from the watch (no Cloud Functions — those need the paid plan).

## Firestore layout
- `config/collar` — `zones: [{id, name, color, points:[{lat,lng}], gpsSec, uploadSec, alertEnter, alertExit}]`
  (alert levels = ntfy priority, 0 = off), `outsideGpsSec`/`outsideUploadSec` ("Everywhere else"), and
  settings (detection, ntfy, beacon incl. `beaconZone`). Defaults must match in `CollarConfig.kt` and
  `DEFAULTS`/`ZONE_DEFAULTS` in `web/app.js`. The old format (`barn`/`house` arrays + `slowIntervalSec`,
  `awayIntervalSec`, `uploadIntervalSec`) is still read by both sides and removed when zones are saved.
- `status/collar` — latest fix, `zone` (id/`O`/`?`), `zoneName`, `gpsSec`, `mode`, battery,
  `deviceTime` (upload time), `uploadIntervalSec`, and `debug` {version, build, startedAt, bootAt,
  powerSave, batteryExempt, locationOn, readings, uploads, uploadFails, unsent, lastReading, log[{t,m}]}.
- `tracks/YYYY-MM-DD` — `{ points: [{t, lat, lng, acc, bat, z}] }`, one doc per day (keeps reads cheap).
  From app v1.1 points also carry reading debug info: `a0` first accuracy, `n` positions tried, `hs`
  seconds GPS was held, `sv` satellites used, `vis` satellites heard, `cn` signal of the 4 strongest
  (dB-Hz; >=30 strong, <22 weak). Points from 11-25/26 before the GnssWatch fix have sv/cn = 0 (meaningless).
  `z` = zone id / `O` / `?`; older points use `B`/`A`/`H` (web maps them).

## Important decisions — don't undo without discussing
- Use `LocationManager.GPS_PROVIDER`, **not** FusedLocationProvider: on Wear OS the fused provider can
  return the paired phone's location while it's in Bluetooth range.
- Zone changes require accurate fixes (≤ maxAccuracyM), the whole error circle outside the current zone
  before calling it "outside", and `confirmFixes` agreeing fixes in a row (beacon hit = instant
  `beaconZone`). Overlapping zones: the smaller one wins. No alerts on the first decision after install.
- Deploy order for config-format changes: install the watch app first (it must read the new format),
  then deploy the web page that writes it.
- **No buzz/vibration at all** — removed at the owner's request (2026-11-20). Don't add it back.
- **Edge speed-up is opt-in (`edgeBoost`, default off, 2026-11-24).** The zones are ~50–100 m across, so
  with ±10–15 m GPS error 55–100% of each zone counted as "near an edge" and the fast check silently
  replaced the zone's own GPS time. Fast check now runs only while confirming a change, after motion
  (if `motionBoost`), or near edges if the owner turns `edgeBoost` on.
- **Best-of-burst readings (`settleSec` 20 s, `goodAccuracyM` 8 m, 2026-11-25).** The first position after
  the GPS wakes from a long interval can be rough. The interval request stays registered and only decides
  *when* a reading starts; `GpsReading` adds a second, short 1 s request. Settling is capped at half the
  interval. Each reading stores one point and counts as one vote for `confirmFixes`. Android re-delivers
  old positions on (re)registration, so anything not newer than `newestFixNs` is ignored.
- **1-minute GPS beats 5-minute in the barn (measured from Firestore tracks, 2026-11-25).** At 1 min:
  median ±13–14 m, ~80% within ±20 m, 8–10 %/h battery. After switching to 5 min (11-25 08:38): only
  2–7 fixes/h of 12, ±44–130 m, 11.6 %/h for the day (mixes in a 1-min morning). Under the roof the GPS can keep a lock
  but can't re-acquire one, so a duty-cycled GPS mostly fails and burns battery searching. Owner set all
  zones + elsewhere to 60 s and `settleSec` 0 on 2026-11-25. Don't lengthen GPS intervals for battery
  without checking this.
- **All-night tracking and short GPS intervals (e.g. every 1 min) are intentional** owner choices, not
  bugs. Don't lower them or turn on night/off-time schedules unless asked; those are opt-in.
- **Batched uploads for battery, timing per zone:** points are stored on the watch (`PointBuffer`) and
  sent at the current zone's `uploadSec`; settings (`config/collar`) are re-fetched at each upload (or
  "Sync now"), so map-page changes reach the watch within one upload interval. ntfy alerts stay
  immediate; `uploadOnZoneChange` (default on) also uploads on zone changes. Tracking (GPS) and
  uploading are separate knobs on purpose — an LTE upload costs far more battery than a GPS fix.
  A heartbeat alarm (`setAndAllowWhileIdle`, re-armed after every upload) uploads status + fetches
  config even when GPS gets no fix (barn roof) — before 2026-11-22 uploads only happened on fixes,
  which froze the map and blocked settings changes. The alarm is inexact (Android may add up to 75%
  of the delay), so it targets half the remaining time (or time to the next schedule boundary) and
  re-checks; no exact-alarm permission.
- **Schedule (Schedule tab):** periods DAY / NIGHT / PAUSED, evaluated on the watch's clock.
  NIGHT (`nightEnabled`, `night {start,end}` "HH:MM") replaces every zone's timing with
  `nightGpsSec`/`nightUploadSec` and caps alerts per `nightAlerts` (same/quiet/off). PAUSED (any
  `offTimes` window, or `pauseWhileCharging` + on charger) turns GPS off, sends no alerts, and checks in
  hourly. Off times win over night. Status doc carries `period`, `periodUntil`, `charging`.
  Timing is tuned from the map page (minutes there, seconds in Firestore), not hard-coded.
- Keep within Firebase free-tier quotas (20K writes / 50K reads per day).

## Status
- 2026-11-20: Android app builds cleanly (`./gradlew assembleDebug`, Gradle 8.13 wrapper, JDK 21, no
  Kotlin warnings; lint shows only cosmetic warnings). Not yet run on a device. Web code was
  syntax-checked and the geometry tested with Node.
- 2026-11-20: Firebase project `toothless-collar` set up (Spark plan): Firestore `(default)` in nam5,
  Email/Password + Google sign-in on, Android + web apps registered, real `google-services.json` and
  `web/firebase-config.js` in place. Collar account `collar@toothless-collar.web.app` (UID in
  `firestore.rules`; password only in `android/local.properties`). Rules + hosting deployed to
  https://toothless-collar.web.app and verified (collar can read config; strangers blocked).
- 2026-11-21: watch factory-reset and reinstalled (now 192.168.0.109, paired over Wi-Fi debugging).
  Named zones with per-zone GPS/upload/alerts shipped to watch + web; old barn/house config is
  auto-converted on first save of the Zones tab. Web UI tested locally with a stubbed Firebase.
- 2026-11-25: app v1.1 (best-of-burst readings + debug info) installed on the watch (now 192.168.0.110)
  and map page deployed. Verified on the watch: settings load, pause-on-charger stops GPS, Sync now waits
  60 s at full accuracy (getCurrentLocation() is capped at 30 s, so it uses its own listener) and turns
  GPS off after. Indoors the watch got no fix at all; Android's GNSS stats showed signal <=20 dB-Hz ~86%
  of GPS-on time, so poor fixes were mostly sky view, not the app.
- Known gap: after a reboot (e.g. battery ran flat) tracking doesn't resume until the watch is unlocked
  once (Android keeps app data locked until first unlock). Not fixed yet.
- Off the charger, Wear OS turns Wi-Fi off within seconds of the screen going dark, so adb drops. Install
  with the watch on its charger; pushing the APK then `pm install` on the watch survives a dropped link.
- Not yet done: field testing on the cat; real battery numbers per setting.

## Useful commands
- Build/install: `cd android && ./gradlew installDebug` (watch connected via `adb` wireless debugging)
- Logs: `adb logcat -s CollarDebug GpsReading CollarService Ntfy BeaconWatcher PointBuffer`
- Test a reading: `adb shell am broadcast -a com.toothless.collar.SYNC_NOW -n com.toothless.collar/.CommandReceiver`
- Grant permissions: see README Part 5, step 6
- Deploy web + rules: `cd firebase && firebase deploy --only firestore:rules,hosting`
- Local preview of map page: `cd firebase && firebase serve --only hosting`

# Toothless's GPS collar

A spare Pixel Watch 2 (LTE) worn as a cat collar. It tracks him, alerts your phones when he leaves the barn zone or reaches the house, and shows his trail on a map. The watch never vibrates.

```
Pixel Watch (on the cat)                       Your phones / computer
├─ GPS fix: every 5 min inside the barn zone   ├─ ntfy app: instant alerts
│  every 20 s near the edge, every 60 s away   │   "Toothless left the barn zone"
├─ Decides BARN / AWAY / HOUSE                 │   "Toothless is at the house"
│  (accuracy checks + 2 fixes in a row)        │   "Toothless is back at the barn"
├─ Alerts (instant) ────► ntfy.sh ───────────► │   "Collar battery is low"
├─ Stores readings on the watch                │
└─ Sends them every 30 min ─► Firestore ◄───── └─ Map page (Firebase Hosting):
   (and picks up new settings) (free Spark)        position, daily trail,
                                                   draw zones, settings
```

All the timings above can be changed on the map page's **Settings** tab. Longer upload intervals save battery; the watch picks up setting changes at its next upload.

Everything runs on Firebase's free plan. Expected usage is about a hundred writes a day against a limit of 20,000.

**Folder contents**
- `android/`: the watch app (Kotlin). You build it with Android Studio.
- `firebase/`: security rules and the map web page.

---

## Part 1: Firebase (about 15 minutes)

1. Go to <https://console.firebase.google.com> → **Create a project** (Analytics isn't needed). Stay on the free **Spark** plan.
2. **Firestore:** Build → Firestore Database → **Create database** → *Production mode* → choose a US location.
3. **Sign-in methods:** Build → Authentication → Get started → Sign-in method. Enable **Google** and **Email/Password**.
4. **The collar's account:** Authentication → Users → **Add user**. Use any email (it doesn't have to be a real inbox, e.g. `collar@yourfamily.com`) and a long random password. After it's created, **copy the User UID**.
5. **Register the watch app:** Project settings (gear icon) → General → Your apps → **Add app → Android**.
   - Package name: `com.toothless.collar`
   - Download **`google-services.json`** and put it in `android/app/`.
6. **Register the map page:** Same screen → **Add app → Web**. Copy `firebase/web/firebase-config.example.js` to `firebase/web/firebase-config.js` (kept out of git) and paste the `firebaseConfig` values into it.
7. **Security rules:** copy `firebase/firestore.rules.example` to `firebase/firestore.rules` (kept out of git because it lists family emails), then edit it:
   - Replace `PASTE_COLLAR_UID_HERE` with the UID from step 4.
   - Replace the two example emails with the Google accounts that should see the map (add as many as you like).
8. **Deploy** (needs Node.js):
   ```bash
   npm install -g firebase-tools
   firebase login
   cd firebase
   firebase use --add          # pick your project, alias it "default"
   firebase deploy --only firestore:rules,hosting
   ```
   The map is now live at `https://YOUR-PROJECT-ID.web.app`.

## Part 2: Alerts with ntfy (5 minutes)

1. Open the map page, sign in, go to **Settings**, click **New** next to *ntfy topic*, then **Save settings**. Treat the topic name like a password: anyone who knows it can read the alerts.
2. On every phone that should get alerts, install the **ntfy** app (Play Store or App Store), tap **+**, and subscribe to that exact topic.
   - On Android, open the subscription's settings and turn on **instant delivery**.
3. Click **Send test alert** on the map page. Every subscribed phone should get it within a few seconds.

## Part 3: Draw the zones

On the map page → **Zones** tab (use the satellite layer). You can have as many named zones as you like (Barn, House, Yard, …):
1. **+ Add zone** (or **Edit shape** on an existing one) → click the map to place corners. For the barn, include the whole building plus some margin, because GPS can drift 10–30 m and more under the roof.
2. Give it a **name** and **color**, and set for that zone:
   - **GPS every (min):** how often the watch takes a reading while he's there. Readings are stored on the watch.
   - **Send every (min):** how often the stored readings are uploaded to the map. Uploading over LTE costs much more battery than a reading, so send less often than you read.
   - **When he arrives / When he leaves:** the alert to send (No alert, Quiet, Normal, High, Urgent).
3. Set **Everywhere else**: GPS and send timing for when he's outside every zone.
4. Check the **gap** readout under the zones. Aim for at least 15–20 m of empty space between zones. With the house 73 m away, a barn zone reaching about 40–50 m toward the house leaves a good gap. Where zones overlap, the smaller one wins.
5. **Save zones**, then tap **Sync now** on the watch so it picks them up right away.

### Schedule: night and off times

On the **Schedule** tab:
- **Night:** turn on *Use different settings at night*, set when night starts and ends, and pick its own *GPS every* / *Send every*. These replace every zone's timing at night. *Alerts at night* can stay the same, be quiet (no sound), or be off. Zone changes are still recorded either way.
- **Off times (not monitoring):** daily time ranges with no GPS, no uploads and no alerts, e.g. while the watch is charging. The watch still checks in about once an hour so changes reach it, and **Sync now** still works. You can also tick *pause whenever the watch is on its charger*.
- Times follow the watch's clock. If an off time and night overlap, the off time wins. The map's header shows *night mode* or *paused until …*.

---

## Part 4: Prepare the watch

On the watch itself (or in the Pixel Watch app on its paired phone):

| Setting | Why |
|---|---|
| **Fall Detection: OFF**, and **Emergency SOS / Safety Check / Loss of Pulse: OFF** (if present) | A jumping cat can trigger a fall alert, and those can call 911. The heart-rate sensor won't read fur, so a loss-of-pulse alert could fire too. **Do this first.** |
| **Screen lock: none** | If a lock is set, the watch locks when it's off a wrist. |
| **Notification vibrations: OFF** (Settings → Sound & vibration) | The collar app never vibrates, and the watch shouldn't either: no buzzing on the cat. |
| **Location: ON** | The app needs GPS. |
| **Battery Saver and Bedtime mode: OFF** | Both pause background work. |
| **Touch lock** (water-drop icon in quick settings) **after** starting tracking | Stops his paws from tapping things. Press and hold the crown to unlock. |
| Keep it **paired** to a phone and the **LTE plan active** | The app works on its own, but setup and LTE need the pairing. |

Enable developer mode: **Settings → System → About → Versions → tap Build number 7 times**. Then **Settings → Developer options → ADB debugging ON** and **Wireless debugging ON**.

## Part 5: Build and install the watch app

1. Install **Android Studio** and open the `android/` folder. Let it sync, and accept if it offers to update Gradle or plugins.
2. Android Studio creates `android/local.properties`. Add the lines from `android/local.properties.example`: the collar email and password (step 1.4), your map URL, the ntfy topic, and the cat's name.
3. Connect to the watch: in Android Studio, **Device Manager → Pair devices using Wi-Fi**. On the watch, go to Wireless debugging → *Pair new device* and enter the code. The watch and computer must be on the same Wi-Fi.
4. Select the watch and press **Run ▶**.
5. On the watch, open **Cat Collar** and tap **1. Allow location**, then **2. Allow all the time**, then **3. Start tracking**.
6. Grant everything from the computer as well. This is the most reliable way, because watch permission screens can be fiddly:
   ```bash
   adb shell pm grant com.toothless.collar android.permission.ACCESS_FINE_LOCATION
   adb shell pm grant com.toothless.collar android.permission.ACCESS_BACKGROUND_LOCATION
   adb shell pm grant com.toothless.collar android.permission.POST_NOTIFICATIONS
   adb shell pm grant com.toothless.collar android.permission.BLUETOOTH_SCAN
   # Exempt it from battery optimization so Doze doesn't delay it:
   adb shell dumpsys deviceidle whitelist +com.toothless.collar
   ```
7. In the app, tap **Test alert**. The status screen should show *Zones: barn ✓* within a minute.

Tracking restarts on its own after a reboot. Only the **Stop tracking** button turns it off.

## Part 6: Test it yourself before he wears it

1. **Walk test:** carry the watch from the barn toward the house. Within about a minute of crossing the line, you should get a *left the barn zone* alert, then *at the house*. Walk back for *back at the barn*. Check the trail on the map (it updates right away on zone changes, otherwise at the next upload). For testing, you can set *Send stored readings to the map every* to 1 minute, then set it back.
2. **Overnight still test:** leave it in the barn where he sleeps for a night. There should be **no** alerts. If GPS under the roof causes false ones, enlarge the barn zone, or raise *Fixes in a row needed* to 3 in Settings → Advanced.
3. **Battery:** after a normal day, the Trail tab shows the measured drain (*%/hr* and hours per charge).

## Part 7: Putting it on him

- **Use a breakaway collar.** A watch band won't release if he gets snagged on a fence or branch. Mount the watch body on a breakaway cat collar with a third-party Pixel Watch band adapter, or add a breakaway buckle.
- The watch is about 31 g without a band. That's usually fine for an adult cat over about 4 kg. Give him a few days to get used to it, and check that two fingers fit under the collar.
- **Charging:** collar off at the evening feeding, on the charger overnight, back on in the morning. If the trail shows he roams at night, switch to charging during his daytime nap.

---

## The map as a phone app

Open the map (`https://toothless-collar.web.app`) on your phone, then:
- **iPhone (Safari):** Share → **Add to Home Screen**.
- **Android (Chrome):** ⋮ → **Install app** (or *Add to Home screen*).

It opens full-screen with the Toothless icon, like a normal app.

**Changing the icon:** edit `firebase/tools/make-icons.mjs`, run `node firebase/tools/make-icons.mjs`, then re-render the PNGs from `firebase/web/icons/`:
```bash
rsvg-convert -w 512 -h 512 icon.svg -o icon-512.png
rsvg-convert -w 192 -h 192 icon.svg -o icon-192.png
rsvg-convert -w 512 -h 512 icon-full.svg -o icon-maskable-512.png
rsvg-convert -w 192 -h 192 icon-full.svg -o icon-maskable-192.png
rsvg-convert -w 180 -h 180 icon-full.svg -o apple-touch-icon.png
rsvg-convert -w 32 -h 32 icon.svg -o favicon-32.png
```
(Mac: `brew install librsvg` for rsvg-convert. Then deploy with `firebase deploy --only hosting`.)

---

## Optional: Bluetooth beacon at the house

GPS has trouble telling 73 m apart near buildings. A BLE beacon by the house door (about $10–20, coin-cell battery) gives a solid "he's right here" signal.
1. Buy a beacon with a **fixed** Bluetooth address. Most iBeacon/Eddystone tags have one; avoid ones that advertise a "rotating/private address".
2. Find its address with a BLE scanner app on your phone (e.g. nRF Connect).
3. Enter it under **Settings → House beacon** on the map page.
4. Tune **Beacon signal threshold**. Around −75 dBm is a few meters. Use −65 to require him to be right at the door, or −85 to cover the yard.

## How it decides where he is

- A fix counts only if its reported accuracy is better than 35 m (adjustable).
- He's **inside** a zone when the fix is inside its outline. He's only counted as having **left** a zone once the fix *and its whole error circle* are outside it.
- A zone change needs **2 agreeing fixes in a row** (or one strong beacon hit for the beacon's zone).
- For each reading it keeps GPS on for up to 20 s and saves only the most accurate position, stopping early once it's within 8 m (both adjustable under **Settings → GPS accuracy**).
- Normally it reads GPS at the current zone's rate. While confirming a zone change, just after he starts moving, or near a zone's edge (the last two are switches in Settings), it uses the faster **Fast check** rate (default 30 s) if that's shorter. When GPS can't get a fix (e.g. under a metal roof), Android gives up after about 60 s and tries again next cycle.
- The app uses the **watch's own GPS chip** on purpose. Wear OS's usual location service can quietly return the paired phone's location when the phone is within Bluetooth range, which would put the cat wherever the phone is.

## Data stored

| Firestore path | Contents |
|---|---|
| `config/collar` | Named zones (outline, timing, alerts) and settings, edited from the map page |
| `status/collar` | Latest position, zone, GPS rate, battery, last upload |
| `tracks/YYYY-MM-DD` | That day's points: `t` time, `lat`, `lng`, `acc` (m), `bat` (%), `z` (zone id, `O` = outside all zones, `?` = unsure; older points use B/A/H) |

You can export a day from the Firestore console, or ask for an "export to CSV" button.

## Troubleshooting

| Symptom | Check |
|---|---|
| Watch says *Sign-in failed* | Collar email/password in `local.properties` match the user in step 1.4. Rebuild after changes. |
| Watch says *Zones: barn ✗* | Zones not saved yet, the watch hasn't synced yet (happens at its next upload, every 30 min by default), or the collar UID in `firestore.rules` is wrong. Redeploy the rules. |
| Map page: *can't read the tracker data* | Add that Google account's email to `firestore.rules` and redeploy. |
| No alerts | Topic matches exactly in Settings and the ntfy app; the test button on the map works; the watch has signal. |
| Not sure what the watch is doing | Map page → **Settings → Debug**: app version, last reading (first vs kept accuracy, satellites, signal strength), Battery Saver, and the watch's event log. Tap a trail dot for that reading's details. |
| Gaps in the trail | Bedtime mode or Battery Saver on, battery died, or no GPS fix (indoors). The watch keeps unsent points and uploads them later. |
| False "left the barn" alerts | Enlarge the barn zone, set *Fixes in a row* to 3, or lower *Ignore GPS fixes worse than* to 25 m. |
| See what the app is doing | `adb logcat -s CollarService Ntfy BeaconWatcher PointBuffer` |

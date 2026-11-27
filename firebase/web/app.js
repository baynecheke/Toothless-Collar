import { initializeApp } from "https://www.gstatic.com/firebasejs/11.0.2/firebase-app.js";
import {
  getAuth, GoogleAuthProvider, signInWithPopup, signOut, onAuthStateChanged,
} from "https://www.gstatic.com/firebasejs/11.0.2/firebase-auth.js";
import {
  getFirestore, doc, getDoc, setDoc, onSnapshot, deleteField,
} from "https://www.gstatic.com/firebasejs/11.0.2/firebase-firestore.js";
import { firebaseConfig } from "./firebase-config.js";
import { zoneGap, zoneArea, daySummary } from "./geo.js";

// Must match CollarConfig.kt defaults.
const DEFAULTS = {
  catName: "Toothless",
  ntfyServer: "https://ntfy.sh", ntfyTopic: "",
  beaconAddress: "", beaconRssi: -75, beaconZone: "house",
  outsideGpsSec: 180, outsideUploadSec: 1800,
  settleSec: 20, goodAccuracyM: 8,
  fastIntervalSec: 30, edgeBoost: false, edgeBufferM: 20, maxAccuracyM: 35, confirmFixes: 2, motionBoost: true,
  uploadOnZoneChange: true,
  // Schedule tab
  nightEnabled: false, night: { start: "21:00", end: "07:00" }, nightGpsSec: 600, nightUploadSec: 3600,
  nightAlerts: "same", offTimes: [], pauseWhileCharging: false,
};
// Defaults for a newly drawn zone (must match the fallbacks in CollarConfig.kt).
const ZONE_DEFAULTS = { gpsSec: 300, uploadSec: 1800, alertEnter: 3, alertExit: 0 };

// ntfy priorities. 0 = no alert.
const ALERT_LEVELS = [[0, "No alert"], [2, "Quiet"], [3, "Normal"], [4, "High"], [5, "Urgent"]];
const PALETTE = ["#3fb950", "#f85149", "#58a6ff", "#d2a8ff", "#e3b341", "#39c5cf", "#ff7b72", "#a5d6ff"];
const OUTSIDE_COLOR = "#f0883e";
const UNSURE_COLOR = "#8b949e";
const MIN_GPS_SEC = 10, MIN_UPLOAD_SEC = 60;

// Settings tab. { heading } starts a section. Numbers have min/max (and int) for validation.
const FIELDS = [
  { heading: "Collar" },
  { key: "catName", label: "Cat name", type: "text", required: true },
  { key: "ntfyTopic", label: "ntfy topic (subscribe to this in the ntfy app)", type: "text", gen: true },
  { key: "ntfyServer", label: "ntfy server", type: "text", required: true },
  { heading: "GPS accuracy" },
  { note: "For each reading the watch keeps GPS on for a while and saves only the most accurate position. Longer is more accurate but uses more battery." },
  { key: "settleSec", label: "Keep GPS on per reading, at most (seconds; 0 = take the first position)", type: "number", min: 0, max: 60, int: true },
  { key: "goodAccuracyM", label: "Stop early once it's this accurate (m)", type: "number", min: 1, max: 100 },
  { heading: "Detection" },
  { note: "Per-zone GPS and send timing is on the Zones tab. These control how zone changes are detected." },
  { key: "fastIntervalSec", label: "Fast check: while confirming a zone change (and when the speed-ups below are on), check GPS every (seconds)", type: "number", min: 5, max: 3600, int: true },
  { key: "confirmFixes", label: "Readings in a row needed to confirm a zone change", type: "number", min: 1, max: 10, int: true },
  { key: "maxAccuracyM", label: "Ignore readings less accurate than (m)", type: "number", min: 5, max: 500 },
  { key: "motionBoost", label: "Use the fast check for a minute when he starts moving", type: "checkbox" },
  { key: "edgeBoost", label: "Use the fast check near zone edges (with small zones this is on most of the time and costs battery)", type: "checkbox" },
  { key: "edgeBufferM", label: "'Near an edge' distance (m), only used when the edge speed-up is on", type: "number", min: 1, max: 500 },
  { key: "uploadOnZoneChange", label: "Send to the map right away when he changes zone (alerts are always instant)", type: "checkbox" },
  { heading: "Beacon (optional)" },
  { key: "beaconAddress", label: "Bluetooth address, e.g. AA:BB:CC:DD:EE:FF", type: "text" },
  { key: "beaconZone", label: "A strong beacon signal means he's in", type: "zone" },
  { key: "beaconRssi", label: "Strong = above this signal (dBm, closer to 0 = nearer)", type: "number", min: -120, max: -20, int: true },
];

const app = initializeApp(firebaseConfig);
const auth = getAuth(app);
const db = getFirestore(app);
const cfgRef = doc(db, "config", "collar");
const statusRef = doc(db, "status", "collar");

const $ = (id) => document.getElementById(id);

let config = normalizeConfig(null);
let draft = null;          // zones being edited: { zones: [...], outsideGpsSec, outsideUploadSec }
let zonesDirty = false;    // unsaved zone edits — don't overwrite them with incoming snapshots
let settingsDirty = false;
let editingId = null;      // zone whose shape is being drawn
let status = null;
let map, trailLayer, catMarker, accCircle, vertexLayer, shapeLayer;
let zoneShapes = {};
let unsubs = [];
let trailUnsub = null;
let lastPoints = [];
let centeredOnce = false;

// ------------------------------------------------------------------ config model

/** Firestore doc → config with defaults. Converts the old barn/house format to named zones. */
function normalizeConfig(data) {
  const d = data || {};
  const c = { ...DEFAULTS, ...d };
  if (!Array.isArray(d.zones)) {
    c.zones = legacyZones(d);
    if (d.outsideGpsSec == null && d.awayIntervalSec) c.outsideGpsSec = d.awayIntervalSec;
    if (d.outsideUploadSec == null && d.uploadIntervalSec) c.outsideUploadSec = d.uploadIntervalSec;
  }
  c.zones = c.zones.map((z, i) => ({
    ...ZONE_DEFAULTS, color: PALETTE[i % PALETTE.length], ...z,
    points: (z.points || []).map((p) => ({ lat: p.lat, lng: p.lng })),
  }));
  return c;
}

function legacyZones(d) {
  const out = [];
  const upload = d.uploadIntervalSec || 1800;
  if ((d.barn || []).length) {
    out.push({ id: "barn", name: "Barn", color: "#3fb950", points: d.barn, gpsSec: d.slowIntervalSec || 300, uploadSec: upload, alertEnter: 2, alertExit: 4 });
  }
  if ((d.house || []).length) {
    out.push({ id: "house", name: "House", color: "#f85149", points: d.house, gpsSec: d.awayIntervalSec || 60, uploadSec: upload, alertEnter: 4, alertExit: 3 });
  }
  return out;
}

/** Zone code (in status docs and trail points) → { name, color }. Handles old B/A/H codes. */
function zoneInfo(code) {
  const legacy = { BARN: "barn", B: "barn", HOUSE: "house", H: "house", AWAY: "O", A: "O", UNKNOWN: "?", OUTSIDE: "O" };
  const c = legacy[code] ?? code ?? "?";
  const z = config.zones.find((x) => x.id === c);
  if (z) return { code: c, name: z.name, color: z.color };
  if (c === "O") return { code: c, name: "Everywhere else", color: OUTSIDE_COLOR };
  return { code: "?", name: "Unsure", color: UNSURE_COLOR };
}

function loadDraft() {
  draft = {
    zones: config.zones.map((z) => ({ ...z, points: z.points.map((p) => ({ ...p })) })),
    outsideGpsSec: config.outsideGpsSec,
    outsideUploadSec: config.outsideUploadSec,
  };
  zonesDirty = false;
}

// ------------------------------------------------------------------ auth

$("signInBtn").onclick = async () => {
  $("signinError").textContent = "";
  try {
    await signInWithPopup(auth, new GoogleAuthProvider());
  } catch (e) {
    $("signinError").textContent = e.message;
  }
};
$("signOutBtn").onclick = () => signOut(auth);

onAuthStateChanged(auth, async (user) => {
  unsubs.forEach((u) => u());
  unsubs = [];
  if (!user) {
    $("app").hidden = true;
    $("signin").hidden = false;
    return;
  }
  try {
    const snap = await getDoc(cfgRef);
    config = normalizeConfig(snap.exists() ? snap.data() : null);
  } catch (e) {
    $("signinError").textContent =
      `${user.email} can't read the tracker data. Add this address to the family list in firestore.rules and deploy again.`;
    await signOut(auth);
    return;
  }
  $("signin").hidden = true;
  $("app").hidden = false;
  start();
});

// ------------------------------------------------------------------ map

function start() {
  if (!map) initMap();
  loadDraft();
  renderZonesTab();
  renderSchedule();
  renderSettings();
  renderLegend();
  $("catTitle").textContent = config.catName;

  unsubs.push(onSnapshot(statusRef, (snap) => {
    status = snap.exists() ? snap.data() : null;
    renderStatus();
    renderDebug();
  }));
  unsubs.push(onSnapshot(cfgRef, (snap) => {
    if (!snap.exists()) return;
    config = normalizeConfig(snap.data());
    $("catTitle").textContent = config.catName;
    if (!zonesDirty && !editingId) {
      loadDraft();
      renderZonesTab();
    }
    if (!settingsDirty) renderSettings();
    if (!scheduleDirty) renderSchedule();
    renderLegend();
    renderStatus();
    drawTrail();
  }));

  if (!$("dayPicker").value) $("dayPicker").value = todayKey();
  loadDay($("dayPicker").value);

  const all = config.zones.flatMap((z) => z.points);
  if (all.length >= 3) {
    map.fitBounds(L.latLngBounds(all).pad(0.4));
    centeredOnce = true;
  }
}

function initMap() {
  map = L.map("map", { zoomControl: true }).setView([39.8, -98.6], 4);
  const satellite = L.tileLayer(
    "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}",
    { maxZoom: 20, maxNativeZoom: 19, attribution: "Imagery © Esri, Maxar, Earthstar Geographics" },
  );
  const streets = L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
    maxZoom: 20, maxNativeZoom: 19, attribution: "© OpenStreetMap contributors",
  });
  satellite.addTo(map);
  L.control.layers({ Satellite: satellite, Map: streets }).addTo(map);
  L.control.scale({ imperial: true }).addTo(map);

  shapeLayer = L.layerGroup().addTo(map);
  trailLayer = L.layerGroup().addTo(map);
  vertexLayer = L.layerGroup().addTo(map);

  map.on("click", (e) => {
    const z = editingZone();
    if (!z) return;
    z.points.push({ lat: e.latlng.lat, lng: e.latlng.lng });
    zonesDirty = true;
    refreshZoneDrawing();
  });

  // If there are no zones yet, start near whoever is looking at the map.
  if (!config.zones.length && navigator.geolocation) {
    navigator.geolocation.getCurrentPosition(
      (pos) => { if (!centeredOnce) map.setView([pos.coords.latitude, pos.coords.longitude], 18); },
      () => {},
      { timeout: 8000 },
    );
  }
}

// ------------------------------------------------------------------ live status

function renderStatus() {
  if (!status || typeof status.lat !== "number") {
    $("zoneChip").textContent = "No data yet";
    $("seenChip").textContent = "Waiting for the collar";
    $("batChip").textContent = "–";
    return;
  }
  const zi = zoneInfo(status.zone);
  $("zoneChip").textContent = zi.name;
  $("zoneChip").style.color = zi.color;
  $("zoneChip").style.borderColor = zi.color;
  $("batChip").textContent = `🔋 ${status.bat ?? "?"}%`;
  updateSeenChip();

  const ll = [status.lat, status.lng];
  if (!catMarker) {
    catMarker = L.marker(ll, {
      icon: L.divIcon({ className: "catmarker", html: "🐈‍⬛", iconSize: [40, 40], iconAnchor: [20, 20] }),
      zIndexOffset: 1000,
    }).addTo(map);
    accCircle = L.circle(ll, { radius: status.acc || 10, color: "#58a6ff", weight: 1, fillOpacity: 0.08, interactive: false }).addTo(map);
  } else {
    catMarker.setLatLng(ll);
    accCircle.setLatLng(ll).setRadius(status.acc || 10);
  }
  const gps = status.gpsSec ? `<br>GPS every ${fmtSecs(status.gpsSec)}${status.mode === "fast" ? " (fast)" : ""}` : "";
  catMarker.bindPopup(
    `<b>${esc(config.catName)}</b><br>${esc(zi.name)}<br>GPS ±${Math.round(status.acc || 0)} m<br>` +
    `Fix at ${fmtTime(status.fixTime)}<br>Battery ${status.bat}%${gps}`,
  );
  if (!centeredOnce) {
    map.setView(ll, 18);
    centeredOnce = true;
  }
}

function updateSeenChip() {
  if (!status) return;
  // deviceTime = when the watch last uploaded. Uploads are batched, so "stale" means
  // overdue by more than 10 minutes past the expected upload interval.
  const t = status.deviceTime || status.fixTime;
  if (!t) return;
  const mins = Math.round((Date.now() - t) / 60000);
  const everyMin = Math.round((status.uploadIntervalSec || DEFAULTS.outsideUploadSec) / 60);
  // The watch also checks in without a GPS fix (e.g. under the barn roof); say so when the
  // position is much older than the check-in.
  const noFixMin = status.fixTime && status.deviceTime ? Math.round((Date.now() - status.fixTime) / 60000) : null;
  const paused = status.period === "paused";
  const gpsStale = !paused && noFixMin != null && noFixMin - mins > Math.max(20, 2 * Math.round((status.gpsSec || 300) / 60));
  const until = status.periodUntil ? ` until ${fmtClock(status.periodUntil)}` : "";
  const sched = paused ? ` · paused${until || (status.charging ? " (charging)" : "")}`
    : status.period === "night" ? ` · night mode${until}` : "";
  $("seenChip").textContent = (mins < 1 ? "Updated just now" : `Updated ${fmtAgo(mins)} ago`) +
    (gpsStale ? ` · no GPS for ${fmtAgo(noFixMin)}` : "") + sched;
  $("seenChip").title = `The collar currently sends its stored readings about every ${everyMin} min` +
    (gpsStale ? ". The position shown is from its last GPS fix; it may be indoors or under a roof." : "");
  $("seenChip").className = "chip" + (mins > everyMin + 10 || gpsStale ? " stale" : "");
}
setInterval(updateSeenChip, 30000);

$("centerBtn").onclick = () => {
  if (status && typeof status.lat === "number") map.setView([status.lat, status.lng], 19);
};

// ------------------------------------------------------------------ trail

function loadDay(day) {
  if (trailUnsub) trailUnsub();
  trailUnsub = onSnapshot(doc(db, "tracks", day), (snap) => {
    lastPoints = snap.exists() ? (snap.data().points || []) : [];
    drawTrail();
  });
}

// Accuracy ring for the trail dot whose popup is open — same look as the cat marker's ring.
let dotRing = null;
function showDotRing(p) {
  hideDotRing();
  dotRing = L.circle([p.lat, p.lng], {
    radius: p.acc || 10, color: "#58a6ff", weight: 1, fillOpacity: 0.08, interactive: false,
  }).addTo(map);
}
function hideDotRing() {
  if (dotRing) { dotRing.remove(); dotRing = null; }
}

function drawTrail() {
  if (!trailLayer) return;
  hideDotRing();
  const pts = lastPoints.slice().sort((a, b) => a.t - b.t).map((p) => ({ ...p, z: zoneInfo(p.z).code }));
  const limit = Number(config.maxAccuracyM) || DEFAULTS.maxAccuracyM;
  const shown = $("hideBad").checked ? pts.filter((p) => p.acc <= limit) : pts;
  trailLayer.clearLayers();
  const byAge = $("colorBy").value === "age";
  const t0 = shown[0]?.t, t1 = shown.at(-1)?.t;
  const age = (t) => (t1 > t0 ? (t - t0) / (t1 - t0) : 1); // 0 = oldest shown, 1 = newest
  if (shown.length > 1) {
    if (byAge) {
      // One segment per step so the line fades along with the points.
      for (let i = 1; i < shown.length; i++) {
        const a = shown[i - 1], b = shown[i];
        L.polyline([[a.lat, a.lng], [b.lat, b.lng]], { color: ageColor(age(b.t)), weight: 2.5, opacity: 0.8, interactive: false }).addTo(trailLayer);
      }
    } else {
      L.polyline(shown.map((p) => [p.lat, p.lng]), { color: "#ffffff", weight: 2, opacity: 0.55, interactive: false }).addTo(trailLayer);
    }
  }
  shown.forEach((p, i) => {
    const zi = zoneInfo(p.z);
    const newest = i === shown.length - 1;
    const style = byAge
      ? { radius: newest ? 6 : 4.5, color: "#ffffff", weight: 1, opacity: 0.8, fillColor: ageColor(age(p.t)), fillOpacity: 1 }
      : { radius: 4, color: zi.color, weight: 1, fillOpacity: 0.9 };
    L.circleMarker([p.lat, p.lng], style)
      .bindPopup(`${fmtTime(p.t)}<br>${esc(zi.name)}<br>GPS ±${Math.round(p.acc)} m<br>Battery ${p.bat}%` + readingHtml(p))
      .on("popupopen", () => showDotRing(p))
      .on("popupclose", hideDotRing)
      .addTo(trailLayer);
  });
  renderLegend(byAge ? { t0, t1 } : undefined);
  renderStats(pts, shown.length);
}

// Dark purple (old) → red → orange → pale yellow (new). Inferno-like, readable on satellite imagery.
const AGE_STOPS = ["#1b0c41", "#781c6d", "#c43c4e", "#f1731d", "#fcd225", "#fcffa4"];
function ageColor(f) {
  const x = Math.min(1, Math.max(0, f)) * (AGE_STOPS.length - 1);
  const i = Math.min(AGE_STOPS.length - 2, Math.floor(x));
  const k = x - i;
  const [a, b] = [AGE_STOPS[i], AGE_STOPS[i + 1]].map((h) => [1, 3, 5].map((j) => parseInt(h.slice(j, j + 2), 16)));
  return "#" + a.map((v, j) => Math.round(v + (b[j] - v) * k).toString(16).padStart(2, "0")).join("");
}

function renderStats(pts, shownCount) {
  const s = daySummary(pts);
  const rows = [
    ["Points", s.count ? `${s.count} (${shownCount} shown)` : "None"],
    ["First / last", s.count ? `${fmtTime(s.first)} – ${fmtTime(s.last)}` : "–"],
    ["Typical time between readings", s.medianGapMs == null ? "–" : fmtSecs(Math.round(s.medianGapMs / 1000))],
    ["Longest gap", s.maxGapMs == null ? "–" : fmtSecs(Math.round(s.maxGapMs / 1000))],
    ["Zone changes", s.changes],
  ];
  const codes = Object.keys(s.timeIn).sort((a, b) => s.timeIn[b] - s.timeIn[a]);
  for (const c of codes) {
    const zi = zoneInfo(c);
    const n = s.entries[c] || 0;
    rows.push([`<i class="swatch" style="background:${zi.color}"></i> ${esc(zi.name)}`,
      `${fmtDuration(s.timeIn[c])}${n ? ` · ${n} arrival${n === 1 ? "" : "s"}` : ""}`]);
  }
  rows.push(["Battery drain", s.drainPerHour == null ? "Need 2+ hours of data" :
    `${s.drainPerHour.toFixed(1)}%/hr ≈ ${Math.round(100 / s.drainPerHour)} hr per charge`]);
  $("stats").innerHTML = rows.map(([k, v]) => `<div>${k}</div><div>${v}</div>`).join("");
}

/** Zone legend, or (in age mode) a gradient bar with the day's time range — that one comes from drawTrail. */
function renderLegend(ages) {
  if ($("colorBy").value === "age") {
    if (!ages) return;
    const grad = `linear-gradient(to right, ${AGE_STOPS.join(", ")})`;
    $("legend").innerHTML = ages.t0 == null ? `<span>No points</span>` :
      `<div class="agebar" style="background:${grad}"></div>` +
      `<div class="ageends"><span>${fmtTime(ages.t0)} (older)</span><span>${fmtTime(ages.t1)} (newer)</span></div>`;
    return;
  }
  const items = [
    ...config.zones.map((z) => [z.color, z.name]),
    [OUTSIDE_COLOR, "Everywhere else"],
    [UNSURE_COLOR, "Unsure"],
  ];
  $("legend").innerHTML = items.map(([c, n]) => `<span><i style="background:${c}"></i>${esc(n)}</span>`).join("");
}

$("dayPicker").onchange = () => loadDay($("dayPicker").value);
$("hideBad").onchange = drawTrail;
try { $("colorBy").value = localStorage.getItem("colorBy") || "age"; } catch { /* storage blocked */ }
$("colorBy").onchange = () => {
  try { localStorage.setItem("colorBy", $("colorBy").value); } catch { /* storage blocked */ }
  drawTrail();
};
$("prevDay").onclick = () => shiftDay(-1);
$("nextDay").onclick = () => shiftDay(1);
function shiftDay(n) {
  const [y, m, d] = $("dayPicker").value.split("-").map(Number);
  const dt = new Date(y, m - 1, d + n);
  $("dayPicker").value = dateKey(dt);
  loadDay($("dayPicker").value);
}

// ------------------------------------------------------------------ zones tab

const editingZone = () => draft?.zones.find((z) => z.id === editingId) || null;

function newZoneId() {
  const s = Array.from(crypto.getRandomValues(new Uint8Array(5)), (b) => "abcdefghijkmnpqrstuvwxyz23456789"[b % 32]).join("");
  return `z${s}`;
}

function alertOptions(selected) {
  return ALERT_LEVELS.map(([v, label]) => `<option value="${v}"${v === Number(selected) ? " selected" : ""}>${label}</option>`).join("");
}

function zoneCardHtml(z) {
  const editing = z.id === editingId;
  return `<div class="zonecard${editing ? " editing" : ""}" data-id="${esc(z.id)}">
    <div class="zonehead">
      <input type="color" data-k="color" value="${esc(z.color)}" title="Color">
      <input type="text" data-k="name" value="${esc(z.name)}" placeholder="Zone name">
      <button type="button" data-act="edit">${editing ? "Done" : "Edit shape"}</button>
      <button type="button" data-act="del" class="danger" title="Delete zone">✕</button>
    </div>
    <div class="zonemeta" data-meta></div>
    <div class="grid2">
      <label class="field"><span>GPS every (min)</span><input type="number" step="any" min="0.1" data-k="gpsSec" value="${toMin(z.gpsSec)}"></label>
      <label class="field"><span>Send every (min)</span><input type="number" step="any" min="1" data-k="uploadSec" value="${toMin(z.uploadSec)}"></label>
      <label class="field"><span>When he arrives</span><select data-k="alertEnter">${alertOptions(z.alertEnter)}</select></label>
      <label class="field"><span>When he leaves</span><select data-k="alertExit">${alertOptions(z.alertExit)}</select></label>
    </div>
  </div>`;
}

function renderZonesTab() {
  if (!draft) return;
  $("zoneList").innerHTML = draft.zones.length
    ? draft.zones.map(zoneCardHtml).join("")
    : `<p class="note">No zones yet. Click <b>+ Add zone</b>, then click the map to outline an area.</p>`;
  $("outsideGps").value = toMin(draft.outsideGpsSec);
  $("outsideUpload").value = toMin(draft.outsideUploadSec);
  const z = editingZone();
  $("editBar").hidden = !z;
  if (z) $("editName").textContent = z.name || "zone";
  if (map) map.getContainer().style.cursor = z ? "crosshair" : "";
  refreshZoneDrawing();
}

/** Redraw shapes, vertex handles, per-zone corner/area text, and the gap warnings. */
function refreshZoneDrawing() {
  if (!map || !draft) return;
  shapeLayer.clearLayers();
  zoneShapes = {};
  for (const z of draft.zones) {
    if (!z.points.length) continue;
    const editing = z.id === editingId;
    const style = { color: z.color, weight: editing ? 3 : 2, fillOpacity: 0.12, interactive: false };
    const shape = z.points.length >= 3 ? L.polygon(z.points, style) : L.polyline(z.points, style);
    shape.addTo(shapeLayer);
    if (z.points.length >= 3) {
      shape.bindTooltip(esc(z.name || "Zone"), { permanent: true, direction: "center", className: "zonelabel" });
    }
    zoneShapes[z.id] = shape;
  }
  renderVertices();
  for (const z of draft.zones) {
    const el = document.querySelector(`.zonecard[data-id="${CSS.escape(z.id)}"] [data-meta]`);
    if (!el) continue;
    const a = zoneArea(z.points);
    el.innerHTML = z.points.length >= 3
      ? `${z.points.length} corners · about ${Math.round(a).toLocaleString()} m² (${(a / 4047).toFixed(2)} acres)`
      : `<span class="warn">Needs at least 3 corners${z.points.length ? ` (has ${z.points.length})` : ""}. Click <b>Edit shape</b>, then the map.</span>`;
  }
  updateGapInfo();
}

function renderVertices() {
  vertexLayer.clearLayers();
  const z = editingZone();
  if (!z) return;
  z.points.forEach((p, i) => {
    const m = L.marker(p, {
      draggable: true,
      icon: L.divIcon({ className: "", html: '<div class="vertex"></div>', iconSize: [14, 14], iconAnchor: [7, 7] }),
    }).addTo(vertexLayer);
    m.on("drag", (e) => {
      const ll = e.target.getLatLng();
      z.points[i] = { lat: ll.lat, lng: ll.lng };
      zoneShapes[z.id]?.setLatLngs(z.points);
    });
    m.on("dragend", () => { zonesDirty = true; refreshZoneDrawing(); });
    m.on("contextmenu", () => { z.points.splice(i, 1); zonesDirty = true; refreshZoneDrawing(); });
  });
}

function updateGapInfo() {
  const lines = [];
  const zs = draft.zones.filter((z) => z.points.length >= 3);
  for (let i = 0; i < zs.length; i++) {
    for (let j = i + 1; j < zs.length; j++) {
      const gap = zoneGap(zs[i].points, zs[j].points);
      const pair = `${esc(zs[i].name)} ↔ ${esc(zs[j].name)}`;
      if (gap === 0) lines.push(`<span class="warn">${pair}: overlap or touch. Where they overlap, the smaller zone wins.</span>`);
      else if (gap < 15) lines.push(`<span class="warn">${pair}: only ${Math.round(gap)} m apart. GPS jitter may cause false alerts.</span>`);
      else lines.push(`${pair}: <span class="ok">${Math.round(gap)} m apart</span>`);
    }
  }
  $("gapInfo").innerHTML = lines.join("<br>");
}

function setEditing(id) {
  editingId = id;
  renderZonesTab();
}

$("zoneList").addEventListener("input", (e) => {
  const card = e.target.closest(".zonecard");
  const k = e.target.dataset.k;
  if (!card || !k) return;
  const z = draft.zones.find((x) => x.id === card.dataset.id);
  if (!z) return;
  zonesDirty = true;
  if (k === "name" || k === "color") {
    z[k] = e.target.value;
    if (k === "name" && z.id === editingId) $("editName").textContent = z.name || "zone";
    refreshZoneDrawing();
  } else if (k === "gpsSec" || k === "uploadSec") {
    z[k] = Math.round(Number(e.target.value) * 60);
  } else if (k === "alertEnter" || k === "alertExit") {
    z[k] = Number(e.target.value);
  }
});

$("zoneList").addEventListener("click", (e) => {
  const btn = e.target.closest("button[data-act]");
  if (!btn) return;
  const id = btn.closest(".zonecard").dataset.id;
  const z = draft.zones.find((x) => x.id === id);
  if (btn.dataset.act === "edit") {
    setEditing(editingId === id ? null : id);
  } else if (btn.dataset.act === "del" && z && confirm(`Delete the zone "${z.name}"? (Takes effect when you save.)`)) {
    draft.zones = draft.zones.filter((x) => x.id !== id);
    if (editingId === id) editingId = null;
    zonesDirty = true;
    renderZonesTab();
  }
});

for (const [id, key] of [["outsideGps", "outsideGpsSec"], ["outsideUpload", "outsideUploadSec"]]) {
  $(id).addEventListener("input", (e) => {
    draft[key] = Math.round(Number(e.target.value) * 60);
    zonesDirty = true;
  });
}

$("addZone").onclick = () => {
  const n = draft.zones.length;
  const z = { id: newZoneId(), name: `Zone ${n + 1}`, color: PALETTE[n % PALETTE.length], points: [], ...ZONE_DEFAULTS };
  draft.zones.push(z);
  zonesDirty = true;
  setEditing(z.id);
  document.querySelector(`.zonecard[data-id="${CSS.escape(z.id)}"] input[data-k=name]`)?.select();
};
$("doneEdit").onclick = () => setEditing(null);
$("undoPt").onclick = () => {
  const z = editingZone();
  if (z && z.points.length) { z.points.pop(); zonesDirty = true; refreshZoneDrawing(); }
};
$("clearZone").onclick = () => {
  const z = editingZone();
  if (z && confirm(`Clear the shape of "${z.name}"?`)) { z.points = []; zonesDirty = true; refreshZoneDrawing(); }
};

function validateZones() {
  const okSec = (v, min) => Number.isFinite(v) && v >= min;
  for (const z of draft.zones) {
    const label = `"${z.name || "Unnamed zone"}"`;
    if (!z.name.trim()) return "Every zone needs a name.";
    if (z.points.length < 3) return `${label} needs at least 3 corners. Draw it or delete it.`;
    if (!okSec(z.gpsSec, MIN_GPS_SEC)) return `${label}: GPS needs to be at least ${MIN_GPS_SEC} seconds (0.17 min).`;
    if (!okSec(z.uploadSec, MIN_UPLOAD_SEC)) return `${label}: Send needs to be at least 1 minute.`;
  }
  if (!okSec(draft.outsideGpsSec, MIN_GPS_SEC)) return `Everywhere else: GPS needs to be at least ${MIN_GPS_SEC} seconds.`;
  if (!okSec(draft.outsideUploadSec, MIN_UPLOAD_SEC)) return "Everywhere else: Send needs to be at least 1 minute.";
  return null;
}

$("saveZones").onclick = async () => {
  const err = validateZones();
  if (err) {
    $("zoneMsg").innerHTML = `<span class="bad">${esc(err)}</span>`;
    return;
  }
  const round = (p) => ({ lat: +p.lat.toFixed(7), lng: +p.lng.toFixed(7) });
  const zones = draft.zones.map((z) => ({
    id: z.id, name: z.name.trim(), color: z.color, points: z.points.map(round),
    gpsSec: Math.round(z.gpsSec), uploadSec: Math.round(z.uploadSec),
    alertEnter: Number(z.alertEnter), alertExit: Number(z.alertExit),
  }));
  try {
    await setDoc(cfgRef, {
      zones,
      outsideGpsSec: Math.round(draft.outsideGpsSec),
      outsideUploadSec: Math.round(draft.outsideUploadSec),
      // Old single-zone-pair format, replaced by `zones`.
      barn: deleteField(), house: deleteField(),
      slowIntervalSec: deleteField(), awayIntervalSec: deleteField(), uploadIntervalSec: deleteField(),
    }, { merge: true });
    zonesDirty = false;
    editingId = null;
    $("zoneMsg").innerHTML = `<span class="ok">Saved.</span> ${pickupText()}`;
  } catch (e) {
    $("zoneMsg").innerHTML = `<span class="bad">Couldn't save: ${esc(e.message)}</span>`;
  }
};

// ------------------------------------------------------------------ schedule tab

let scheduleDirty = false;

function offRowHtml(w) {
  return `<div class="row offrow">
    <input type="time" data-k="start" value="${esc(w.start || "")}"><span>to</span>
    <input type="time" data-k="end" value="${esc(w.end || "")}">
    <button type="button" class="danger" data-act="del" title="Remove">✕</button></div>`;
}

function renderSchedule() {
  const n = config.night || DEFAULTS.night;
  $("nightEnabled").checked = !!config.nightEnabled;
  $("nightStart").value = n.start || DEFAULTS.night.start;
  $("nightEnd").value = n.end || DEFAULTS.night.end;
  $("nightGps").value = toMin(config.nightGpsSec);
  $("nightUpload").value = toMin(config.nightUploadSec);
  $("nightAlerts").value = config.nightAlerts || "same";
  $("pauseWhileCharging").checked = !!config.pauseWhileCharging;
  const offs = Array.isArray(config.offTimes) ? config.offTimes : [];
  $("offList").innerHTML = offs.length ? offs.map(offRowHtml).join("") : `<p class="note" data-empty>No off times.</p>`;
  scheduleDirty = false;
}

$("tab-schedule").addEventListener("input", () => { scheduleDirty = true; });
$("addOff").onclick = () => {
  $("offList").querySelector("[data-empty]")?.remove();
  $("offList").insertAdjacentHTML("beforeend", offRowHtml({ start: "22:00", end: "06:00" }));
  scheduleDirty = true;
};
$("offList").addEventListener("click", (e) => {
  if (!e.target.closest("[data-act=del]")) return;
  e.target.closest(".offrow").remove();
  scheduleDirty = true;
});

$("saveSchedule").onclick = async () => {
  const bad = (msg) => { $("scheduleMsg").innerHTML = `<span class="bad">${esc(msg)}</span>`; };
  const night = { start: $("nightStart").value, end: $("nightEnd").value };
  const nightGpsSec = Math.round(Number($("nightGps").value) * 60);
  const nightUploadSec = Math.round(Number($("nightUpload").value) * 60);
  if ($("nightEnabled").checked) {
    if (!night.start || !night.end) return bad("Set when night starts and ends.");
    if (night.start === night.end) return bad("Night can't start and end at the same time.");
  }
  if (!Number.isFinite(nightGpsSec) || nightGpsSec < MIN_GPS_SEC) return bad(`Night GPS needs to be at least ${MIN_GPS_SEC} seconds.`);
  if (!Number.isFinite(nightUploadSec) || nightUploadSec < MIN_UPLOAD_SEC) return bad("Night send needs to be at least 1 minute.");
  const offTimes = [];
  for (const row of $("offList").querySelectorAll(".offrow")) {
    const w = { start: row.querySelector("[data-k=start]").value, end: row.querySelector("[data-k=end]").value };
    if (!w.start || !w.end) return bad("Every off time needs a start and an end.");
    if (w.start === w.end) return bad(`Off time ${w.start}–${w.end} starts and ends at the same time.`);
    offTimes.push(w);
  }
  try {
    await setDoc(cfgRef, {
      nightEnabled: $("nightEnabled").checked, night: night.start && night.end ? night : DEFAULTS.night,
      nightGpsSec, nightUploadSec, nightAlerts: $("nightAlerts").value,
      offTimes, pauseWhileCharging: $("pauseWhileCharging").checked,
    }, { merge: true });
    scheduleDirty = false;
    $("scheduleMsg").innerHTML = `<span class="ok">Saved.</span> ${pickupText()}`;
  } catch (e) {
    bad(`Couldn't save: ${e.message}`);
  }
};

// ------------------------------------------------------------------ debug

/** Rough meaning of the mean satellite signal strength (dB-Hz). */
function signalWord(cn) {
  if (cn == null || cn < 0) return "";
  return cn >= 30 ? "strong" : cn >= 22 ? "fair" : "weak (roof, body or ground in the way?)";
}

/** Debug lines for a trail point: how the reading went (points from app v1.1 on). */
function readingHtml(p) {
  if (p.a0 == null) return "";
  const parts = [`first ±${Math.round(p.a0)} m, kept best of ${p.n} in ${p.hs}s`];
  if (p.vis != null) parts.push(`${p.sv} of ${p.vis} satellites used`);
  if (p.vis != null && p.cn != null) parts.push(`signal ${p.cn} dB-Hz, ${signalWord(p.cn)}`);
  if (p.net) parts.push(netText(p));
  return `<br><span class="dim">${esc(parts.join(" · "))}</span>`;
}

/** "LTE, cell 2/4 (-108 dBm)" from a point's net / lv / rsrp fields. */
function netText(p) {
  const name = { cell: "LTE", wifi: "Wi-Fi", phone: "phone (Bluetooth)", none: "no connection" }[p.net] || p.net;
  return `on ${name}` + (p.lv != null ? `, cell ${p.lv}/4` : "") + (p.rsrp ? ` (${p.rsrp} dBm)` : "");
}

function fmtStamp(t) {
  if (!t) return "–";
  const d = new Date(t);
  const sameDay = d.toDateString() === new Date().toDateString();
  return d.toLocaleString([], sameDay ? { hour: "numeric", minute: "2-digit" }
    : { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
}

function renderDebug() {
  const box = $("debugBox");
  if (!box) return;
  const d = status?.debug;
  if (!d) {
    box.innerHTML = `<p class="note">No debug info yet. It appears after the watch (app v1.1 or later) uploads.</p>`;
    return;
  }
  const r = d.lastReading;
  const yes = (v, good) => (v === good ? "yes" : `<span class="bad">${v ? "yes" : "no"}</span>`);
  const rows = [
    ["Watch app", `v${esc(d.version)} (built ${esc(String(d.build).replace("T", " "))})`],
    ["Tracking since", fmtStamp(d.startedAt)],
    ["Watch restarted", fmtStamp(d.bootAt)],
    ["GPS now", status.gpsSec ? `every ${fmtDur(status.gpsSec)}${status.mode === "fast" ? " (fast check)" : ""}` : "off"],
    ["Last reading", r ? `${fmtStamp(r.t)}: first ±${Math.round(r.a0)} m → kept ±${Math.round(r.acc)} m (best of ${r.n} in ${r.hs}s)` : "none since start"],
    ["Satellites / signal", r && r.vis != null ? `${r.sv} used of ${r.vis} heard · ${r.cn} dB-Hz ${signalWord(r.cn)}` : "–"],
    ["Connection", d.netText ? esc(d.netText) : "–"],
    ["Location on", yes(d.locationOn, true)],
    ["Battery Saver", d.powerSave ? `<span class="bad">on (limits GPS)</span>` : "off"],
    ["Battery exemption", yes(d.batteryExempt, true)],
    ["Readings / uploads", `${d.readings} / ${d.uploads}${d.uploadFails ? ` · <span class="bad">${d.uploadFails} failed</span>` : ""}`],
    ["Waiting on watch", `${d.unsent ?? 0} points`],
  ];
  const log = (d.log || []).slice().reverse()
    .map((e) => `<div><span class="dim">${esc(fmtStamp(e.t))}</span> ${esc(e.m)}</div>`).join("");
  box.innerHTML = `<div class="stats">${rows.map(([k, v]) => `<div>${k}</div><div>${v}</div>`).join("")}</div>` +
    `<details><summary>Watch event log (newest first)</summary><div class="debuglog">${log || "empty"}</div></details>` +
    `<p class="note">As of the watch's last upload (${fmtStamp(status.deviceTime)}).</p>`;
}

/** 300 → "5 min", 45 → "45 s". */
function fmtDur(sec) {
  return sec >= 60 && sec % 60 === 0 ? `${sec / 60} min` : `${sec} s`;
}

// ------------------------------------------------------------------ settings tab

function renderSettings() {
  const form = $("settingsForm");
  let html = "";
  for (const f of FIELDS) {
    if (f.heading) { html += `<h3>${esc(f.heading)}</h3>`; continue; }
    if (f.note) { html += `<p class="note">${esc(f.note)}</p>`; continue; }
    const v = config[f.key] ?? DEFAULTS[f.key];
    if (f.type === "checkbox") {
      html += `<label class="check"><input type="checkbox" name="${f.key}" ${v ? "checked" : ""}> ${f.label}</label>`;
    } else if (f.type === "zone") {
      const opts = config.zones.map((z) => `<option value="${esc(z.id)}"${z.id === v ? " selected" : ""}>${esc(z.name)}</option>`).join("");
      html += `<label class="field"><span>${f.label}</span><select name="${f.key}">${opts || '<option value="">(draw a zone first)</option>'}</select></label>`;
    } else {
      const range = f.type === "number" ? ` step="any"${f.min != null ? ` min="${f.min}"` : ""}${f.max != null ? ` max="${f.max}"` : ""}` : "";
      html += `<label class="field"><span>${f.label}</span><div class="row"><input type="${f.type}"${range} name="${f.key}" value="${esc(String(v))}">` +
        (f.gen ? `<button type="button" id="genTopic">New</button>` : "") + `</div></label>`;
    }
  }
  form.innerHTML = html;
  settingsDirty = false;
  $("genTopic").onclick = () => {
    const rand = crypto.getRandomValues(new Uint8Array(9));
    const s = Array.from(rand, (b) => "abcdefghijkmnpqrstuvwxyz23456789"[b % 32]).join("");
    form.elements.ntfyTopic.value = `${(config.catName || "cat").toLowerCase().replace(/[^a-z0-9]/g, "")}-${s}`;
    settingsDirty = true;
  };
}
$("settingsForm").addEventListener("input", () => { settingsDirty = true; });

/** Returns { values } or { error } — never saves out-of-range numbers. */
function readSettings() {
  const form = $("settingsForm");
  const out = {};
  for (const f of FIELDS) {
    if (!f.key) continue;
    const el = form.elements[f.key];
    if (f.type === "checkbox") { out[f.key] = el.checked; continue; }
    if (f.type === "number") {
      const n = Number(el.value);
      const name = f.label.replace(/\s*\(.*$/, "");
      if (el.value.trim() === "" || !Number.isFinite(n)) return { error: `"${name}" needs a number.` };
      if (f.int && !Number.isInteger(n)) return { error: `"${name}" needs a whole number.` };
      if ((f.min != null && n < f.min) || (f.max != null && n > f.max)) {
        return { error: `"${name}" must be between ${f.min} and ${f.max}.` };
      }
      out[f.key] = n;
      continue;
    }
    out[f.key] = el.value.trim();
    if (f.required && !out[f.key]) return { error: `"${f.label}" can't be empty.` };
  }
  if (out.ntfyTopic && !/^[A-Za-z0-9_-]{1,64}$/.test(out.ntfyTopic)) {
    return { error: "The ntfy topic can only use letters, numbers, - and _." };
  }
  if (out.beaconAddress && !/^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$/.test(out.beaconAddress)) {
    return { error: "The beacon address should look like AA:BB:CC:DD:EE:FF." };
  }
  return { values: out };
}

$("saveSettings").onclick = async () => {
  const r = readSettings();
  if (r.error) {
    $("saveMsg").innerHTML = `<span class="bad">${esc(r.error)}</span>`;
    return;
  }
  try {
    await setDoc(cfgRef, r.values, { merge: true });
    settingsDirty = false;
    $("saveMsg").innerHTML = `<span class="ok">Saved.</span> ${pickupText()}`;
  } catch (e) {
    $("saveMsg").innerHTML = `<span class="bad">Couldn't save: ${esc(e.message)}</span>`;
  }
};

$("testAlert").onclick = async () => {
  const form = $("settingsForm");
  const topic = form.elements.ntfyTopic.value.trim();
  const server = form.elements.ntfyServer.value.trim() || DEFAULTS.ntfyServer;
  const name = form.elements.catName.value.trim() || "Cat";
  if (!topic) { $("saveMsg").textContent = "Set an ntfy topic first."; return; }
  try {
    const r = await fetch(`${server.replace(/\/$/, "")}/${encodeURIComponent(topic)}`, {
      method: "POST",
      body: "Test from the map page. The collar sends alerts like this.",
      headers: { Title: `${name} tracker test`, Tags: "cat" },
    });
    $("saveMsg").innerHTML = r.ok
      ? `<span class="ok">Sent.</span> Check the ntfy app on your phone.`
      : `<span class="bad">ntfy answered ${r.status}.</span>`;
  } catch (e) {
    $("saveMsg").innerHTML = `<span class="bad">Couldn't reach ntfy: ${esc(e.message)}</span>`;
  }
};

// ------------------------------------------------------------------ tabs & helpers

/** The watch reads settings at each upload, using the interval it currently has. */
function pickupText() {
  const sec = status?.uploadIntervalSec || DEFAULTS.outsideUploadSec;
  return `The collar picks this up at its next upload (within about ${fmtSecs(sec)}), or right away if you tap <b>Sync now</b> on the watch.`;
}

document.querySelectorAll("nav button").forEach((b) => {
  b.onclick = () => {
    document.querySelectorAll("nav button").forEach((x) => x.classList.toggle("active", x === b));
    for (const t of ["trail", "zones", "schedule", "settings"]) $(`tab-${t}`).hidden = t !== b.dataset.tab;
    if (b.dataset.tab !== "zones" && editingId) setEditing(null);
    setTimeout(() => map && map.invalidateSize(), 50);
  };
});

const toMin = (sec) => +(Number(sec) / 60).toFixed(2);
function fmtSecs(sec) {
  if (sec < 60) return `${sec} s`;
  if (sec < 3600) return `${+(sec / 60).toFixed(1)} min`;
  return `${+(sec / 3600).toFixed(1)} hr`;
}
function dateKey(d) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}
function todayKey() { return dateKey(new Date()); }
function fmtTime(t) {
  if (!t) return "–";
  return new Date(t).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
}
/** "21:00" → "9:00 PM" in the viewer's locale. */
function fmtClock(hhmm) {
  const [h, m] = String(hhmm).split(":").map(Number);
  if (!Number.isFinite(h) || !Number.isFinite(m)) return hhmm;
  return new Date(2000, 0, 1, h, m).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
}
function fmtAgo(mins) {
  if (mins < 60) return `${mins} min`;
  const h = Math.floor(mins / 60);
  return h < 48 ? `${h} hr` : `${Math.floor(h / 24)} days`;
}
function fmtDuration(ms) {
  const mins = Math.round(ms / 60000);
  if (mins < 60) return `${mins} min`;
  return `${Math.floor(mins / 60)} hr ${mins % 60} min`;
}
function esc(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

// Small geometry helpers (metres, local flat projection). Mirrors Geo.kt on the watch.

export function projector(ref) {
  const k = 111320;
  const kx = k * Math.cos((ref.lat * Math.PI) / 180);
  return (p) => [(p.lng - ref.lng) * kx, (p.lat - ref.lat) * k];
}

export function pointInPoly([x, y], poly) {
  let inside = false;
  for (let i = 0, j = poly.length - 1; i < poly.length; j = i++) {
    const [xi, yi] = poly[i];
    const [xj, yj] = poly[j];
    if ((yi > y) !== (yj > y) && x < ((xj - xi) * (y - yi)) / (yj - yi) + xi) inside = !inside;
  }
  return inside;
}

export function segDist([px, py], [ax, ay], [bx, by]) {
  const dx = bx - ax, dy = by - ay;
  const len2 = dx * dx + dy * dy;
  let t = len2 === 0 ? 0 : ((px - ax) * dx + (py - ay) * dy) / len2;
  t = Math.max(0, Math.min(1, t));
  return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
}

function segmentsCross(a, b, c, d) {
  const o = (p, q, r) => Math.sign((q[0] - p[0]) * (r[1] - p[1]) - (q[1] - p[1]) * (r[0] - p[0]));
  return o(a, b, c) !== o(a, b, d) && o(c, d, a) !== o(c, d, b);
}

/** Smallest distance in metres between two zones; 0 if they touch or overlap; null if either is incomplete. */
export function zoneGap(A, B) {
  if (!A || !B || A.length < 3 || B.length < 3) return null;
  const f = projector(A[0]);
  const a = A.map(f), b = B.map(f);
  if (a.some((p) => pointInPoly(p, b)) || b.some((p) => pointInPoly(p, a))) return 0;
  let best = Infinity;
  for (let i = 0; i < a.length; i++) {
    const a1 = a[i], a2 = a[(i + 1) % a.length];
    for (let j = 0; j < b.length; j++) {
      const b1 = b[j], b2 = b[(j + 1) % b.length];
      if (segmentsCross(a1, a2, b1, b2)) return 0;
      best = Math.min(best, segDist(a1, b1, b2), segDist(a2, b1, b2), segDist(b1, a1, a2), segDist(b2, a1, a2));
    }
  }
  return best;
}

/** Approximate area in square metres. */
export function zoneArea(A) {
  if (!A || A.length < 3) return 0;
  const f = projector(A[0]);
  const p = A.map(f);
  let s = 0;
  for (let i = 0; i < p.length; i++) {
    const [x1, y1] = p[i], [x2, y2] = p[(i + 1) % p.length];
    s += x1 * y2 - x2 * y1;
  }
  return Math.abs(s) / 2;
}

/**
 * Summary numbers for one day's points. `p.z` is a zone code: a zone id, 'O' (outside all zones)
 * or '?' (unsure). Callers should map legacy codes (B/A/H) to ids first.
 *  - timeIn[code]: approx. ms spent there (gaps over 70 min are treated as "no data")
 *  - entries[code]: how many times he arrived there
 *  - medianGapMs / maxGapMs: time between readings, i.e. how often the watch actually took a fix
 */
export function daySummary(points) {
  const pts = points.slice().sort((x, y) => x.t - y.t);
  const out = {
    count: pts.length, first: pts[0]?.t, last: pts.at(-1)?.t,
    changes: 0, timeIn: {}, entries: {}, medianGapMs: null, maxGapMs: null, drainPerHour: null,
  };
  const maxCredit = 70 * 60e3;
  const gaps = [];
  let prevZone = null;
  let drop = 0, dropMs = 0;
  for (let i = 0; i < pts.length; i++) {
    const p = pts[i];
    if (p.z !== '?') {
      if (prevZone !== null && p.z !== prevZone) {
        out.changes++;
        out.entries[p.z] = (out.entries[p.z] || 0) + 1;
      }
      prevZone = p.z;
    }
    if (i > 0) {
      const q = pts[i - 1];
      const gap = p.t - q.t;
      gaps.push(gap);
      if (q.z !== '?' && gap < maxCredit) out.timeIn[q.z] = (out.timeIn[q.z] || 0) + gap;
      if (typeof p.bat === 'number' && typeof q.bat === 'number' && p.bat >= 0 && q.bat >= 0 &&
          p.bat <= q.bat && gap < maxCredit) {
        drop += q.bat - p.bat;
        dropMs += gap;
      }
    }
  }
  if (gaps.length) {
    const sorted = gaps.slice().sort((a, b) => a - b);
    out.medianGapMs = sorted[Math.floor(sorted.length / 2)];
    out.maxGapMs = sorted.at(-1);
  }
  if (dropMs > 2 * 3600e3) out.drainPerHour = drop / (dropMs / 3600e3);
  return out;
}

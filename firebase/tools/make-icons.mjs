// Generates the app icon SVGs for the map page.
//   node firebase/tools/make-icons.mjs
// Writes firebase/web/icons/icon.svg (rounded, for favicon/any) and icon-full.svg
// (full-bleed square, for maskable Android icons and the iPhone home screen).
// PNGs are rasterized from these (see README "App icon").
import { writeFileSync, mkdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

// "Signal" palette: teal background, chartreuse eyes.
const p = {
  bg: "#0c6a5d", ring: "#1a8574", eL: "#e0fa5e", eD: "#9cc822", ear: "#2f2e3d", nose: "#3f3a4a", wh: "#d6fff6",
  s: ["#07090b", "#0f1216", "#171b20", "#21262d", "#2d343d"],
};

// Left half of the face as [points, shade]; the right half is mirrored one shade darker.
const TUFTS = [
  [[[98, 318], [50, 336], [104, 354]], 2],
  [[[104, 360], [62, 394], [130, 392]], 1],
  [[[138, 402], [116, 438], [178, 424]], 1],
];
const FACETS = [
  [[[128, 70], [104, 250], [157, 209]], 3], [[[128, 70], [157, 209], [210, 168]], 2],
  [[[256, 150], [210, 168], [256, 235]], 2], [[[210, 168], [104, 250], [150, 300]], 3],
  [[[210, 168], [150, 300], [256, 235]], 2], [[[104, 250], [96, 335], [150, 300]], 4],
  [[[150, 300], [256, 235], [256, 345]], 1], [[[150, 300], [96, 335], [215, 380]], 3],
  [[[150, 300], [215, 380], [256, 345]], 2], [[[96, 335], [165, 420], [215, 380]], 2],
  [[[165, 420], [215, 380], [256, 452]], 1], [[[215, 380], [256, 345], [256, 452]], 1],
];

const mirror = (pts) => pts.map(([x, y]) => [512 - x, y]);
const poly = (pts, fill, extra = "") =>
  `<polygon points="${pts.map((q) => q.join(",")).join(" ")}" fill="${fill}" stroke="${fill}" stroke-width="1.2" stroke-linejoin="round"${extra}/>`;

function catSvg({ rounded }) {
  const out = [];
  out.push(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">`);
  if (rounded) out.push(`<defs><clipPath id="r"><rect width="512" height="512" rx="112"/></clipPath></defs><g clip-path="url(#r)">`);
  else out.push(`<g>`);
  out.push(`<rect width="512" height="512" fill="${p.bg}"/>`);
  out.push(`<circle cx="256" cy="282" r="214" fill="none" stroke="${p.ring}" stroke-width="7"/>`);
  out.push(`<circle cx="256" cy="282" r="246" fill="none" stroke="${p.ring}" stroke-width="5" opacity=".6"/>`);
  for (const [a, b] of [[[200, 362], [70, 330]], [[200, 374], [74, 382]]]) {
    for (const [a2, b2] of [[a, b], [[512 - a[0], a[1]], [512 - b[0], b[1]]]]) {
      out.push(`<line x1="${a2[0]}" y1="${a2[1]}" x2="${b2[0]}" y2="${b2[1]}" stroke="${p.wh}" stroke-width="3" stroke-linecap="round" opacity=".5"/>`);
    }
  }
  for (const [pts, s] of [...TUFTS, ...FACETS]) {
    out.push(poly(pts, p.s[s]), poly(mirror(pts), p.s[Math.max(0, s - 1)]));
  }
  const ear = [[138, 108], [124, 215], [192, 178]];
  out.push(poly(ear, p.ear), poly(mirror(ear), p.ear));
  const bridge = [[256, 232], [238, 268], [256, 338]];
  out.push(poly(bridge, p.s[3]), poly(mirror(bridge), p.s[2]));
  const brow = [[118, 244], [242, 264], [226, 298], [142, 262]];
  out.push(poly(brow, p.s[4]), poly(mirror(brow), p.s[3]));
  const up = [[142, 262], [190, 276], [226, 298]];
  const lo = [[142, 262], [226, 298], [178, 306]];
  const pupil = [[186, 279], [190, 291], [186, 303], [182, 291]];
  out.push(poly(up, p.eL), poly(lo, p.eD), poly(pupil, "#050507"), poly([[197, 283], [205, 287], [198, 291]], "#ffffff", ' opacity=".9"'));
  out.push(poly(mirror(up), p.eL), poly(mirror(lo), p.eD), poly(mirror(pupil), "#050507"), poly([[315, 283], [307, 287], [314, 291]], "#ffffff", ' opacity=".9"'));
  out.push(poly([[236, 340], [276, 340], [256, 362]], p.nose));
  out.push(`<path d="M256 362V374M256 374L234 388M256 374L278 388" fill="none" stroke="${p.s[4]}" stroke-width="4" stroke-linecap="round" stroke-linejoin="round"/>`);
  out.push(`</g></svg>`);
  return out.join("\n") + "\n";
}

const dir = join(dirname(fileURLToPath(import.meta.url)), "..", "web", "icons");
mkdirSync(dir, { recursive: true });
writeFileSync(join(dir, "icon.svg"), catSvg({ rounded: true }));
writeFileSync(join(dir, "icon-full.svg"), catSvg({ rounded: false }));
console.log("Wrote", dir);

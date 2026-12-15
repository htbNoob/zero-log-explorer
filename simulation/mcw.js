'use strict';
// In-app photon Monte Carlo (same physics as mc.c): photoelectric absorption + Compton (Klein-Nishina).
// Runs in a Web Worker; also loadable in Node for testing.
var MC = (function () {
  let NG = 0, LE0 = 0, LSPAN = 1;
  const LPE = {}, LCO = {};
  function init(xs) {
    NG = xs.n; LE0 = Math.log(xs.E0); LSPAN = Math.log(xs.E1) - LE0;
    for (const k in xs.m) { LPE[k] = Float64Array.from(xs.m[k].pe, Math.log); LCO[k] = Float64Array.from(xs.m[k].co, Math.log); }
  }
  let MPE = 0, MCO = 0;
  function mu(m, rho, E) {
    if (!m) { MPE = MCO = 0; return; }
    let f = (Math.log(E) - LE0) / LSPAN * (NG - 1), i = f | 0; if (i < 0) i = 0; if (i > NG - 2) i = NG - 2; const t = f - i;
    const a = LPE[m], b = LCO[m];
    MPE = rho * Math.exp(a[i] + (a[i + 1] - a[i]) * t); MCO = rho * Math.exp(b[i] + (b[i + 1] - b[i]) * t);
  }
  const R = Math.random;
  let CTH = 0;
  function compton(E) {
    const k = E / 510.99895, e0 = 1 / (1 + 2 * k), e02 = e0 * e0, a1 = -Math.log(e0), a2 = a1 + 0.5 * (1 - e02);
    let eps, eps2, onec, g;
    do {
      if (a1 / a2 > R()) { eps = Math.exp(-a1 * R()); eps2 = eps * eps; } else { eps2 = e02 + (1 - e02) * R(); eps = Math.sqrt(eps2); }
      onec = (1 - eps) / (eps * k); const s2 = onec * (2 - onec); g = 1 - eps * s2 / (1 + eps2);
    } while (g < R());
    CTH = 1 - onec; return eps * E;
  }
  function rotate(u, c) {
    const s = Math.sqrt(Math.max(0, 1 - c * c)), ph = 2 * Math.PI * R(), cp = Math.cos(ph), sp = Math.sin(ph), ux = u[0], uy = u[1], uz = u[2];
    if (Math.abs(uz) > 0.99999) { u[0] = s * cp; u[1] = s * sp; u[2] = c * (uz > 0 ? 1 : -1); }
    else { const t = Math.sqrt(1 - uz * uz); u[0] = s * (ux * uz * cp - uy * sp) / t + ux * c; u[1] = s * (uy * uz * cp + ux * sp) / t + uy * c; u[2] = -s * cp * t + uz * c; }
    const n = Math.hypot(u[0], u[1], u[2]); u[0] /= n; u[1] /= n; u[2] /= n;
  }
  function isodir(u) { const z = 2 * R() - 1, p = 2 * Math.PI * R(), s = Math.sqrt(1 - z * z); u[0] = s * Math.cos(p); u[1] = s * Math.sin(p); u[2] = z; }
  const inbox = (lo, hi, p) => p[0] > lo[0] && p[0] < hi[0] && p[1] > lo[1] && p[1] < hi[1] && p[2] > lo[2] && p[2] < hi[2];
  function exitbox(lo, hi, p, u) { let t = 1e30; for (let i = 0; i < 3; i++) { if (u[i] > 0) t = Math.min(t, (hi[i] - p[i]) / u[i]); else if (u[i] < 0) t = Math.min(t, (lo[i] - p[i]) / u[i]); } return t; }
  function enterbox(lo, hi, p, u) {
    let t0 = -1e30, t1 = 1e30;
    for (let i = 0; i < 3; i++) {
      if (Math.abs(u[i]) < 1e-15) { if (p[i] <= lo[i] || p[i] >= hi[i]) return 1e30; continue; }
      let a = (lo[i] - p[i]) / u[i], c = (hi[i] - p[i]) / u[i]; if (a > c) { const z = a; a = c; c = z; }
      if (a > t0) t0 = a; if (c < t1) t1 = c;
    }
    return (t1 >= t0 && t0 > 0) ? t0 : 1e30;
  }
  const ECUT = 20, NB = 1600, BW = 2;
  const bin = E => { const b = (E / BW) | 0; return b < 0 ? 0 : (b >= NB ? NB - 1 : b); };
  // sources: [{lines:[[E,y]...], S:weight}] -> sampler returning [seriesIndex, E]
  function sampler(src) {
    const tot = src.reduce((a, s) => a + s.S, 0), cs = [], cl = [];
    let c = 0; for (const s of src) { c += s.S / tot; cs.push(c); let y = 0; const ys = s.lines.reduce((a, l) => a + l[1], 0); cl.push(s.lines.map(l => (y += l[1] / ys))); }
    return function () { const r = R(); let i = 0; while (i < cs.length - 1 && r > cs[i]) i++; const q = R(), L = cl[i]; let j = 0; while (j < L.length - 1 && q > L[j]) j++; return [i, src[i].lines[j][0]]; };
  }
  function newScore(ns) { const a = [], b = []; for (let i = 0; i < ns; i++) { a.push(new Float64Array(NB)); b.push(new Float64Array(NB)); } return { tot: a, unc: b }; }

  // ---- detector: counts per unit fluence for a frontal beam ----
  function det(E0, N, T, caseMM) {
    const a = 0.7, b = a + caseMM / 10, lo1 = [-a, -a, -a], hi1 = [a, a, a], lo2 = [-b, -b, -b], hi2 = [b, b, b], half = b + 0.05, area = (2 * half) ** 2;
    let cnt = 0; const p = [0, 0, 0], u = [0, 0, 0];
    for (let n = 0; n < N; n++) {
      p[0] = -b - 0.01; p[1] = (R() - 0.5) * 2 * half; p[2] = (R() - 0.5) * 2 * half; u[0] = 1; u[1] = 0; u[2] = 0;
      let E = E0, dep = 0;
      for (let it = 0; it < 10000; it++) {
        const reg = inbox(lo1, hi1, p) ? 2 : (inbox(lo2, hi2, p) ? 1 : 0);
        let d;
        if (reg === 2) d = exitbox(lo1, hi1, p, u);
        else if (reg === 1) d = Math.min(enterbox(lo1, hi1, p, u), exitbox(lo2, hi2, p, u));
        else { d = enterbox(lo2, hi2, p, u); if (d >= 1e29) break; for (let i = 0; i < 3; i++) p[i] += u[i] * (d + 1e-9); continue; }
        if (reg === 2) mu('polystyrene', 1.05, E); else mu('polycarbonate', 1.2, E);
        const mt = MPE + MCO, s = -Math.log(R()) / mt;
        if (s >= d) { for (let i = 0; i < 3; i++) p[i] += u[i] * (d + 1e-9); continue; }
        for (let i = 0; i < 3; i++) p[i] += u[i] * s;
        if (R() * mt < MPE) { if (reg === 2) dep += E; break; }
        const E2 = compton(E); if (reg === 2) dep += E - E2; E = E2; rotate(u, CTH);
        if (E < ECUT) { if (reg === 2) dep += E; break; }
      }
      if (dep > T) cnt++;
    }
    return cnt / N * area;
  }

  // ---- layered z geometry (ground, single wall) ----
  function layered(P, n, sc) {
    // P.layers [{lo,hi,m,rho}], P.planes [z], P.src (sampler), P.zsrc() -> z
    const L = P.layers, planes = P.planes, smp = P.smp, u = [0, 0, 0];
    const layerAt = z => { for (let i = 0; i < L.length; i++) if (z > L[i].lo && z < L[i].hi) return i; return -1; };
    const nextEdge = (z, uz) => { let best = 1e30; for (const l of L) for (const e of [l.lo, l.hi]) { const d = (e - z) / uz; if (d > 1e-12 && d < best) best = d; } return best; };
    for (let k = 0; k < n; k++) {
      const pk = smp(); const s = pk[0]; let E = pk[1], z = P.zsrc(s), uz = 2 * R() - 1, scat = 0;
      const score = (z0, z1) => { for (const zp of planes) if ((z0 < zp && z1 >= zp) || (z0 > zp && z1 <= zp)) { const w = 1 / Math.abs(uz), b = bin(E); sc.tot[s][b] += w; if (!scat) sc.unc[s][b] += w; } };
      for (let it = 0; it < 100000; it++) {
        const li = layerAt(z), d = nextEdge(z, uz);
        if (li < 0) { const z1 = d >= 1e29 ? (uz > 0 ? 1e12 : -1e12) : z + uz * (d + 1e-9); score(z, z1); if (d >= 1e29) break; z = z1; continue; }
        mu(L[li].m, L[li].rho, E); const mt = MPE + MCO, st = -Math.log(R()) / mt;
        if (st >= d) { const z1 = z + uz * (d + 1e-9); score(z, z1); z = z1; continue; }
        const z1 = z + uz * st; score(z, z1); z = z1;
        if (R() * mt < MPE) break;
        E = compton(E); scat = 1; u[0] = Math.sqrt(Math.max(0, 1 - uz * uz)); u[1] = 0; u[2] = uz; rotate(u, CTH); uz = u[2];
        if (E < ECUT) break; if (Math.abs(uz) < 1e-9) uz = 1e-9;
      }
    }
  }

  // ---- room: box shell of material around an empty room; track length in a sphere ----
  function room(P, n, sc) {
    const lo = [0, 0, 0], hi = [P.L, P.W, P.H], t = P.t, olo = [-t, -t, -t], ohi = [P.L + t, P.W + t, P.H + t], c = P.c, r = P.r, smp = P.smp;
    const p = [0, 0, 0], u = [0, 0, 0];
    for (let k = 0; k < n; k++) {
      do { for (let i = 0; i < 3; i++) p[i] = olo[i] + (ohi[i] - olo[i]) * R(); } while (inbox(lo, hi, p));
      isodir(u); const pk = smp(), s = pk[0]; let E = pk[1], scat = 0;
      for (let it = 0; it < 100000; it++) {
        if (inbox(lo, hi, p)) {
          const d = exitbox(lo, hi, p, u);
          const qx = p[0] - c[0], qy = p[1] - c[1], qz = p[2] - c[2], bq = qx * u[0] + qy * u[1] + qz * u[2], cq = qx * qx + qy * qy + qz * qz - r * r, disc = bq * bq - cq;
          if (disc > 0) { const sq = Math.sqrt(disc); let t0 = -bq - sq, t1 = -bq + sq; if (t0 < 0) t0 = 0; if (t1 > d) t1 = d; if (t1 > t0) { const b = bin(E); sc.tot[s][b] += t1 - t0; if (!scat) sc.unc[s][b] += t1 - t0; } }
          for (let i = 0; i < 3; i++) p[i] += u[i] * (d + 1e-7); continue;
        }
        if (!inbox(olo, ohi, p)) break;
        const d = Math.min(enterbox(lo, hi, p, u), exitbox(olo, ohi, p, u));
        mu(P.m, P.rho, E); const mt = MPE + MCO, st = -Math.log(R()) / mt;
        if (st >= d) { for (let i = 0; i < 3; i++) p[i] += u[i] * (d + 1e-7); continue; }
        for (let i = 0; i < 3; i++) p[i] += u[i] * st;
        if (R() * mt < MPE) break;
        E = compton(E); scat = 1; rotate(u, CTH); if (E < ECUT) break;
      }
    }
  }

  // ---- finite wall (box of material), detector sphere in front of it ----
  function wallbox(P, n, sc) {
    const lo = [0, 0, 0], hi = [P.W, P.t, P.H], c = P.c, r = P.r, smp = P.smp, p = [0, 0, 0], u = [0, 0, 0];
    // importance sampling over the wall face: density ~ 1/(rho^2 + d0^2) around the point facing the detector,
    // weighted back to a uniform source so the estimate stays unbiased
    const A = P.W * P.H, d0 = Math.max(1, c[1] - P.t / 2), rmax = Math.hypot(Math.max(c[0], P.W - c[0]), Math.max(c[2], P.H - c[2])), Lm = Math.log((rmax * rmax + d0 * d0) / (d0 * d0));
    for (let k = 0; k < n; k++) {
      const rr = d0 * Math.sqrt(Math.exp(R() * Lm) - 1), ph = 2 * Math.PI * R();
      p[0] = c[0] + rr * Math.cos(ph); p[2] = c[2] + rr * Math.sin(ph); p[1] = P.t * R();
      if (p[0] <= 0 || p[0] >= P.W || p[2] <= 0 || p[2] >= P.H) continue;
      const wgt = Math.PI * Lm * (rr * rr + d0 * d0) / A;
      isodir(u); const pk = smp(), s = pk[0]; let E = pk[1], scat = 0;
      for (let it = 0; it < 100000; it++) {
        if (!inbox(lo, hi, p)) { // a ray leaving a convex box never comes back: score the chord and stop
          const qx = p[0] - c[0], qy = p[1] - c[1], qz = p[2] - c[2], bq = qx * u[0] + qy * u[1] + qz * u[2], cq = qx * qx + qy * qy + qz * qz - r * r, disc = bq * bq - cq;
          if (disc > 0) { const sq = Math.sqrt(disc); let t0 = -bq - sq; const t1 = -bq + sq; if (t0 < 0) t0 = 0; if (t1 > t0) { const b = bin(E); sc.tot[s][b] += (t1 - t0) * wgt; if (!scat) sc.unc[s][b] += (t1 - t0) * wgt; } }
          break;
        }
        const d = exitbox(lo, hi, p, u); mu(P.m, P.rho, E); const mt = MPE + MCO, st = -Math.log(R()) / mt;
        if (st >= d) { for (let i = 0; i < 3; i++) p[i] += u[i] * (d + 1e-7); continue; }
        for (let i = 0; i < 3; i++) p[i] += u[i] * st;
        if (R() * mt < MPE) break;
        E = compton(E); scat = 1; rotate(u, CTH); if (E < ECUT) break;
      }
    }
  }

  // ---- point source, slab shield in front of the detector: scattered part only (unscattered is added analytically) ----
  function point(P, n, sc) {
    const D = P.D, z2 = D - P.gap, z1 = z2 - P.t, rd = P.rd, smp = P.smp, u = [0, 0, 0], p = [0, 0, 0];
    if (!(P.t > 0)) return;
    const Rl = Math.max(5, 4 * (P.gap + P.t) + 3), ca = z1 / Math.sqrt(z1 * z1 + Rl * Rl), fc = (1 - ca) / 2;
    for (let k = 0; k < n; k++) {
      const pk = smp(), s = pk[0]; let E = pk[1];
      const ct = 1 - R() * (1 - ca), st = Math.sqrt(1 - ct * ct), ph = 2 * Math.PI * R();
      u[0] = st * Math.cos(ph); u[1] = st * Math.sin(ph); u[2] = ct;
      const d0 = z1 / u[2]; p[0] = u[0] * d0; p[1] = u[1] * d0; p[2] = z1 + 1e-9;
      let scat = 0;
      for (let it = 0; it < 100000; it++) {
        if (p[2] >= z2) { // left the shield forwards: straight to infinity, score the detector chord if scattered
          if (scat) {
            const qx = p[0], qy = p[1], qz = p[2] - D, bq = qx * u[0] + qy * u[1] + qz * u[2], cq = qx * qx + qy * qy + qz * qz - rd * rd, disc = bq * bq - cq;
            if (disc > 0) { const sq = Math.sqrt(disc); let t0 = -bq - sq; const t1 = -bq + sq; if (t0 < 0) t0 = 0; if (t1 > t0) sc.tot[s][bin(E)] += (t1 - t0) * fc; }
          }
          break;
        }
        if (p[2] <= z1) break;
        const d = u[2] > 0 ? (z2 - p[2]) / u[2] : (u[2] < 0 ? (z1 - p[2]) / u[2] : 1e30);
        mu(P.m, P.rho, E); const mt = MPE + MCO, stp = -Math.log(R()) / mt;
        if (stp >= d) { for (let i = 0; i < 3; i++) p[i] += u[i] * (d + 1e-9); continue; }
        for (let i = 0; i < 3; i++) p[i] += u[i] * stp;
        if (R() * mt < MPE) break;
        E = compton(E); scat = 1; rotate(u, CTH); if (E < ECUT) break;
      }
    }
  }
  return { init, det, layered, room, wallbox, point, sampler, newScore, NB, BW, mu: (m, rho, E) => { mu(m, rho, E); return MPE + MCO; } };
})();

if (typeof self !== 'undefined' && typeof self.postMessage === 'function' && typeof window === 'undefined') {
  let STOP = false;
  self.onmessage = e => {
    const m = e.data;
    if (m.type === 'init') { MC.init(m.xs); return; }
    if (m.type === 'stop') { STOP = true; return; }
    if (m.type === 'det') {
      STOP = false; const out = []; let i = 0;
      const step = () => {
        if (STOP || i >= m.E.length) { self.postMessage({ type: 'detdone', id: m.id, E: m.E.slice(0, out.length), R: out, stopped: STOP }); return; }
        out.push(MC.det(m.E[i], m.N, m.T, m.caseMM)); i++;
        self.postMessage({ type: 'progress', id: m.id, done: i, total: m.E.length }); setTimeout(step, 0);
      };
      step(); return;
    }
    if (m.type === 'run') {
      STOP = false; const P = m.P, smp = MC.sampler(P.src), sc = MC.newScore(P.src.length); P.smp = smp;
      if (P.zs) { const fz = P.zs.map(z => z.exp ? () => -(z.beta / z.rho) * (-Math.log(Math.random())) : () => z.lo + (z.hi - z.lo) * Math.random()); P.zsrc = i => fz[i](); }
      const fn = MC[m.mode]; let done = 0; const B = m.batch || 20000, batches = [];
      const step = () => {
        if (STOP || done >= m.N) { self.postMessage({ type: 'done', id: m.id, N: done, tot: sc.tot, unc: sc.unc, batches, stopped: STOP }); return; }
        const n = Math.min(B, m.N - done), prev = sc.tot.map(a => a.slice());
        fn(P, n, sc); done += n;
        // per-batch folded estimates for the error bar
        let dose = 0, cnt = 0; for (let s = 0; s < sc.tot.length; s++) for (let b = 0; b < MC.NB; b++) { const v = sc.tot[s][b] - prev[s][b]; if (v) { dose += v * m.hb[b]; cnt += v * m.rb[b]; } }
        batches.push([dose / n, cnt / n]);
        self.postMessage({ type: 'progress', id: m.id, done, total: m.N }); setTimeout(step, 0);
      };
      step();
    }
  };
}
if (typeof module !== 'undefined') module.exports = MC;

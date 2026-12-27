/* Shapes DAG layout. Pure, iterative and safe for deep/large payloads.
 * Exact-recursive artifacts are already DAGs. Local class/WL quotients may
 * contain cycles, so a deterministic DFS marks back edges for layering only;
 * every original edge remains in the returned graph. */

import { computeSccLayout } from "./scc-layout.js";

const R_MIN = 7, R_MAX = 42;
const X_GAP = 30;
const Y_GAP = 76;
const ROW_GAP = 56;

const METRIC = {
  shallow: s => s.st,
  count: s => s.count,
  roots: s => s.roots,
};

export function computeShapesLayout(nodesIn = [], edgesIn = [], metric = "shallow") {
  if (!Array.isArray(nodesIn) || !Array.isArray(edgesIn))
    throw new TypeError("shapes layout expects node and edge arrays");
  const mv = METRIC[metric] || METRIC.shallow;
  const N = nodesIn.map(s => ({ ...s }));
  if (!N.length)
    return { nodes: N, edges: [], width: 0, height: 0, layerCount: 0, emax: 1, layoutMode: "dag" };

  const mvals = N.map(mv);
  let mmax = 1;
  for (let i = 0; i < mvals.length; i++) if (mvals[i] > mmax) mmax = mvals[i];
  N.forEach((nd, u) => {
    nd.rad = Math.max(R_MIN, Math.min(R_MAX, R_MIN + (R_MAX - R_MIN) * Math.sqrt(mvals[u] / mmax)));
    nd.hw = nd.rad; nd.hh = nd.rad;
    if (nd.kind === "scc" && !nd.sccComplete) {
      throw new Error(`SCC ${nd.id} has no complete member graph; re-analyze with the current pipeline.`);
    }
    if (nd.sccComplete) {
      nd.scc = computeSccLayout(nd.members);
      nd.hw = nd.scc.width / 2; nd.hh = nd.scc.height / 2;
      nd.rad = Math.hypot(nd.hw, nd.hh);
    }
  });

  const E = edgesIn;
  const kids = N.map(() => []), parents = N.map(() => []), outEdges = N.map(() => []);
  for (let i = 0; i < E.length; i++) {
    const [s, t] = E[i];
    if (s === t) continue;
    kids[s].push(t); parents[t].push(s); outEdges[s].push(i);
  }

  const back = new Set(), color = new Uint8Array(N.length);
  const starts = [...N.keys()].sort((a, b) => mvals[b] - mvals[a]);
  for (const start of starts) {
    if (color[start]) continue;
    color[start] = 1;
    const stack = [[start, 0]];
    while (stack.length) {
      const frame = stack[stack.length - 1], u = frame[0];
      if (frame[1] < kids[u].length) {
        const offset = frame[1]++, v = kids[u][offset], edgeIndex = outEdges[u][offset];
        if (color[v] === 0) { color[v] = 1; stack.push([v, 0]); }
        else if (color[v] === 1) back.add(edgeIndex);
      } else { color[u] = 2; stack.pop(); }
    }
  }

  // Longest-path ranks via Kahn's algorithm over the cycle-broken graph.
  const layer = new Array(N.length).fill(0);
  const indeg = new Int32Array(N.length);
  for (let i = 0; i < E.length; i++) {
    const [s, t] = E[i];
    if (s !== t && !back.has(i)) indeg[t]++;
  }
  let frontier = [];
  for (let u = 0; u < N.length; u++) if (indeg[u] === 0) frontier.push(u);
  while (frontier.length) {
    const next = [];
    for (const u of frontier) {
      const lu = layer[u] + 1;
      for (let offset = 0; offset < kids[u].length; offset++) {
        if (back.has(outEdges[u][offset])) continue;
        const v = kids[u][offset];
        if (lu > layer[v]) layer[v] = lu;
        if (--indeg[v] === 0) next.push(v);
      }
    }
    frontier = next;
  }
  N.forEach((nd, u) => { nd.layer = layer[u]; });

  const byLayer = [];
  N.forEach((nd, u) => { (byLayer[nd.layer] = byLayer[nd.layer] || []).push(u); });
  for (const l of byLayer) l.sort((a, b) => mvals[b] - mvals[a]);
  const pos = new Map();
  byLayer.forEach(l => l.forEach((u, i) => pos.set(u, i)));
  const sweep = down => {
    const idxs = down ? [...byLayer.keys()] : [...byLayer.keys()].reverse();
    for (const li of idxs) {
      const l = byLayer[li];
      const keyed = l.map(u => {
        const rel = down ? parents[u] : kids[u];
        const bc = rel.length && pos.has(rel[0])
          ? rel.reduce((a, v) => a + (pos.get(v) ?? 0), 0) / rel.length : null;
        return [u, bc];
      });
      keyed.sort((a, b) => (a[1] === null) - (b[1] === null) || (a[1] ?? 0) - (b[1] ?? 0)
                          || mvals[b[0]] - mvals[a[0]]);
      byLayer[li] = keyed.map(k => k[0]);
      for (let i = 0; i < keyed.length; i++) pos.set(keyed[i][0], i);
    }
  };
  sweep(true); sweep(false); sweep(true);

  // Wrap wide ranks toward a balanced world while retaining one top-down DAG.
  let area = 0;
  for (const l of byLayer) {
    if (!l || !l.length) continue;
    for (const u of l) area += (2 * N[u].hw + X_GAP) * (2 * N[u].hh + ROW_GAP);
  }
  const measure = wrapW => {
    let w = 0, h = 0;
    for (const l of byLayer) {
      if (!l || !l.length) continue;
      let rowW = 0, rowH = 0, layerH = 0;
      for (const u of l) {
        const nd = N[u], uw = 2 * nd.hw + X_GAP, uh = 2 * nd.hh;
        if (rowW && rowW + uw > wrapW) {
          layerH += rowH + ROW_GAP;
          if (rowW - X_GAP > w) w = rowW - X_GAP;
          rowW = 0; rowH = 0;
        }
        rowW += uw;
        if (uh > rowH) rowH = uh;
      }
      layerH += rowH + ROW_GAP;
      if (rowW - X_GAP > w) w = rowW - X_GAP;
      h += layerH + Y_GAP;
    }
    return { w, h };
  };
  let balancedW = Math.max(1200, Math.sqrt(area));
  let bounds = measure(balancedW);
  for (let i = 0; i < 3 && bounds.h > balancedW * 1.25; i++) {
    balancedW = Math.max(1200, Math.sqrt(balancedW * bounds.h));
    bounds = measure(balancedW);
  }

  const layerRows = byLayer.map(l => {
    if (!l || !l.length) return [];
    const rows = [];
    let ns = [], w = 0, h = 0;
    for (const u of l) {
      const uw = 2 * N[u].hw + X_GAP;
      if (ns.length && w + uw > balancedW) { rows.push({ ns, w: w - X_GAP, h }); ns = []; w = 0; h = 0; }
      if (2 * N[u].hh > h) h = 2 * N[u].hh;
      ns.push(u); w += uw;
    }
    if (ns.length) rows.push({ ns, w: w - X_GAP, h });
    return rows;
  });
  let worldW = 0;
  for (const rows of layerRows) for (const row of rows) worldW = Math.max(worldW, row.w);
  let y = 30;
  for (const rows of layerRows) {
    for (const row of rows) {
      let x = 30 + Math.max(0, (worldW - row.w) / 2);
      const cy = y + row.h / 2;
      for (const u of row.ns) {
        x += N[u].hw;
        N[u].x = x; N[u].y = cy;
        x += N[u].hw + X_GAP;
      }
      y += row.h + ROW_GAP;
    }
    if (rows.length) y += Y_GAP;
  }

  let emax = 1;
  const edges = E.map(([s, t, mult], edgeIndex) => {
    const a = N[s], b = N[t];
    const y1 = a.y + a.hh + 2, y2 = b.y - b.hh - 4;
    const total = a.edgesTotal ? mult : a.edgesPerMember ? mult * a.count
      : mult * Math.max(1, Math.floor(a.count / a.sccSize));
    if (total > emax) emax = total;
    return { s, t, mult, total, mx: (a.x + b.x) / 2, my: (y1 + y2) / 2,
      cyc: s === t || back.has(edgeIndex) };
  });

  return { nodes: N, edges, width: worldW + 60, height: y, layerCount: byLayer.length, emax,
    cycleCount: edges.filter(e => e.cyc).length, layoutMode: "dag" };
}

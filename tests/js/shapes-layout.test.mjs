import test from "node:test";
import assert from "node:assert/strict";
import { computeShapesLayout } from "../../web/viz/shapes/layout.js";
import { countNodeOverlaps } from "../../web/viz/shapes/positioned-layout.js";

function node(id, extra = {}) {
  return { id, label: `C${id}`, kind: "node", count: 1, st: 10,
    roots: 0, sccSize: 1, edgesPerMember: true, ...extra };
}

test("empty layout is finite and invalid containers fail clearly", () => {
  assert.deepEqual(computeShapesLayout(), {
    nodes: [], edges: [], width: 0, height: 0, layerCount: 0, emax: 1, layoutMode: "dag",
  });
  assert.throws(() => computeShapesLayout(null, []), /node and edge arrays/);
  assert.throws(() => computeShapesLayout([], null), /node and edge arrays/);
});

test("single-node layout works without mutating input", () => {
  const input = [node(0, { st: 100, roots: 1 })];
  const snapshot = structuredClone(input);
  const result = computeShapesLayout(input, [], "shallow");
  assert.deepEqual(input, snapshot);
  assert.equal(result.layerCount, 1);
  assert.equal(result.layoutMode, "dag");
  assert.equal(result.edges.length, 0);
  assert.equal(result.nodes[0].layer, 0);
  assert.ok(result.nodes[0].rad >= 7);
  assert.ok(Number.isFinite(result.nodes[0].x));
  assert.ok(Number.isFinite(result.nodes[0].y));
  assert.ok(result.width > 0 && result.height > 0);
});

test("deep chains are layered iteratively without recursion", () => {
  const count = 20000;
  const nodes = Array.from({ length: count }, (_, i) => node(i));
  const edges = Array.from({ length: count - 1 }, (_, i) => [i, i + 1, 1]);
  const result = computeShapesLayout(nodes, edges, "count");
  assert.equal(result.layerCount, count);
  assert.equal(result.layoutMode, "dag");
  assert.equal(result.nodes[count - 1].layer, count - 1);
  assert.equal(result.edges.length, count - 1);
  assert.ok(Number.isFinite(result.width));
  assert.ok(Number.isFinite(result.height));
});

test("DAG keeps moderate ranks in one global downward sequence", () => {
  const levels = 20, width = 4;
  const nodes = Array.from({ length: levels * width }, (_, i) => node(i));
  const edges = [];
  for (let l = 0; l < levels - 1; l++) {
    for (let x = 0; x < width; x++) edges.push([l * width + x, (l + 1) * width + x, 1]);
  }
  const result = computeShapesLayout(nodes, edges, "count");
  assert.equal(result.layoutMode, "dag");
  const bands = Array.from({ length: levels }, () => []);
  for (const nd of result.nodes) bands[nd.layer].push(nd);
  let previousBottom = -Infinity;
  for (const band of bands) {
    assert.equal(new Set(band.map(nd => nd.y)).size, 1, "moderate ranks stay on one row");
    const top = Math.min(...band.map(nd => nd.y - nd.hh));
    assert.ok(top > previousBottom, "rank bands never reset to the top of another column");
    previousBottom = Math.max(...band.map(nd => nd.y + nd.hh));
  }
  for (const e of result.edges)
    assert.ok(result.nodes[e.t].y > result.nodes[e.s].y, "every DAG edge points downward");

});

test("extreme-wide ranks wrap toward a balanced world without folding columns", () => {
  const nodes = Array.from({ length: 2500 }, (_, i) => node(i));
  const result = computeShapesLayout(nodes, [], "count", "dag");
  assert.equal(result.layoutMode, "dag");
  assert.equal(result.layerCount, 1);
  assert.ok(new Set(result.nodes.map(nd => nd.y)).size > 1, "the extreme rank wraps");
  assert.ok(result.width < result.height * 8 && result.height < result.width * 8,
    "wrapping balances the world instead of emitting a 100k-wide strip");
  assert.equal(computeShapesLayout(nodes, [], "count").layoutMode, "dag",
    "auto keeps the strict DAG when wrapping alone can balance it");
});

test("parallel edges retain exact totals for both multiplicity modes", () => {
  const nodes = [
    node(0, { count: 120, sccSize: 4, edgesPerMember: false }),
    node(1),
    node(2, { count: 5, edgesPerMember: true }),
    node(3),
  ];
  const result = computeShapesLayout(nodes, [
    [0, 1, 7],
    [0, 1, 3],
    [2, 3, 3],
    [1, 1, 99],
  ], "shallow");
  assert.equal(result.edges.length, 4, "exact-total self-loops stay visible in the payload");
  assert.equal(result.edges[0].total, 7 * Math.floor(120 / 4));
  assert.equal(result.edges[1].total, 3 * Math.floor(120 / 4));
  assert.equal(result.edges[2].total, 15);
  assert.equal(result.edges[3].total, 99);
  assert.equal(result.edges.reduce((sum, e) => sum + e.total, 0), 414);
  assert.equal(result.emax, 210);
  assert.equal(result.cycleCount, 1);
});

test("absolute totals need no instance multiplication and cycles still layer", () => {
  const nodes = [
    node(0, { count: 100, edgesPerMember: false, edgesTotal: true }),
    node(1, { count: 50, edgesPerMember: false, edgesTotal: true }),
  ];
  const result = computeShapesLayout(nodes, [[0, 1, 7], [1, 0, 3], [0, 0, 11]], "shallow");
  assert.deepEqual(result.edges.map(e => e.total), [7, 3, 11]);
  assert.equal(result.cycleCount, 2);
  assert.ok(result.nodes.some(nd => nd.layer > 0), "one non-back edge still forms a layer");
});

test("DAG uses longest-path layers for local and exact quotients", () => {
  const nodes = [0, 1, 2, 3].map(id => node(id, { edgesTotal: true }));
  const edges = [[0, 3, 1], [0, 1, 1], [1, 2, 1], [2, 3, 1]];
  const dag = computeShapesLayout(nodes, edges, "count");
  assert.equal(dag.nodes[3].layer, 3);
  assert.equal(dag.layoutMode, "dag");
});

test("complete SCCs become structured containers while legacy SCCs stay circular", () => {
  const complete = node(0, { kind: "scc", sccSize: 2, sccComplete: true,
    members: [
      { label: "A", short: "A", cat: "other", internal: [[1, 1]] },
      { label: "B", short: "B", cat: "other", internal: [[0, 1]] },
    ] });
  const legacy = node(1, { kind: "scc", sccSize: 2, sccComplete: false });
  const result = computeShapesLayout([complete, legacy], [[0, 1, 1]], "shallow");
  assert.equal(result.nodes[0].scc.edges.length, 2);
  assert.ok(result.nodes[0].hw > 0 && result.nodes[0].hh > 0);
  assert.equal(result.nodes[0].rad, Math.hypot(result.nodes[0].hw, result.nodes[0].hh));
  assert.equal(result.nodes[1].scc, undefined);
  assert.equal(result.nodes[1].hw, result.nodes[1].rad);
  assert.equal(result.nodes[1].hh, result.nodes[1].rad);
});

test("zero-valued metrics still produce finite radii and coordinates", () => {
  const result = computeShapesLayout([
    node(0, { roots: 0 }), node(1, { roots: 0 }),
  ], [[0, 1, 1]], "roots");
  for (const nd of result.nodes) {
    assert.ok(Number.isFinite(nd.rad));
    assert.ok(Number.isFinite(nd.x));
    assert.ok(Number.isFinite(nd.y));
  }
});

test("swept overlap counting matches pairwise checks without quadratic sparse-graph work", () => {
  const nodes = Array.from({ length: 100 }, (_, id) => ({
    id, x: (id * 37) % 31, y: (id * 19) % 29, hw: 1, hh: 1,
  }));
  let expected = 0;
  for (let a = 0; a < nodes.length; a++) {
    for (let b = a + 1; b < nodes.length; b++) {
      if (Math.abs(nodes[a].x - nodes[b].x) < 2 && Math.abs(nodes[a].y - nodes[b].y) < 2) expected++;
    }
  }
  assert.equal(countNodeOverlaps(nodes), expected);
  const separated = Array.from({ length: 6000 }, (_, id) => ({ id, x: id * 4, y: 0, hw: 1, hh: 1 }));
  assert.equal(countNodeOverlaps(separated), 0);
});

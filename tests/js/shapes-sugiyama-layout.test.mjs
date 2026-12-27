import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { computeShapesLayout } from "../../web/viz/shapes/layout.js";
import { applySugiyamaLayout, sugiyamaInput } from "../../web/viz/shapes/sugiyama-layout.js";
import { computeSugiyamaLayout } from "../../web/viz/shapes/sugiyama-engine.js";

const originalFetch = globalThis.fetch;
globalThis.fetch = async (resource, options) => {
  const url = resource instanceof URL ? resource : new URL(String(resource));
  if (url.protocol === "file:") {
    return new Response(readFileSync(url.pathname), {
      status: 200, headers: { "Content-Type": "application/wasm" },
    });
  }
  return originalFetch(resource, options);
};

function node(id, extra = {}) {
  return { id, label: `C${id}`, short: `C${id}`, kind: "node", count: 1,
    st: 10, smin: 10, smax: 10, roots: 0, sccSize: 1,
    edgesPerMember: false, edgesTotal: true, ...extra };
}

async function layout(nodes, edges) {
  const base = computeShapesLayout(nodes, edges, "count");
  const result = await computeSugiyamaLayout(sugiyamaInput(base));
  return { base, result, placed: applySugiyamaLayout(base, result) };
}

function orientation(a, b, c) {
  return (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x);
}

function crosses(a, b, c, d) {
  const abC = orientation(a, b, c), abD = orientation(a, b, d);
  const cdA = orientation(c, d, a), cdB = orientation(c, d, b);
  return ((abC > 0 && abD < 0) || (abC < 0 && abD > 0)) &&
    ((cdA > 0 && cdB < 0) || (cdA < 0 && cdB > 0));
}

function crossingCount(graph) {
  let count = 0;
  for (let i = 0; i < graph.edges.length; i++) {
    const first = graph.edges[i];
    for (let j = i + 1; j < graph.edges.length; j++) {
      const second = graph.edges[j];
      if (first.s === second.s || first.s === second.t || first.t === second.s || first.t === second.t) continue;
      if (crosses(graph.nodes[first.s], graph.nodes[first.t],
        graph.nodes[second.s], graph.nodes[second.t])) count++;
    }
  }
  return count;
}

function assertSeparated(graph) {
  assert.equal(graph.overlapCount, 0);
  for (let i = 0; i < graph.nodes.length; i++) {
    const a = graph.nodes[i];
    assert.ok(Number.isFinite(a.x) && Number.isFinite(a.y));
    for (let j = i + 1; j < graph.nodes.length; j++) {
      const b = graph.nodes[j];
      assert.ok(Math.abs(a.x - b.x) >= a.hw + b.hw || Math.abs(a.y - b.y) >= a.hh + b.hh,
        `nodes ${a.id} and ${b.id} overlap`);
    }
  }
}

test("optimal component decrossing is deterministic and keeps every edge total", async () => {
  const nodes = [0, 1, 2, 3, 4].map(node);
  const edges = [[0, 2, 2], [0, 3, 3], [1, 2, 5], [1, 3, 7]];
  const { base, result, placed } = await layout(nodes, edges);
  const repeat = applySugiyamaLayout(base, await computeSugiyamaLayout(sugiyamaInput(base)));
  assert.equal(result.optimalComponentCount, 1);
  assert.equal(result.componentCount, 2);
  // K2,2 needs one crossing when both ranks are drawn as straight parallel rows.
  assert.equal(crossingCount(placed), 1);
  assert.deepEqual(placed.nodes.map(n => [n.x, n.y]), repeat.nodes.map(n => [n.x, n.y]));
  assert.equal(placed.layoutMode, "sugiyama");
  assert.equal(placed.edges.length, edges.length);
  assert.equal(placed.edges.reduce((sum, edge) => sum + edge.total, 0), 17);
  assertSeparated(placed);
});

test("disconnected components have an explicit gap and isolated nodes stay finite", async () => {
  const { placed } = await layout([0, 1, 2, 3, 4].map(node),
    [[0, 2, 1], [0, 3, 1], [1, 2, 1], [1, 3, 1]]);
  const isolate = placed.nodes[4], connected = placed.nodes.slice(0, 4);
  const minX = Math.min(...connected.map(n => n.x - n.hw));
  const minY = Math.min(...connected.map(n => n.y - n.hh));
  const maxX = Math.max(...connected.map(n => n.x + n.hw));
  const maxY = Math.max(...connected.map(n => n.y + n.hh));
  const gap = Math.max(minX - (isolate.x + isolate.hw), isolate.x - isolate.hw - maxX,
    minY - (isolate.y + isolate.hh), isolate.y - isolate.hh - maxY);
  assert.ok(gap >= 60 - 1e-7, `component gap ${gap} should be at least 60`);
  assertSeparated(placed);
});

test("larger components use downward ELK placement without overlaps", async () => {
  const nodes = Array.from({ length: 60 }, (_, id) => node(id));
  const edges = Array.from({ length: 59 }, (_, id) => [id, id + 1, 1]);
  const { base, result, placed } = await layout(nodes, edges);
  const repeat = applySugiyamaLayout(base, await computeSugiyamaLayout(sugiyamaInput(base)));
  assert.equal(result.optimalComponentCount, 0);
  assert.equal(placed.edges.length, 59);
  assert.deepEqual(placed.nodes.map(n => [n.x, n.y]), repeat.nodes.map(n => [n.x, n.y]));
  for (const edge of placed.edges) assert.ok(placed.nodes[edge.t].y > placed.nodes[edge.s].y);
  assertSeparated(placed);
});

test("cyclic quotients use ELK directly and retain every edge", async () => {
  const { base, result, placed } = await layout([0, 1, 2].map(node),
    [[0, 1, 2], [1, 0, 3], [1, 2, 4], [2, 2, 5]]);
  assert.ok(base.edges.some(edge => edge.cyc));
  assert.equal(result.cyclicComponentCount, 1);
  assert.equal(placed.edges.length, 4);
  assert.equal(placed.edges.reduce((sum, edge) => sum + edge.total, 0), 14);
  assertSeparated(placed);
});

test("deep cyclic components stay iterative through ELK", async () => {
  const size = 20000;
  const nodes = Array.from({ length: size }, (_, id) => node(id));
  const edges = Array.from({ length: size }, (_, id) => [id, (id + 1) % size, 1]);
  const { result, placed } = await layout(nodes, edges);
  assert.equal(result.cyclicComponentCount, 1);
  assert.equal(result.positions.length, size);
  assert.ok(result.positions.every(position => Number.isFinite(position.x) && Number.isFinite(position.y)));
  assert.equal(placed.edges.length, size);
  assert.equal(placed.overlapCount, 0);
});

test("long-edge components use ELK and retain every edge", async () => {
  const size = 60;
  const nodes = Array.from({ length: size }, (_, id) => node(id));
  const edges = Array.from({ length: size - 1 }, (_, id) => [id, id + 1, 1]);
  for (let source = 0; source + 2 < size; source++) edges.push([source, source + 2, 1]);
  const { result, placed } = await layout(nodes, edges);
  assert.equal(result.optimalComponentCount, 0);
  assert.equal(result.positions.length, size);
  assert.equal(placed.edges.length, edges.length);
  assert.ok(result.positions.every(position => Number.isFinite(position.x) && Number.isFinite(position.y)));
  assertSeparated(placed);
});

test("pathological medium component uses bounded ELK instead of exponential ILP", async () => {
  const input = JSON.parse(readFileSync(new URL("./fixtures/sugiyama-ilp-pathological.json", import.meta.url)));
  const started = Date.now();
  const result = await computeSugiyamaLayout(input);
  assert.ok(Date.now() - started < 5000, "medium component took an unbounded ILP path");
  assert.equal(result.componentCount, 1);
  assert.equal(result.optimalComponentCount, 0);
  assert.equal(result.positions.length, input.nodes.length);
  const nodes = new Map(input.nodes.map(node => [node.id, node]));
  for (const position of result.positions) assert.ok(Number.isFinite(position.x) && Number.isFinite(position.y));
  for (let i = 0; i < result.positions.length; i++) {
    const a = result.positions[i], an = nodes.get(a.id);
    for (let j = i + 1; j < result.positions.length; j++) {
      const b = result.positions[j], bn = nodes.get(b.id);
      assert.ok(Math.abs(a.x - b.x) >= an.hw + bn.hw || Math.abs(a.y - b.y) >= an.hh + bn.hh,
        `nodes ${a.id} and ${b.id} overlap`);
    }
  }
});

test("empty input and graphs beyond the old total-node guard are supported", async () => {
  const empty = await layout([], []);
  assert.equal(empty.placed.nodes.length, 0);
  assert.equal(empty.result.componentCount, 0);
  const nodes = Array.from({ length: 6000 }, (_, id) => node(id));
  const { result, placed } = await layout(nodes, []);
  assert.equal(result.componentCount, 6000);
  assert.equal(placed.nodes.length, 6000);
  assertSeparated(placed);
});

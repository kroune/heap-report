import test from "node:test";
import assert from "node:assert/strict";
import { buildEdgeBvh, queryEdgeBvh } from "../../web/viz/shapes/edge-bvh.js";

function brute(bounds, rect) {
  const [x0, y0, x1, y1] = rect, result = [];
  for (let i = 0; i < bounds.length / 4; i++) {
    const b = i * 4;
    if (bounds[b + 2] >= x0 && bounds[b] <= x1 && bounds[b + 3] >= y0 && bounds[b + 1] <= y1)
      result.push(i);
  }
  return result.sort((a, b) => a - b);
}

test("edge BVH viewport queries exactly match brute-force culling", () => {
  let seed = 123456789;
  const random = () => ((seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0) / 2 ** 32);
  const bounds = new Float32Array(600 * 4);
  for (let i = 0; i < 600; i++) {
    const x = random() * 2000 - 1000, y = random() * 2000 - 1000;
    const w = random() ** 4 * 1500, h = random() ** 4 * 1500;
    bounds.set([x - w / 2, y - h / 2, x + w / 2, y + h / 2], i * 4);
  }
  const bvh = buildEdgeBvh(bounds, 8), out = new Uint32Array(600);
  for (let i = 0; i < 30; i++) {
    const x = random() * 2600 - 1300, y = random() * 2600 - 1300;
    const rect = [x, y, x + random() * 1000, y + random() * 1000];
    const count = queryEdgeBvh(bvh, ...rect, out);
    assert.deepEqual(Array.from(out.subarray(0, count)).sort((a, b) => a - b), brute(bounds, rect));
  }
});

test("edge BVH handles empty and coincident geometry", () => {
  const empty = buildEdgeBvh(new Float32Array());
  assert.equal(queryEdgeBvh(empty, 0, 0, 1, 1, new Uint32Array()), 0);
  const bounds = new Float32Array(100 * 4);
  for (let i = 0; i < 100; i++) bounds.set([1, 2, 3, 4], i * 4);
  const out = new Uint32Array(100);
  assert.equal(queryEdgeBvh(buildEdgeBvh(bounds), 0, 0, 5, 5, out), 100);
  assert.equal(queryEdgeBvh(buildEdgeBvh(bounds), 4, 4, 5, 5, out), 0);
});

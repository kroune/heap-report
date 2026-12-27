import test from "node:test";
import assert from "node:assert/strict";
import { writeCubicSubcurveBounds } from "../../web/viz/shapes/cubic-cull.js";

test("cubic subcurve bounds conservatively contain every curve piece", () => {
  const p = [-30, 40, 150, -90, 220, 260, 400, 20];
  for (const parts of [1, 2, 4, 8]) {
    const bounds = new Float64Array(parts * 4);
    writeCubicSubcurveBounds(...p, bounds, 0, parts);
    for (let sample = 0; sample <= 1000; sample++) {
      const t = sample / 1000, mt = 1 - t;
      const x = mt ** 3 * p[0] + 3 * mt ** 2 * t * p[2] + 3 * mt * t ** 2 * p[4] + t ** 3 * p[6];
      const y = mt ** 3 * p[1] + 3 * mt ** 2 * t * p[3] + 3 * mt * t ** 2 * p[5] + t ** 3 * p[7];
      const part = Math.min(parts - 1, Math.floor(t * parts)), b = part * 4;
      const epsilon = 1e-9;
      assert.ok(x >= bounds[b] - epsilon && x <= bounds[b + 2] + epsilon, `x at t=${t}, parts=${parts}`);
      assert.ok(y >= bounds[b + 1] - epsilon && y <= bounds[b + 3] + epsilon, `y at t=${t}, parts=${parts}`);
    }
  }
});

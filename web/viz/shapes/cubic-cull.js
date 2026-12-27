/* Split a cubic into equal-parameter pieces and conservatively bound each
   piece by its four control points. These bounds are useful for secondary
   viewport culling: a rejected piece is provably outside, while accepted
   pieces may still be conservative. */

export function writeCubicSubcurveBounds(x0, y0, x1, y1, x2, y2, x3, y3,
  out, offset, parts = 4) {
  for (let part = 0; part < parts; part++) {
    const t = 1 / (parts - part);
    const mt = 1 - t;
    const x01 = x0 * mt + x1 * t, y01 = y0 * mt + y1 * t;
    const x12 = x1 * mt + x2 * t, y12 = y1 * mt + y2 * t;
    const x23 = x2 * mt + x3 * t, y23 = y2 * mt + y3 * t;
    const x012 = x01 * mt + x12 * t, y012 = y01 * mt + y12 * t;
    const x123 = x12 * mt + x23 * t, y123 = y12 * mt + y23 * t;
    const xm = x012 * mt + x123 * t, ym = y012 * mt + y123 * t;
    const b = offset + part * 4;
    out[b] = Math.min(x0, x01, x012, xm);
    out[b + 1] = Math.min(y0, y01, y012, ym);
    out[b + 2] = Math.max(x0, x01, x012, xm);
    out[b + 3] = Math.max(y0, y01, y012, ym);
    x0 = xm; y0 = ym; x1 = x123; y1 = y123; x2 = x23; y2 = y23;
  }
}

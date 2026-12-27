/* Static AABB BVH for viewport queries over very large edge sets. Building
   uses binned median splits and typed storage; querying allocates no per-edge
   result objects and performs the final exact bbox test against edgeBounds. */

export function buildEdgeBvh(edgeBounds, leafSize = 16) {
  const edgeCount = edgeBounds.length / 4;
  const indices = new Uint32Array(edgeCount);
  for (let i = 0; i < edgeCount; i++) indices[i] = i;
  const maxNodes = Math.max(1, edgeCount * 2);
  const bounds = new Float32Array(maxNodes * 4);
  const left = new Uint32Array(maxNodes);
  const right = new Uint32Array(maxNodes);
  const starts = new Uint32Array(maxNodes);
  const sizes = new Uint32Array(maxNodes);
  let nodeCount = 1;
  const stack = [[0, edgeCount, 0]];
  const binCount = new Uint32Array(32);
  const centroid = (i, axis) => (edgeBounds[i * 4 + axis] + edgeBounds[i * 4 + axis + 2]) * 0.5;

  while (stack.length) {
    const [start, end, node] = stack.pop();
    const count = end - start;
    let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
    let cx0 = Infinity, cy0 = Infinity, cx1 = -Infinity, cy1 = -Infinity;
    for (let p = start; p < end; p++) {
      const b = indices[p] * 4;
      x0 = Math.min(x0, edgeBounds[b]); y0 = Math.min(y0, edgeBounds[b + 1]);
      x1 = Math.max(x1, edgeBounds[b + 2]); y1 = Math.max(y1, edgeBounds[b + 3]);
      const cx = (edgeBounds[b] + edgeBounds[b + 2]) * 0.5;
      const cy = (edgeBounds[b + 1] + edgeBounds[b + 3]) * 0.5;
      cx0 = Math.min(cx0, cx); cx1 = Math.max(cx1, cx);
      cy0 = Math.min(cy0, cy); cy1 = Math.max(cy1, cy);
    }
    const nb = node * 4;
    bounds[nb] = x0; bounds[nb + 1] = y0;
    bounds[nb + 2] = x1; bounds[nb + 3] = y1;
    const axis = cx1 - cx0 >= cy1 - cy0 ? 0 : 1;
    const lo = axis === 0 ? cx0 : cy0, span = axis === 0 ? cx1 - cx0 : cy1 - cy0;
    if (count <= leafSize || !(span > 0)) {
      starts[node] = start; sizes[node] = count;
      continue;
    }

    binCount.fill(0);
    const scale = 32 / span;
    for (let p = start; p < end; p++) {
      const bin = Math.min(31, Math.floor((centroid(indices[p], axis) - lo) * scale));
      binCount[bin]++;
    }
    let split = 0, seen = 0;
    do { seen += binCount[split++]; } while (split < 32 && seen < count / 2);
    const binOf = i => Math.min(31, Math.floor((centroid(i, axis) - lo) * scale));
    let a = start, b = end - 1;
    while (a <= b) {
      if (binOf(indices[a]) < split) a++;
      else {
        const tmp = indices[a]; indices[a] = indices[b]; indices[b] = tmp;
        b--;
      }
    }
    // A bin containing most centroids can make a poor partition. Sorting only
    // these uncommon nodes keeps construction balanced without O(n log² n).
    if (a - start < count / 16 || end - a < count / 16) {
      indices.subarray(start, end).sort((u, v) => centroid(u, axis) - centroid(v, axis) || u - v);
      a = (start + end) >>> 1;
    }
    if (a === start || a === end) {
      starts[node] = start; sizes[node] = count;
      continue;
    }
    const l = nodeCount++, r = nodeCount++;
    left[node] = l; right[node] = r; sizes[node] = 0;
    stack.push([a, end, r], [start, a, l]);
  }
  return { edgeBounds, indices,
    bounds: bounds.slice(0, nodeCount * 4),
    left: left.slice(0, nodeCount), right: right.slice(0, nodeCount),
    starts: starts.slice(0, nodeCount), sizes: sizes.slice(0, nodeCount), nodeCount,
    stack: new Uint32Array(256) };
}

export function queryEdgeBvh(bvh, x0, y0, x1, y1, out) {
  if (!bvh.edgeBounds.length) return 0;
  const { bounds, left, right, starts, sizes, indices, edgeBounds, stack } = bvh;
  let count = 0, top = 1;
  stack[0] = 0;
  while (top) {
    const node = stack[--top], nb = node * 4;
    if (bounds[nb + 2] < x0 || bounds[nb] > x1 ||
        bounds[nb + 3] < y0 || bounds[nb + 1] > y1) continue;
    const size = sizes[node];
    if (!size) {
      stack[top++] = left[node];
      stack[top++] = right[node];
      continue;
    }
    const end = starts[node] + size;
    for (let p = starts[node]; p < end; p++) {
      const edge = indices[p], b = edge * 4;
      if (edgeBounds[b + 2] < x0 || edgeBounds[b] > x1 ||
          edgeBounds[b + 3] < y0 || edgeBounds[b + 1] > y1) continue;
      out[count++] = edge;
    }
  }
  return count;
}

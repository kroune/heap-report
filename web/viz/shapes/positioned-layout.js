/* Shared adapter for worker-computed node positions. Edges stay direct in the
 * existing renderer; placement engines only return node coordinates. */

function directGeometry(a, b, cyclic) {
  if (a === b) {
    const x0 = a.x + a.hw, x1 = x0, y0 = a.y - 4, y1 = a.y + 4;
    return { x0, y0, x1, y1, c1x: x0 + 24, c1y: a.y - 28,
      c2x: x1 + 24, c2y: a.y + 28, mx: x0 + 18, my: a.y };
  }
  if (cyclic) {
    const x0 = a.x + a.hw, y0 = a.y, x1 = b.x + b.hw, y1 = b.y;
    const lane = Math.max(x0, x1) + 18;
    return { x0, y0, x1, y1, c1x: lane, c1y: y0, c2x: lane, c2y: y1,
      mx: (x0 + 3 * lane + 3 * lane + x1) / 8, my: (y0 + y1) / 2 };
  }
  const x0 = a.x, y0 = a.y, x1 = b.x, y1 = b.y;
  return { x0, y0, x1, y1, c1x: x0, c1y: y0, c2x: x1, c2y: y1,
    mx: (x0 + x1) / 2, my: (y0 + y1) / 2 };
}

export function countNodeOverlaps(nodes) {
  const ordered = nodes.map((node, id) => ({ id,
    x0: node.x - node.hw, x1: node.x + node.hw,
    y0: node.y - node.hh, y1: node.y + node.hh }))
    .sort((a, b) => a.x0 - b.x0 || a.id - b.id);
  let active = [], count = 0;
  for (const node of ordered) {
    active = active.filter(other => other.x1 > node.x0);
    for (const other of active) {
      if (other.y0 < node.y1 && node.y0 < other.y1) count++;
    }
    active.push(node);
  }
  return count;
}

export function applyPositionLayout(base, positions, mode) {
  const nodes = base.nodes.map(node => {
    const position = positions.get(node.id);
    if (!position) throw new Error(`${mode} omitted node ${node.id}`);
    return { ...node, ...position };
  });
  let minX = Infinity, minY = Infinity;
  for (const node of nodes) {
    minX = Math.min(minX, node.x - node.hw);
    minY = Math.min(minY, node.y - node.hh);
  }
  let width = 0, height = 0;
  for (const node of nodes) {
    node.x += 30 - minX; node.y += 30 - minY;
    width = Math.max(width, node.x + node.hw + 30);
    height = Math.max(height, node.y + node.hh + 30);
  }
  const edges = base.edges.map(edge => ({
    ...edge, tree: false, ...directGeometry(nodes[edge.s], nodes[edge.t], edge.cyc),
  }));

  // Placement uses the cycle-broken DAG; cyclic edges are still rendered.
  const kids = nodes.map(() => []), indegree = new Int32Array(nodes.length), depth = new Int32Array(nodes.length);
  for (const edge of base.edges) {
    if (edge.cyc || edge.s === edge.t) continue;
    kids[edge.s].push(edge.t); indegree[edge.t]++;
  }
  const queue = [];
  for (let id = 0; id < nodes.length; id++) if (!indegree[id]) queue.push(id);
  let layerCount = 0;
  for (let head = 0; head < queue.length; head++) {
    const id = queue[head];
    layerCount = Math.max(layerCount, depth[id] + 1);
    for (const target of kids[id]) {
      depth[target] = Math.max(depth[target], depth[id] + 1);
      if (--indegree[target] === 0) queue.push(target);
    }
  }
  return { ...base, nodes, edges, width, height, layerCount,
    cycleCount: edges.filter(edge => edge.cyc).length,
    nonTreeEdgeCount: 0, overlapCount: countNodeOverlaps(nodes), layoutMode: mode };
}

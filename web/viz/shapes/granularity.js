/* Exact graph aggregation for readable high-level layouts. No objects or
 * references are sampled: groups sum the same population, byte and edge facts. */

function classLabel(shape) {
  const label = shape.label || "";
  if (!label.startsWith("scc")) return label.replace(/ ⟨.*⟩$/, "");
  const inner = label.replace(/^scc!?\[/, "").split(/[,)]/)[0];
  return inner.replace(/ ⟨.*⟩$/, "");
}

function packageOf(shape, segments) {
  const label = classLabel(shape), parts = label.split(".");
  return parts.length <= segments ? label : parts.slice(0, segments).join(".");
}

export function edgeTotal(source, mult) {
  if (source.edgesTotal === true) return mult;
  if (source.edgesPerMember === true) return mult * source.count;
  return mult * Math.max(1, Math.floor(source.count / source.sccSize));
}

export function aggregateShapes(payload, segments = 2) {
  const groups = new Map(), ids = new Map(), shapeById = new Map(payload.shapes.map(shape => [shape.id, shape]));
  for (const shape of payload.shapes) {
    const label = packageOf(shape, segments);
    if (!groups.has(label)) {
      ids.set(shape.id, groups.size);
      groups.set(label, { id: groups.size, label, kind: "group", count: 0,
        shallowTotal: 0, shallowMin: Infinity, shallowMax: 0, roots: 0,
        sccSize: 0, internalEdges: 0, edgesPerMember: false, edgesTotal: true });
    }
    const group = groups.get(label);
    ids.set(shape.id, group.id);
    group.count += shape.count;
    group.shallowTotal += shape.shallowTotal;
    group.shallowMin = Math.min(group.shallowMin, shape.shallowMin);
    group.shallowMax = Math.max(group.shallowMax, shape.shallowMax);
    group.roots += shape.roots;
    group.sccSize += shape.sccSize;
    group.internalEdges += shape.internalEdges || 0;
  }
  const edges = new Map();
  for (const [sourceId, targetId, mult] of payload.edges || []) {
    const source = ids.get(sourceId), target = ids.get(targetId), key = `${source},${target}`;
    edges.set(key, (edges.get(key) || 0) + edgeTotal(shapeById.get(sourceId), mult));
  }
  return { shapes: [...groups.values()],
    edges: [...edges].map(([key, mult]) => [...key.split(",").map(Number), mult]) };
}

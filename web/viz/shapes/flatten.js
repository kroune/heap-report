/* Ordinary-node representation for cyclic layout engines. FQG1 ids are
   assigned by shape id, then SCC member-group index. Unlike DAG containers,
   every SCC member is a normal node here and all edge totals are absolute. */

import { catOf, shortClass } from "../common.js";

function absoluteEdgeTotal(source, mult) {
  if (source.edgesTotal === true) return mult;
  if (source.edgesPerMember === true) return mult * source.count;
  return mult * Math.max(1, Math.floor(source.count / source.sccSize));
}

export function flattenShapes(payload, mapShape) {
  const shapes = payload.shapes;
  if (!Array.isArray(payload.flattenedNodes) || !Array.isArray(payload.flattenedEdges)) {
    if (shapes.some(shape => shape.kind === "scc")) {
      throw new Error("This artifact has no flattened SCC graph; re-analyze with the current pipeline.");
    }
    return {
      nodes: shapes.map((shape, id) => ({
        ...mapShape(shape), id, sccSize: 1, sccRoleCount: 0,
        edgesPerMember: false, edgesTotal: true,
      })),
      edges: (payload.edges || []).map(([source, target, mult]) =>
        [source, target, absoluteEdgeTotal(shapes[source], mult)]),
    };
  }

  const nodes = payload.flattenedNodes.map((flat, id) => {
    const shape = shapes[flat.shapeId];
    if (!shape) throw new Error(`Flattened node ${id} names missing shape ${flat.shapeId}`);
    const common = {
      id,
      count: flat.count,
      st: flat.shallowTotal,
      smin: flat.shallowMin,
      smax: flat.shallowMax,
      roots: flat.roots,
      sccSize: 1,
      sccRoleCount: 0,
      members: null,
      memberTotal: 0,
      sccComplete: false,
      internalEdges: 0,
      edgesPerMember: false,
      edgesTotal: true,
      sourceShapeId: flat.shapeId,
      memberIndex: flat.memberIndex,
    };
    if (flat.memberIndex < 0) return { ...mapShape(shape), ...common };

    const member = shape.members?.[flat.memberIndex];
    if (!member) {
      throw new Error(`Flattened node ${id} names missing SCC member ${flat.memberIndex}`);
    }
    const groupSize = member.count || 1;
    const shortName = shortClass(member.label);
    return {
      ...common,
      label: member.label,
      short: `${shortName}${groupSize > 1 ? ` ×${groupSize.toLocaleString("en-US")}` : ""}`,
      plain: true,
      kind: "node",
      groupSize,
      cat: catOf(member.label),
    };
  });
  return { nodes, edges: payload.flattenedEdges };
}

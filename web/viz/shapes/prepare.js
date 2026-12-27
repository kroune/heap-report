/* Shapes viz — data step: fetch the SHP1-derived payload and build the
   viewModel. shapesViewModel is pure so payload mapping and layout can be
   tested without a DOM or repository. Interactive params round-trip through
   ctx.refetch(params), which re-runs prepare. */

import { catOf, shortClass } from "../common.js";
import { computeShapesLayout } from "./layout.js";
import { condenseShapes } from "./condense.js";
import { flattenShapes } from "./flatten.js";

function baseModel(dumpId, params) {
  return {
    kind: "shapes", dumpId,
    layoutMode: params.layoutMode || "dag",
  };
}

export function shapesViewModel(p, dumpId, params = {}) {
  if (!p || !Array.isArray(p.shapes) || !p.shapes.length)
    return { ...baseModel(dumpId, params), notAnalyzed: true };

  const condensed = condenseShapes(p);
  const mapShape = s => {
    const plain = s.kind === "leaf" || s.kind === "node";
    // Members are WL quotient groups: count structurally identical members
    // share one box; internal connections carry per-member multiplicities.
    const members = Array.isArray(s.members) ? s.members.map(m => ({
      label: m.label, short: shortClass(m.label), cat: catOf(m.label),
      count: m.count || 1,
      objectCount: m.objectCount,
      internal: m.internal || [],
    })) : null;
    const memberTotal = members ? members.reduce((a, m) => a + m.count, 0) : 0;
    const label = s.kind === "scc" || s.kind === "scc!" ? "SCC" : s.label;
    const short = s.kind === "scc" || s.kind === "scc!" ? "SCC" :
      s.kind === "group" ? label : plain ? shortClass(label) : label;
    return {
      id: s.id,
      label,
      short,
      plain,
      kind: s.kind,
      count: s.count,
      st: s.shallowTotal, smin: s.shallowMin, smax: s.shallowMax,
      roots: s.roots,
      sccSize: s.sccSize,
      sccRoleCount: s.sccRoleCount || 0,
      members,
      memberTotal,
      sccComplete: s.membersComplete === true && !!members && memberTotal === s.sccSize,
      internalEdges: s.internalEdges,
      edgesPerMember: s.edgesPerMember,
      edgesTotal: s.edgesTotal === true,
      cat: catOf(label),
    };
  };
  const nodes = condensed.shapes.map(mapShape);
  const metric = params.metric || "shallow";
  const flattened = flattenShapes(p, mapShape);
  const flatLayout = computeShapesLayout(flattened.nodes, flattened.edges, metric);
  const layout = computeShapesLayout(nodes, condensed.edges || [], metric);
  const nodeCount = layout.nodes.reduce((sum, node) => sum + (node.scc?.members.length || 1), 0);
  if (nodeCount !== flatLayout.nodes.length) {
    throw new Error(`DAG/flat node-count mismatch: ${nodeCount} != ${flatLayout.nodes.length}`);
  }
  const analysis = p.analysis || null;

  return {
    ...baseModel(dumpId, params),
    metric,
    reachable: p.reachableCount ?? 0,
    analysis,
    nodes: layout.nodes,
    layout,
    flatLayout,
    nodeCount,
  };
}

export async function prepare(repo, dumpId, params = {}) {
  const res = await repo.shapes(dumpId);
  if (!res.ok) {
    if (res.status === 404)
      return { ...baseModel(dumpId, params), notAnalyzed: true };
    return { kind: "shapes", dumpId, error: res.error || "shapes query failed" };
  }
  return shapesViewModel(res.data, dumpId, params);
}

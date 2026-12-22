/* Pure wire adapter for worker-computed Sugiyama node positions. The d3-dag
 * engine lives in sugiyama-engine.js so it is excluded from the main bundle. */

import { applyPositionLayout } from "./positioned-layout.js";

export function sugiyamaInput(layout) {
  return {
    nodes: layout.nodes.map(node => ({ id: node.id, hw: node.hw, hh: node.hh, x: node.x, y: node.y })),
    edges: layout.edges.filter(edge => !edge.cyc && edge.s !== edge.t).map(edge => [edge.s, edge.t]),
  };
}

export function applySugiyamaLayout(base, result) {
  const positions = new Map(result.positions.map(position => [position.id, position]));
  return { ...applyPositionLayout(base, positions, "sugiyama"),
    componentCount: result.componentCount, optimalComponentCount: result.optimalComponentCount,
    fallbackComponentCount: result.fallbackComponentCount };
}

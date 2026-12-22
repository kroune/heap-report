/* Strongly connected component condensation for local class/WL quotients.
 * The exact recursive baseline is already a DAG; local quotients need this
 * step to preserve their shallow hierarchy instead of creating long back-edge
 * chains. Tarjan is iterative, so deep graphs cannot overflow the call stack. */

import { edgeTotal } from "./granularity.js";

export function condenseShapes(payload) {
  const nodes = payload.shapes, count = nodes.length;
  const children = nodes.map(() => []);
  for (const [source, target] of payload.edges || []) if (source !== target) children[source].push(target);
  const indices = new Int32Array(count).fill(-1), low = new Int32Array(count);
  const stack = [], onStack = new Uint8Array(count), components = [];
  let nextIndex = 0;
  for (let start = 0; start < count; start++) {
    if (indices[start] >= 0) continue;
    indices[start] = low[start] = nextIndex++; stack.push(start); onStack[start] = 1;
    const frames = [[start, 0]];
    while (frames.length) {
      const frame = frames[frames.length - 1], vertex = frame[0];
      if (frame[1] < children[vertex].length) {
        const target = children[vertex][frame[1]++];
        if (indices[target] < 0) {
          indices[target] = low[target] = nextIndex++; stack.push(target); onStack[target] = 1;
          frames.push([target, 0]);
        } else if (onStack[target]) low[vertex] = Math.min(low[vertex], indices[target]);
      } else {
        frames.pop();
        if (frames.length) {
          const parent = frames[frames.length - 1][0];
          low[parent] = Math.min(low[parent], low[vertex]);
        }
        if (low[vertex] === indices[vertex]) {
          const members = [];
          let member;
          do { member = stack.pop(); onStack[member] = 0; members.push(member); } while (member !== vertex);
          components.push(members);
        }
      }
    }
  }

  const idByShape = new Int32Array(count);
  const shapes = components.map((members, id) => {
    for (const member of members) idByShape[member] = id;
    if (members.length === 1) return { ...nodes[members[0]], id, edgesPerMember: false, edgesTotal: true };
    const labels = members.map(member => nodes[member].label);
    return { id, kind: "scc", label: `scc[${labels.slice(0, 3).join(",")}${labels.length > 3 ? `, +${labels.length - 3}` : ""}]`,
      count: members.reduce((sum, member) => sum + nodes[member].count, 0),
      shallowTotal: members.reduce((sum, member) => sum + nodes[member].shallowTotal, 0),
      shallowMin: Math.min(...members.map(member => nodes[member].shallowMin)),
      shallowMax: Math.max(...members.map(member => nodes[member].shallowMax)),
      roots: members.reduce((sum, member) => sum + nodes[member].roots, 0),
      sccSize: members.length, sccRoleCount: members.length,
      internalEdges: 0, edgesPerMember: false, edgesTotal: true,
      members: null, membersComplete: false };
  });
  const edges = new Map();
  for (const [sourceId, targetId, mult] of payload.edges || []) {
    const source = idByShape[sourceId], target = idByShape[targetId];
    const total = edgeTotal(nodes[sourceId], mult);
    if (source === target && shapes[source].kind === "scc") {
      shapes[source].internalEdges += total;
      continue;
    }
    const key = `${source},${target}`;
    edges.set(key, (edges.get(key) || 0) + total);
  }
  return { shapes, edges: [...edges].map(([key, mult]) => [...key.split(",").map(Number), mult]) };
}

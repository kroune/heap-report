/* Strongly connected component condensation for the DAG representation.
 * Multi-role SCCs retain their complete role graph for the nested container;
 * the ELK representation bypasses this step and uses the flat cyclic graph. */

export function edgeTotal(source, mult) {
  if (source.edgesTotal === true) return mult;
  if (source.edgesPerMember === true) return mult * source.count;
  return mult * Math.max(1, Math.floor(source.count / source.sccSize));
}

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
  const memberIndexByShape = new Int32Array(count).fill(-1);
  const shapes = components.map((members, id) => {
    for (const member of members) idByShape[member] = id;
    if (members.length === 1) return { ...nodes[members[0]], id, edgesPerMember: false, edgesTotal: true };
    members.forEach((member, index) => { memberIndexByShape[member] = index; });
    return {
      id,
      kind: "scc",
      label: "SCC",
      count: members.reduce((sum, member) => sum + nodes[member].count, 0),
      shallowTotal: members.reduce((sum, member) => sum + nodes[member].shallowTotal, 0),
      shallowMin: Math.min(...members.map(member => nodes[member].shallowMin)),
      shallowMax: Math.max(...members.map(member => nodes[member].shallowMax)),
      roots: members.reduce((sum, member) => sum + nodes[member].roots, 0),
      sccSize: members.length,
      sccRoleCount: members.length,
      internalEdges: 0,
      edgesPerMember: false,
      edgesTotal: true,
      members: members.map(member => ({
        label: nodes[member].label,
        count: 1,
        objectCount: nodes[member].count,
        internal: [],
      })),
      membersComplete: true,
    };
  });

  const edges = new Map(), internal = new Map();
  for (const [sourceId, targetId, mult] of payload.edges || []) {
    const source = idByShape[sourceId], target = idByShape[targetId];
    const total = edgeTotal(nodes[sourceId], mult);
    if (source === target && shapes[source].sccRoleCount > 1) {
      const sourceMember = memberIndexByShape[sourceId], targetMember = memberIndexByShape[targetId];
      const key = `${source},${sourceMember},${targetMember}`;
      internal.set(key, (internal.get(key) || 0) + total);
      shapes[source].internalEdges += total;
      continue;
    }
    const key = `${source},${target}`;
    edges.set(key, (edges.get(key) || 0) + total);
  }
  for (const [key, mult] of internal) {
    const [source, sourceMember, targetMember] = key.split(",").map(Number);
    shapes[source].members[sourceMember].internal.push([targetMember, mult]);
  }
  for (const shape of shapes) {
    for (const member of shape.members || []) member.internal.sort((a, b) => a[0] - b[0]);
  }
  return { shapes, edges: [...edges].map(([key, mult]) => [...key.split(",").map(Number), mult]) };
}

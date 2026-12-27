import test from "node:test";
import assert from "node:assert/strict";
import { prepare, shapesViewModel } from "../../web/viz/shapes/prepare.js";

function addFlatGraph(data) {
  const nodes = [], offsets = new Map(), edges = new Map();
  for (const shape of data.shapes) {
    offsets.set(shape.id, nodes.length);
    const instances = Math.max(1, Math.floor(shape.count / shape.sccSize));
    if (shape.kind === "scc") {
      shape.members.forEach((member, memberIndex) => nodes.push({
        shapeId: shape.id, memberIndex,
        count: (member.count || 1) * instances,
        shallowTotal: memberIndex === 0 ? shape.shallowTotal : 0,
        shallowMin: memberIndex === 0 ? shape.shallowMin : 0,
        shallowMax: memberIndex === 0 ? shape.shallowMax : 0,
        roots: memberIndex === 0 ? shape.roots : 0,
      }));
    } else {
      nodes.push({ shapeId: shape.id, memberIndex: -1, count: shape.count,
        shallowTotal: shape.shallowTotal, shallowMin: shape.shallowMin,
        shallowMax: shape.shallowMax, roots: shape.roots });
    }
  }
  const add = (source, target, mult) => {
    const key = `${source},${target}`;
    edges.set(key, (edges.get(key) || 0) + mult);
  };
  for (const [sourceId, targetId, mult] of data.edges || []) {
    const source = data.shapes[sourceId];
    const total = source.edgesTotal ? mult : source.edgesPerMember ? mult * source.count :
      mult * Math.max(1, Math.floor(source.count / source.sccSize));
    add(offsets.get(sourceId), offsets.get(targetId), total);
  }
  for (const shape of data.shapes) if (shape.kind === "scc") {
    const instances = Math.max(1, Math.floor(shape.count / shape.sccSize));
    shape.members.forEach((member, sourceMember) => {
      for (const [targetMember, mult] of member.internal || []) {
        add(offsets.get(shape.id) + sourceMember, offsets.get(shape.id) + targetMember,
          mult * (member.count || 1) * instances);
      }
    });
  }
  data.flattenedNodes = nodes;
  data.flattenedEdges = [...edges].map(([key, mult]) => [...key.split(",").map(Number), mult]);
  return data;
}

function payload() {
  return {
    shapes: [{ id: 0, label: "org.example.Widget", kind: "leaf", count: 2,
      shallowTotal: 64, shallowMin: 32, shallowMax: 32, roots: 0,
      sccSize: 1, internalEdges: 0, edgesPerMember: true }],
    edges: [],
    rootsHistogram: [],
    reachableCount: 2,
    analysis: null,
  };
}

test("prepare passes through request errors", async () => {
  const vm = await prepare({ shapes: async () => ({ ok: false, status: 500, error: "broken" }) },
    "dump", { metric: "count" });
  assert.deepEqual(vm, { kind: "shapes", dumpId: "dump", error: "broken" });
});

test("404 and empty payloads preserve view params", async () => {
  const params = { layoutMode: "dag" };
  const missing = await prepare({ shapes: async () => ({ ok: false, status: 404 }) },
    "d", params);
  assert.equal(missing.notAnalyzed, true);
  assert.equal(missing.layoutMode, "dag");

  const empty = await prepare({ shapes: async () => ({ ok: true, data: { shapes: [] } }) },
    "d", params);
  assert.equal(empty.notAnalyzed, true);
  assert.equal(empty.layoutMode, "dag");
});

test("single-node payload tolerates omitted optional collections", async () => {
  const data = payload();
  delete data.edges;
  delete data.rootsHistogram;
  let call;
  const vm = await prepare({ shapes: async (...args) => {
    call = args;
    return { ok: true, data };
  } }, "dump");
  assert.deepEqual(call, ["dump"]);
  assert.equal(vm.notAnalyzed, undefined);
  assert.equal(vm.nodeCount, 1);
  assert.equal(vm.metric, "shallow");
  assert.equal(vm.layoutMode, "dag");
  assert.equal(vm.layout.layoutMode, "dag");
  assert.equal(vm.nodes[0].short, "Widget");
  assert.equal(vm.nodes[0].plain, true);
  assert.deepEqual(vm.layout.edges, []);
});

test("SCC condensation restores a shallow DAG and exact outgoing totals", () => {
  const data = payload();
  data.shapes.push(
    { id: 1, label: "org.example.Other", kind: "node", count: 3,
      shallowTotal: 96, shallowMin: 16, shallowMax: 64, roots: 0,
      sccSize: 1, internalEdges: 0, edgesPerMember: false, edgesTotal: true },
    { id: 2, label: "net.other.A", kind: "node", count: 1,
      shallowTotal: 10, shallowMin: 10, shallowMax: 10, roots: 0,
      sccSize: 1, internalEdges: 0, edgesPerMember: false, edgesTotal: true });
  data.edges = [[0, 1, 2], [1, 0, 3], [1, 2, 4]];
  const vm = shapesViewModel(data, "d");
  assert.equal(vm.nodeCount, 3);
  assert.equal(vm.layout.nodes.length, 2);
  assert.equal(vm.layout.layerCount, 2);
  const scc = vm.layout.nodes.find(node => node.kind === "scc");
  assert.equal(scc.count, 5); assert.equal(scc.st, 160); assert.equal(scc.sccSize, 2);
  assert.equal(scc.sccRoleCount, 2);
  assert.equal(scc.edgesTotal, true);
  assert.equal(scc.sccComplete, true);
  assert.equal(scc.scc.members.length, 2);
  assert.equal(scc.scc.edges.length, 2);
  const outgoing = vm.layout.edges.find(edge => edge.s === 1 && edge.t === 0);
  assert.equal(outgoing.total, 4);
});

test("condensation retains singleton self-references with exact totals", () => {
  const data = payload();
  data.edges = [[0, 0, 3]];
  const vm = shapesViewModel(data, "d");
  assert.equal(vm.layout.edges.length, 1);
  assert.equal(vm.layout.edges[0].s, 0);
  assert.equal(vm.layout.edges[0].t, 0);
  assert.equal(vm.layout.edges[0].total, 6);
  assert.equal(vm.layout.cycleCount, 1);
});

test("artifact analysis metadata is preserved", () => {
  const data = payload();
  data.analysis = { extractionMode: { type: "heap" } };
  const vm = shapesViewModel(data, "d", { metric: "count" });
  assert.equal(vm.metric, "count");
  assert.deepEqual(vm.analysis, data.analysis);
});

test("DAG layout reaches the pure view model", () => {
  const vm = shapesViewModel(payload(), "d", { layoutMode: "dag" });
  assert.equal(vm.layoutMode, "dag");
  assert.equal(vm.layout.layoutMode, "dag");
});

test("outdated SCC payloads without a flattened graph fail clearly", () => {
  const data = payload();
  data.shapes[0] = { ...data.shapes[0], kind: "scc",
    label: "scc[org.example.A,org.example.B]", sccSize: 2, edgesPerMember: false };
  assert.throws(() => shapesViewModel(data, "d"), /no flattened SCC graph/);
});

test("SCC member graphs retain labels, colors and exact internal connections", () => {
  const data = payload();
  data.shapes[0] = { ...data.shapes[0], kind: "scc",
    label: "scc[org.example.A,org.example.B]", sccSize: 2, internalEdges: 3,
    membersComplete: true,
    members: [
      { label: "org.example.A", internal: [[1, 2]] },
      { label: "org.example.B", internal: [[0, 1]] },
    ] };
  addFlatGraph(data);
  const before = structuredClone(data);
  const vm = shapesViewModel(data, "d");
  assert.deepEqual(data, before);
  assert.equal(vm.nodes[0].label, "SCC");
  assert.equal(vm.nodes[0].short, "SCC");
  assert.equal(vm.nodes[0].sccComplete, true);
  assert.deepEqual(vm.nodes[0].members.map(m => m.short), ["A", "B"]);
  assert.deepEqual(vm.nodes[0].members[0].internal, [[1, 2]]);
  assert.equal(vm.layout.nodes[0].scc.edges.length, 2);
  assert.equal(vm.layout.nodes[0].scc.edges[0].mult, 2);
  assert.equal(vm.nodeCount, 2, "SCC contents count as ordinary nodes");
  assert.equal(vm.flatLayout.nodes.length, 2);
  assert.ok(vm.flatLayout.nodes.every(node => !node.scc));
  assert.deepEqual(vm.flatLayout.edges.map(edge => [edge.s, edge.t, edge.total]), [[0, 1, 2], [1, 0, 1]]);
});

test("quotient groups: counts flow through and completeness covers members", () => {
  const data = payload();
  data.shapes[0] = { ...data.shapes[0], kind: "scc",
    label: "scc[org.example.N\u00d73,org.example.B]", sccSize: 4, internalEdges: 4,
    membersComplete: true,
    members: [
      { label: "org.example.N", count: 3, internal: [[0, 1]] },
      { label: "org.example.B", internal: [[0, 1]] },
    ] };
  addFlatGraph(data);
  const vm = shapesViewModel(data, "d");
  assert.deepEqual(vm.nodes[0].members.map(m => m.count), [3, 1]);
  assert.equal(vm.nodes[0].memberTotal, 4);
  assert.equal(vm.nodes[0].sccComplete, true);

  // Incomplete groups are rejected rather than rendered as an opaque SCC.
  data.shapes[0].members[0].count = 2;
  addFlatGraph(data);
  assert.throws(() => shapesViewModel(data, "d"), /no complete member graph/);
});

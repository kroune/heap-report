import test from "node:test";
import assert from "node:assert/strict";
import { prepare, shapesViewModel } from "../../web/viz/shapes/prepare.js";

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
  assert.equal(vm.shapeCount, 1);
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
  assert.equal(vm.shapeCount, 3);
  assert.equal(vm.layout.nodes.length, 2);
  assert.equal(vm.layout.layerCount, 2);
  const scc = vm.layout.nodes.find(node => node.kind === "scc");
  assert.equal(scc.count, 5); assert.equal(scc.st, 160); assert.equal(scc.sccSize, 2);
  assert.equal(scc.sccRoleCount, 2);
  assert.equal(scc.edgesTotal, true);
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

test("package aggregation preserves exact object, byte and edge totals", () => {
  const data = payload();
  data.shapes.push(
    { id: 1, label: "org.example.Other", kind: "node", count: 3,
      shallowTotal: 96, shallowMin: 16, shallowMax: 64, roots: 2,
      sccSize: 1, internalEdges: 0, edgesPerMember: false, edgesTotal: true },
    { id: 2, label: "net.other.A", kind: "node", count: 1,
      shallowTotal: 10, shallowMin: 10, shallowMax: 10, roots: 0,
      sccSize: 1, internalEdges: 0, edgesPerMember: false, edgesTotal: true });
  data.edges = [[0, 1, 4], [0, 2, 5], [1, 2, 2]];
  const vm = shapesViewModel(data, "d", { granularity: "packages2" });
  assert.equal(vm.shapeCount, 3);
  assert.equal(vm.layout.nodes.length, 2);
  const group = vm.layout.nodes.find(node => node.label === "org.example");
  assert.equal(group.count, 5); assert.equal(group.st, 160); assert.equal(group.roots, 2);
  assert.equal(group.plain, false, "package groups must not open a class-flow view");
  assert.deepEqual(vm.layout.edges.map(edge => [edge.s, edge.t, edge.total]).sort((a, b) =>
    a[0] - b[0] || a[1] - b[1]), [[1, 0, 12], [1, 1, 8]]);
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

test("view-model mapping preserves SCC full labels and compact canvas labels", () => {
  const data = payload();
  data.shapes[0] = { ...data.shapes[0], kind: "scc",
    label: "scc[org.example.A,org.example.B]", sccSize: 2, edgesPerMember: false };
  const before = structuredClone(data);
  const vm = shapesViewModel(data, "d");
  assert.deepEqual(data, before);
  assert.equal(vm.nodes[0].label, "scc[org.example.A,org.example.B]");
  assert.equal(vm.nodes[0].short, "scc[A +1]");
  assert.equal(vm.nodes[0].plain, false);
  assert.equal(vm.nodes[0].sccComplete, false, "legacy SCCs have no member graph");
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
  const before = structuredClone(data);
  const vm = shapesViewModel(data, "d");
  assert.deepEqual(data, before);
  assert.equal(vm.nodes[0].sccComplete, true);
  assert.deepEqual(vm.nodes[0].members.map(m => m.short), ["A", "B"]);
  assert.deepEqual(vm.nodes[0].members[0].internal, [[1, 2]]);
  assert.equal(vm.layout.nodes[0].scc.edges.length, 2);
  assert.equal(vm.layout.nodes[0].scc.edges[0].mult, 2);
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
  const vm = shapesViewModel(data, "d");
  assert.deepEqual(vm.nodes[0].members.map(m => m.count), [3, 1]);
  assert.equal(vm.nodes[0].memberTotal, 4);
  assert.equal(vm.nodes[0].sccComplete, true);

  // A payload whose groups cover fewer members than sccSize is not complete,
  // whatever the flag claims.
  data.shapes[0].members[0].count = 2;
  const partial = shapesViewModel(data, "d");
  assert.equal(partial.nodes[0].memberTotal, 3);
  assert.equal(partial.nodes[0].sccComplete, false);
});

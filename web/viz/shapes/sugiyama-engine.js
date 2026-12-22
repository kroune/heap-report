/* Worker-only component-wise Sugiyama placement for the cycle-broken shapes DAG.
 * Small components use optimal ILP decrossing when d3-dag's safety check
 * accepts them. Large components use bounded ELK Layered placement; extremely
 * large inputs retain the existing sparse DAG coordinates instead of failing. */

import { initSync as initElkWasm } from "./vendor/elk-rs/org_eclipse_elk_wasm.js";
import {
  coordSimplex, decrossOpt, decrossTwoLayer, graphConnect,
  layeringLongestPath, layeringSimplex, sugiyama,
} from "d3-dag";

const NODE_GAP_X = 30;
const NODE_GAP_Y = 76;
const COMPONENT_GAP = 60;
const MAX_OPTIMAL_NODES = 48;
const MAX_OPTIMAL_EDGES = 96;
const MAX_ELK_NODES = 13_000;
const MAX_ELK_EDGES = 20_000;
// ELK materializes one dummy node per crossed rank. Beyond this budget a
// layered layout can exhaust the WASM heap before it produces any coordinates.
const MAX_ELK_DUMMY_NODES = 1_000_000;

const ELK_WASM_URL = new URL("./vendor/elk-rs/org_eclipse_elk_wasm_bg.wasm", import.meta.url);
let elkInstance;
async function getElk() {
  if (!elkInstance) {
    const response = await fetch(ELK_WASM_URL);
    if (!response.ok) throw new Error(`ELK WASM download failed: ${response.status}`);
    elkInstance = initElkWasm({ module: await response.arrayBuffer() });
  }
  return elkInstance;
}

function connectedComponents(input) {
  const adjacency = new Map(input.nodes.map(node => [node.id, []]));
  for (const [source, target] of input.edges) {
    if (source === target) continue;
    adjacency.get(source).push(target);
    adjacency.get(target).push(source);
  }
  const nodeById = new Map(input.nodes.map(node => [node.id, node]));
  const visited = new Set(), components = [], componentByNode = new Map();
  for (const node of input.nodes) {
    if (visited.has(node.id)) continue;
    const ids = [node.id];
    visited.add(node.id);
    for (let head = 0; head < ids.length; head++) {
      for (const next of adjacency.get(ids[head])) {
        if (!visited.has(next)) { visited.add(next); ids.push(next); }
      }
    }
    const component = { nodes: ids.map(id => nodeById.get(id)), edges: [] };
    components.push(component);
    for (const id of ids) componentByNode.set(id, component);
  }
  for (const edge of input.edges) componentByNode.get(edge[0]).edges.push(edge);
  components.sort((a, b) => b.nodes.length - a.nodes.length || b.edges.length - a.edges.length ||
    a.nodes[0].id - b.nodes[0].id);
  return components;
}

function placeSmall(component, optimal) {
  const nodeById = new Map(component.nodes.map(node => [String(node.id), node]));
  const links = component.edges.filter(([source, target]) => source !== target)
    .map(([source, target]) => [String(source), String(target)]);
  const graph = graphConnect().nodeDatum(id => nodeById.get(id))(links);
  const decross = optimal ? decrossOpt().dist(true) : decrossTwoLayer();
  const layering = optimal ? layeringSimplex() : layeringLongestPath();
  sugiyama().layering(layering).decross(decross).coord(coordSimplex())
    .nodeSize(({ data }) => [data.hw * 2, data.hh * 2])
    .gap([NODE_GAP_X, NODE_GAP_Y])(graph);
  const positions = new Map();
  for (const node of graph.nodes()) positions.set(node.data.id, { x: node.x, y: node.y });
  return positions;
}

async function placeLarge(component, options) {
  const elk = await getElk();
  const graph = {
    id: "root",
    layoutOptions: {
      "elk.algorithm": "layered",
      "elk.direction": "DOWN",
      "elk.edgeRouting": "POLYLINE",
      "elk.separateConnectedComponents": "true",
      "elk.layered.crossingMinimization.strategy": options.crossingMinimization,
      "elk.layered.nodePlacement.strategy": options.nodePlacement,
      "elk.layered.thoroughness": options.thoroughness,
      "elk.layered.randomizationSeed": "1",
      "elk.spacing.nodeNode": String(NODE_GAP_X),
      "elk.layered.spacing.nodeNodeBetweenLayers": String(NODE_GAP_Y),
      "org.eclipse.elk.alg.layered.crossingMinimization.greedySwitch.type": options.greedySwitch,
    },
    children: component.nodes.map(node => ({
      id: String(node.id), width: node.hw * 2, height: node.hh * 2,
    })),
    edges: component.edges.filter(([source, target]) => source !== target)
      .map(([source, target], index) => ({
        id: `e${index}`, sources: [String(source)], targets: [String(target)],
      })),
  };
  const graphJson = JSON.stringify(graph), optionsJson = "{}";
  const maxBytes = graphJson.length * 3 + optionsJson.length * 3;
  const inputPointer = elk.io_input_ptr(maxBytes);
  const memory = elk.wasm_memory(), input = new Uint8Array(memory.buffer, inputPointer, maxBytes);
  const encoder = new TextEncoder();
  const graphBytes = encoder.encodeInto(graphJson, input);
  const optionBytes = encoder.encodeInto(optionsJson, input.subarray(graphBytes.written));
  const lengthResult = elk.layout_json_io(graphBytes.written, optionBytes.written);
  const outputLength = Array.isArray(lengthResult) ? lengthResult[0] : lengthResult;
  const outputPointer = elk.io_output_ptr();
  const output = new Uint8Array(memory.buffer, outputPointer, outputLength);
  const result = JSON.parse(new TextDecoder().decode(output));
  const positions = new Map();
  for (const node of result.children) {
    positions.set(Number(node.id), { x: node.x + node.width / 2, y: node.y + node.height / 2 });
  }
  return positions;
}

function dummyNodeCount(component) {
  const indexById = new Map(component.nodes.map((node, index) => [node.id, index]));
  const children = component.nodes.map(() => []), indegree = new Int32Array(component.nodes.length);
  const layer = new Int32Array(component.nodes.length);
  for (const [source, target] of component.edges) {
    if (source === target) continue;
    children[indexById.get(source)].push(indexById.get(target));
    indegree[indexById.get(target)]++;
  }
  const queue = [];
  for (let index = 0; index < indegree.length; index++) if (!indegree[index]) queue.push(index);
  for (let head = 0; head < queue.length; head++) {
    for (const target of children[queue[head]]) {
      layer[target] = Math.max(layer[target], layer[queue[head]] + 1);
      if (!--indegree[target]) queue.push(target);
    }
  }
  let count = 0;
  for (const [source, target] of component.edges) {
    if (source === target) continue;
    count += Math.max(0, layer[indexById.get(target)] - layer[indexById.get(source)] - 1);
  }
  return count;
}

function placeFallback(component) {
  return new Map(component.nodes.map(node => [node.id, { x: node.x, y: node.y }]));
}

async function layoutComponent(component, options) {
  if (component.nodes.length === 1) {
    return { positions: new Map([[component.nodes[0].id, { x: 0, y: 0 }]]), optimal: false, fallback: false };
  }
  if (component.nodes.length <= MAX_OPTIMAL_NODES && component.edges.length <= MAX_OPTIMAL_EDGES) {
    try { return { positions: placeSmall(component, true), optimal: true, fallback: false }; }
    catch { /* d3-dag's fast check rejected the ILP; use the bounded heuristic. */ }
    return { positions: placeSmall(component, false), optimal: false, fallback: false };
  }
  if (component.nodes.length <= MAX_ELK_NODES && component.edges.length <= MAX_ELK_EDGES &&
      dummyNodeCount(component) <= MAX_ELK_DUMMY_NODES) {
    try { return { positions: await placeLarge(component, options), optimal: false, fallback: false }; }
    catch (error) {
      console.warn("ELK layered placement failed; using DAG placement", error);
    }
  }
  return { positions: placeFallback(component), optimal: false, fallback: true };
}

function componentBounds(component, positions) {
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
  for (const node of component.nodes) {
    const position = positions.get(node.id);
    minX = Math.min(minX, position.x - node.hw);
    minY = Math.min(minY, position.y - node.hh);
    maxX = Math.max(maxX, position.x + node.hw);
    maxY = Math.max(maxY, position.y + node.hh);
  }
  return { minX, minY, width: maxX - minX, height: maxY - minY };
}

export async function computeSugiyamaLayout(input, options = {}) {
  const engineOptions = { nodePlacement: "LINEAR_SEGMENTS", thoroughness: "7",
    crossingMinimization: "LAYER_SWEEP", greedySwitch: "TWO_SIDED", ...options };
  const components = [];
  for (const component of connectedComponents(input)) {
    const placed = await layoutComponent(component, engineOptions);
    components.push({ component, ...placed, bounds: componentBounds(component, placed.positions) });
  }
  let area = 0, widest = 0;
  for (const { bounds } of components) {
    area += (bounds.width + COMPONENT_GAP) * (bounds.height + COMPONENT_GAP);
    widest = Math.max(widest, bounds.width);
  }
  const targetWidth = Math.max(widest, Math.sqrt(area) * 1.4);
  const positions = [];
  let x = 0, y = 0, rowHeight = 0, optimalComponentCount = 0, fallbackComponentCount = 0;
  for (const placed of components) {
    const { component, bounds } = placed;
    if (x > 0 && x + bounds.width > targetWidth) {
      x = 0; y += rowHeight + COMPONENT_GAP; rowHeight = 0;
    }
    for (const node of component.nodes) {
      const position = placed.positions.get(node.id);
      positions.push({ id: node.id, x: position.x + x - bounds.minX, y: position.y + y - bounds.minY });
    }
    x += bounds.width + COMPONENT_GAP;
    rowHeight = Math.max(rowHeight, bounds.height);
    if (placed.optimal) optimalComponentCount++;
    if (placed.fallback) fallbackComponentCount++;
  }
  return { positions, componentCount: components.length, optimalComponentCount, fallbackComponentCount };
}

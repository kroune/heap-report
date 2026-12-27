/* Worker-only component-wise Sugiyama placement for the ordinary flat graph.
 * Small acyclic components use d3-dag; cyclic and large components use the
 * optimized ELK Layered WASM build with every original edge present. */

import { initSync as initElkWasm } from "./vendor/elk-rs/org_eclipse_elk_wasm.js";
import {
  coordSimplex, decrossOpt, decrossTwoLayer, graphConnect,
  layeringLongestPath, layeringSimplex, sugiyama,
} from "d3-dag";

const NODE_GAP_X = 30;
const NODE_GAP_Y = 76;
const COMPONENT_GAP = 60;
const MAX_OPTIMAL_NODES = 8;
const MAX_OPTIMAL_EDGES = 16;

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

function isCyclic(component) {
  const out = new Map(component.nodes.map(node => [node.id, []]));
  for (const [source, target] of component.edges) {
    if (source === target) return true;
    out.get(source).push(target);
  }
  const state = new Map();
  for (const start of out.keys()) {
    if (state.get(start)) continue;
    state.set(start, 1);
    const frames = [[start, 0]];
    while (frames.length) {
      const frame = frames[frames.length - 1], edges = out.get(frame[0]);
      if (frame[1] < edges.length) {
        const target = edges[frame[1]++], color = state.get(target) || 0;
        if (color === 1) return true;
        if (color === 0) {
          state.set(target, 1);
          frames.push([target, 0]);
        }
      } else {
        state.set(frame[0], 2);
        frames.pop();
      }
    }
  }
  return false;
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
  try {
    return await placeLargeWithElk(component, options);
  } catch (error) {
    // The application terminates its worker after a failure. Also drop the
    // instance here so direct callers never reuse a trapped WASM stack.
    elkInstance = undefined;
    throw error;
  }
}

async function placeLargeWithElk(component, options) {
  const elk = await getElk();
  let graph = {
    id: "root",
    layoutOptions: {
      "elk.algorithm": "layered",
      "elk.direction": "DOWN",
      "elk.edgeRouting": "NONE",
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
    edges: component.edges
      .map(([source, target], index) => ({
        id: `e${index}`, sources: [String(source)], targets: [String(target)],
      })),
  };
  let graphJson = JSON.stringify(graph);
  graph = undefined;
  const optionsJson = "{}";
  const encoder = new TextEncoder();
  let graphBytes = encoder.encode(graphJson), optionBytes = encoder.encode(optionsJson);
  const graphLength = graphBytes.length, optionLength = optionBytes.length;
  graphJson = undefined;
  const maxBytes = graphLength + optionLength;
  const inputPointer = elk.io_input_ptr(maxBytes) >>> 0;
  const memory = elk.wasm_memory(), input = new Uint8Array(memory.buffer, inputPointer, maxBytes);
  input.set(graphBytes, 0);
  input.set(optionBytes, graphLength);
  graphBytes = optionBytes = undefined;
  // Let GC reclaim the JS graph, JSON string and encoded copy before the large WASM layout.
  await new Promise(resolve => setTimeout(resolve, 0));
  const lengthResult = elk.layout_positions_json_io(graphLength, optionLength);
  const outputLength = (Array.isArray(lengthResult) ? lengthResult[0] : lengthResult) >>> 0;
  const outputPointer = elk.io_output_ptr() >>> 0;
  const output = new Uint8Array(memory.buffer, outputPointer, outputLength);
  const result = JSON.parse(new TextDecoder().decode(output));
  const positions = new Map(), inputById = new Map(component.nodes.map(node => [String(node.id), node]));
  for (const node of result) {
    const input = inputById.get(node.id);
    positions.set(Number(node.id), { x: node.x + input.hw, y: node.y + input.hh });
  }
  return positions;
}

async function layoutComponent(component, options) {
  if (isCyclic(component)) {
    return { positions: await placeLarge(component, options), optimal: false, cyclic: true };
  }
  if (component.nodes.length === 1) {
    return { positions: new Map([[component.nodes[0].id, { x: 0, y: 0 }]]), optimal: false, cyclic: false };
  }
  if (component.nodes.length <= MAX_OPTIMAL_NODES && component.edges.length <= MAX_OPTIMAL_EDGES) {
    try { return { positions: placeSmall(component, true), optimal: true }; }
    catch { /* d3-dag's fast check rejected the ILP; use the bounded heuristic. */ }
    return { positions: placeSmall(component, false), optimal: false };
  }
  return { positions: await placeLarge(component, options), optimal: false };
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
  let x = 0, y = 0, rowHeight = 0, optimalComponentCount = 0, cyclicComponentCount = 0;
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
    if (placed.cyclic) cyclicComponentCount++;
  }
  return { positions, componentCount: components.length, optimalComponentCount, cyclicComponentCount };
}

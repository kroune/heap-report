/* Shapes viz — WebGL2 bulk renderer. Static BVH indexes and geometry
   textures keep per-frame work proportional to visible geometry:

   - Wide outer views draw every edge as GL_LINES. Zoomed outer views use
     visible ids with curved line geometry at dense scales and antialiased
     cubic ribbons at detailed scales.
   - SCC backgrounds, internal curves and arrowheads are drawn here. Internal
     curves use four conservatively culled subcurves, preserving the same
     twelve-segment cubic geometry while avoiding off-screen rasterization.
   - Plain nodes use de-instanced indexed quads with texture vertex pulling.
   - Pass-through outer edges are dimmed; selection re-renders in full quality.

   Member boxes, text and selection decorations stay on the Canvas-2D overlay
   (canvas.js). No DOM beyond the supplied canvas, no fetch, no timers.
   createShapesGl returns null when WebGL2 is unavailable. */

import { buildEdgeBvh, queryEdgeBvh } from "./edge-bvh.js";
import { writeCubicSubcurveBounds } from "./cubic-cull.js";

const EDGE_SEGMENTS = 12;                       // bezier strip tessellation (culled pass)
const EDGE_MIN_PX = 0.75;                       // sub-pixel edges clamp to this
const EDGE_ALPHA_FLOOR = 0.015;                 // coverage alpha floor (keeps structure at fit)
const EDGE_AA_PX = 0.75;                        // analytic edge AA (MSAA is too costly at 4Mpx)
const TRANSIT_DIM = 0.35;                       // pass-through edge dim factor
const EDGE_RGBA = [74 / 255, 85 / 255, 104 / 255, 0.5];      // C_EDGE
const EDGE_OUT_RGBA = [121 / 255, 184 / 255, 255 / 255, 0.95]; // C_EDGE_OUT
const EDGE_IN_RGBA = [240 / 255, 136 / 255, 62 / 255, 0.95];   // C_EDGE_IN
const NODE_STROKE = [13 / 255, 17 / 255, 23 / 255];           // C_NODE_STROKE
const ROOT_STROKE = [232 / 255, 237 / 255, 245 / 255];        // C_ROOT_STROKE
const INTERNAL_RGBA = [154 / 255, 164 / 255, 178 / 255, 0.72]; // C_INTERNAL
const SCC_FILL_RGBA = [16 / 255, 23 / 255, 33 / 255, 1];       // C_SCC_FILL

const VIEW_UNIFORMS = `
uniform vec2 u_translate;
uniform float u_scale;
uniform vec2 u_view;`;

const CLIP = `
vec4 clipOf(vec2 screen) {
  return vec4(screen.x / u_view.x * 2.0 - 1.0, 1.0 - screen.y / u_view.y * 2.0, 0.0, 1.0);
}`;

/* Culled zoom pass: instanced cubic bezier ribbons, matching the Canvas-2D
   curve geometry (control points on the vertical midline). */
const EDGE_QUAD_VERT = `#version 300 es
precision highp float;
layout(location=0) in vec2 a_param;   // x: t along the curve, y: side (+-1)
layout(location=1) in vec4 a_ep;      // x0,y0 (source anchor) x1,y1 (target anchor)
layout(location=2) in vec4 a_cp;      // cubic control points p1,p2
layout(location=3) in float a_w;      // world-space width
${VIEW_UNIFORMS}
uniform float u_minPx;
uniform float u_widthBoost;
uniform float u_transitDim;
out float v_cov;
out float v_d;        // signed px distance from the centerline
flat out float v_half; // half draw width in px
flat out float v_transit;
${CLIP}
void main() {
  vec2 p0 = a_ep.xy, p3 = a_ep.zw;
  vec2 p1 = a_cp.xy, p2 = a_cp.zw;
  float t = a_param.x, mt = 1.0 - t;
  vec2 pos = mt*mt*mt*p0 + 3.0*mt*mt*t*p1 + 3.0*mt*t*t*p2 + t*t*t*p3;
  vec2 tangent = 3.0*mt*mt*(p1-p0) + 6.0*mt*t*(p2-p1) + 3.0*t*t*(p3-p2);
  if (dot(tangent, tangent) < 1e-12) tangent = p3 - p0;
  if (dot(tangent, tangent) < 1e-12) tangent = vec2(0.0, 1.0);
  vec2 n = normalize(vec2(-tangent.y, tangent.x));
  float wpx = a_w * u_scale * u_widthBoost;
  float drawPx = max(wpx, u_minPx);
  v_cov = clamp(wpx / drawPx, 0.0, 1.0);
  float halfPx = drawPx * 0.5 + ${EDGE_AA_PX.toFixed(4)};
  v_half = halfPx;
  v_d = a_param.y * halfPx;
  pos += n * (halfPx / u_scale) * a_param.y;
  vec2 s0 = p0 * u_scale + u_translate;
  vec2 s3 = p3 * u_scale + u_translate;
  bool in0 = all(greaterThanEqual(s0, vec2(0.0))) && all(lessThanEqual(s0, u_view));
  bool in3 = all(greaterThanEqual(s3, vec2(0.0))) && all(lessThanEqual(s3, u_view));
  v_transit = (in0 || in3) ? 1.0 : u_transitDim;
  gl_Position = clipOf(pos * u_scale + u_translate);
}`;

const EDGE_QUAD_FRAG = `#version 300 es
precision mediump float;
uniform vec4 u_color;
uniform float u_alphaFloor;
in float v_cov;
in float v_d;
flat in float v_half;
flat in float v_transit;
out vec4 o_color;
void main() {
  float aa = clamp((v_half - abs(v_d)) / ${EDGE_AA_PX.toFixed(4)}, 0.0, 1.0);
  float a = u_color.a * max(v_cov, u_alphaFloor) * aa * v_transit;
  o_color = vec4(u_color.rgb * a, a);
}`;

/* Wide pass: plain 1px lines. Edges that would exceed line width are only
   possible when few edges are visible — and then the quad pass runs instead. */
const LINE_VERT = `#version 300 es
precision highp float;
layout(location=0) in vec2 a_pos;     // this endpoint (anchor, world)
layout(location=1) in vec2 a_other;   // the opposite endpoint (world)
layout(location=2) in float a_w;      // world-space width
${VIEW_UNIFORMS}
uniform float u_transitDim;
flat out float v_alpha;
${CLIP}
void main() {
  float wpx = a_w * u_scale;
  float cov = clamp(wpx, 0.0, 1.0);
  vec2 s0 = a_pos * u_scale + u_translate;
  vec2 s1 = a_other * u_scale + u_translate;
  bool in0 = all(greaterThanEqual(s0, vec2(0.0))) && all(lessThanEqual(s0, u_view));
  bool in1 = all(greaterThanEqual(s1, vec2(0.0))) && all(lessThanEqual(s1, u_view));
  v_alpha = max(cov, ${EDGE_ALPHA_FLOOR.toFixed(4)}) * ((in0 || in1) ? 1.0 : u_transitDim);
  gl_Position = clipOf(s0);
}`;

const LINE_FRAG = `#version 300 es
precision mediump float;
uniform vec4 u_color;
flat in float v_alpha;
out vec4 o_color;
void main() {
  float a = u_color.a * v_alpha;
  o_color = vec4(u_color.rgb * a, a);
}`;

const SCC_GEOM = `
uniform sampler2D u_geom;
vec4 sccTexel(int id, int channel) {
  int at = id * 3 + channel;
  return texelFetch(u_geom, ivec2(at % 1024, at / 1024), 0);
}`;

const SCC_QUAD_VERT = `#version 300 es
precision highp float;
layout(location=0) in vec2 a_param;
layout(location=1) in float a_id;
${VIEW_UNIFORMS}
${SCC_GEOM}
uniform float u_minPx;
uniform float u_widthBoost;
uniform float u_transitDim;
uniform float u_instanceParts;
out float v_cov;
out float v_d;
flat out float v_half;
flat out float v_transit;
${CLIP}
void main() {
  float packed = floor(a_id + 0.5);
  int id = int(floor(packed / u_instanceParts));
  int part = int(mod(packed, u_instanceParts));
  vec4 ep = sccTexel(id, 0), cp = sccTexel(id, 1);
  vec2 p0 = ep.xy, p3 = ep.zw, p1 = cp.xy, p2 = cp.zw;
  float width = sccTexel(id, 2).x;
  float t = (float(part) + a_param.x) / u_instanceParts, mt = 1.0 - t;
  vec2 pos = mt*mt*mt*p0 + 3.0*mt*mt*t*p1 + 3.0*mt*t*t*p2 + t*t*t*p3;
  vec2 tangent = 3.0*mt*mt*(p1-p0) + 6.0*mt*t*(p2-p1) + 3.0*t*t*(p3-p2);
  if (dot(tangent, tangent) < 1e-12) tangent = p3 - p0;
  if (dot(tangent, tangent) < 1e-12) tangent = vec2(0.0, 1.0);
  vec2 n = normalize(vec2(-tangent.y, tangent.x));
  float wpx = width * u_scale * u_widthBoost;
  float drawPx = max(wpx, u_minPx);
  v_cov = clamp(wpx / drawPx, 0.0, 1.0);
  float halfPx = drawPx * 0.5 + ${EDGE_AA_PX.toFixed(4)};
  v_half = halfPx;
  v_d = a_param.y * halfPx;
  pos += n * (halfPx / u_scale) * a_param.y;
  vec2 s0 = p0 * u_scale + u_translate;
  vec2 s3 = p3 * u_scale + u_translate;
  bool in0 = all(greaterThanEqual(s0, vec2(0.0))) && all(lessThanEqual(s0, u_view));
  bool in3 = all(greaterThanEqual(s3, vec2(0.0))) && all(lessThanEqual(s3, u_view));
  v_transit = (in0 || in3) ? 1.0 : u_transitDim;
  gl_Position = clipOf(pos * u_scale + u_translate);
}`;

const SCC_LINE_VERT = `#version 300 es
precision highp float;
layout(location=0) in float a_t;
layout(location=1) in float a_id;
${VIEW_UNIFORMS}
${SCC_GEOM}
uniform float u_instanceParts;
uniform float u_widthBoost;
uniform float u_transitDim;
uniform float u_alphaFloor;
flat out float v_alpha;
${CLIP}
void main() {
  float packed = floor(a_id + 0.5);
  int id = int(floor(packed / u_instanceParts));
  int part = int(mod(packed, u_instanceParts));
  vec4 ep = sccTexel(id, 0), cp = sccTexel(id, 1);
  vec2 p0 = ep.xy, p3 = ep.zw, p1 = cp.xy, p2 = cp.zw;
  float t = (float(part) + a_t) / u_instanceParts, mt = 1.0 - t;
  vec2 pos = mt*mt*mt*p0 + 3.0*mt*mt*t*p1 + 3.0*mt*t*t*p2 + t*t*t*p3;
  float width = sccTexel(id, 2).x;
  vec2 s0 = p0 * u_scale + u_translate, s3 = p3 * u_scale + u_translate;
  bool in0 = all(greaterThanEqual(s0, vec2(0.0))) && all(lessThanEqual(s0, u_view));
  bool in3 = all(greaterThanEqual(s3, vec2(0.0))) && all(lessThanEqual(s3, u_view));
  v_alpha = max(clamp(width * u_scale * u_widthBoost, 0.0, 1.0), u_alphaFloor) *
    ((in0 || in3) ? 1.0 : u_transitDim);
  gl_Position = clipOf(pos * u_scale + u_translate);
}`;

/* SCC arrowheads share the culled cubic-edge instance buffer. Barycentric
   coordinates provide analytic antialiasing without MSAA. */
const SCC_ARROW_VERT = `#version 300 es
precision highp float;
layout(location=1) in float a_id;
${VIEW_UNIFORMS}
${SCC_GEOM}
uniform float u_instanceParts;
out vec3 v_bary;
${CLIP}
void main() {
  float packed = floor(a_id + 0.5);
  int id = int(floor(packed / u_instanceParts));
  int part = int(mod(packed, u_instanceParts));
  if (part != int(u_instanceParts) - 1) {
    v_bary = vec3(0.0);
    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
    return;
  }
  vec2 p3 = sccTexel(id, 0).zw, p2 = sccTexel(id, 1).zw;
  vec2 delta = p3 - p2;
  float angle = atan(delta.y, delta.x);
  float size = max(2.5, min(6.0, 3.0 / u_scale));
  vec2 pos;
  if (gl_VertexID == 0) {
    pos = p3;
    v_bary = vec3(1.0, 0.0, 0.0);
  } else if (gl_VertexID == 1) {
    pos = p3 - size * vec2(cos(angle - 0.5235987756), sin(angle - 0.5235987756));
    v_bary = vec3(0.0, 1.0, 0.0);
  } else {
    pos = p3 - size * vec2(cos(angle + 0.5235987756), sin(angle + 0.5235987756));
    v_bary = vec3(0.0, 0.0, 1.0);
  }
  gl_Position = clipOf(pos * u_scale + u_translate);
}`;

const SCC_ARROW_FRAG = `#version 300 es
precision mediump float;
uniform vec4 u_color;
in vec3 v_bary;
out vec4 o_color;
void main() {
  float d = min(v_bary.x, min(v_bary.y, v_bary.z));
  float a = u_color.a * clamp(d / max(fwidth(d), 1e-5), 0.0, 1.0);
  o_color = vec4(u_color.rgb * a, a);
}`;

/* Opaque SCC backgrounds must be below their GL internal edges but above
   the outer graph, just like the former Canvas-2D paint order. */
const SOLID_RECT_VERT = `#version 300 es
precision highp float;
${VIEW_UNIFORMS}
uniform vec2 u_center;
uniform vec2 u_half;
${CLIP}
void main() {
  vec2 c = vec2(gl_VertexID == 1 || gl_VertexID == 3 ? 1.0 : -1.0,
    gl_VertexID >= 2 ? 1.0 : -1.0);
  gl_Position = clipOf((u_center + c * u_half) * u_scale + u_translate);
}`;

const SOLID_RECT_FRAG = `#version 300 es
precision mediump float;
uniform vec4 u_color;
out vec4 o_color;
void main() { o_color = u_color; }
`;

/* Nodes: de-instanced quads, two triangles per node, data pulled from
   textures by vertex id. Circles with SDF anti-aliasing and border rings. */
const NODE_VERT = `#version 300 es
precision highp float;
${VIEW_UNIFORMS}
uniform sampler2D u_geom;    // x, y, rad, root
uniform sampler2D u_fill;    // category rgb
out vec2 v_local;      // px offset from center
out float v_radPx;
out vec3 v_rgb;
out float v_root;
${CLIP}
void main() {
  int id = gl_VertexID >> 2;
  int corner = gl_VertexID & 3;
  ivec2 at = ivec2(id & 1023, id >> 10);
  vec4 geom = texelFetch(u_geom, at, 0);
  vec2 c = vec2(corner == 1 || corner == 3 ? 1.0 : -1.0, corner >= 2 ? 1.0 : -1.0);
  float radPx = max(geom.z * u_scale, 0.5);
  float pad = radPx + 2.0;
  vec2 center = geom.xy * u_scale + u_translate;
  v_local = c * pad;
  v_radPx = radPx;
  v_rgb = texelFetch(u_fill, at, 0).rgb;
  v_root = geom.w;
  gl_Position = clipOf(center + c * pad);
}`;

const NODE_FRAG = `#version 300 es
precision mediump float;
uniform vec3 u_stroke;
uniform vec3 u_rootStroke;
in vec2 v_local;
in float v_radPx;
in vec3 v_rgb;
in float v_root;
out vec4 o_color;
void main() {
  float d = length(v_local) - v_radPx;
  float aa = 0.75;
  float fill = 1.0 - smoothstep(-aa, aa, d);
  if (fill <= 0.0) discard;
  bool root = v_root > 0.5;
  float bw = v_radPx >= 6.0 ? (root ? 1.6 : 0.8) : 0.0;
  float ring = bw > 0.0 ? (1.0 - smoothstep(-aa, aa, -(d + bw))) : 0.0;
  vec3 rgb = mix(v_rgb, root ? u_rootStroke : u_stroke, ring);
  float a = fill * mix(0.85, 1.0, ring);
  o_color = vec4(rgb * a, a);
}`;

function compile(gl, type, src) {
  const sh = gl.createShader(type);
  gl.shaderSource(sh, src);
  gl.compileShader(sh);
  if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS))
    throw new Error("shader: " + gl.getShaderInfoLog(sh));
  return sh;
}

function link(gl, vs, fs) {
  const p = gl.createProgram();
  gl.attachShader(p, compile(gl, gl.VERTEX_SHADER, vs));
  gl.attachShader(p, compile(gl, gl.FRAGMENT_SHADER, fs));
  gl.linkProgram(p);
  if (!gl.getProgramParameter(p, gl.LINK_STATUS))
    throw new Error("program: " + gl.getProgramInfoLog(p));
  return p;
}

function parseHex(color) {
  const m = /^#([0-9a-f]{6})$/i.exec(color || "");
  if (!m) return [125, 133, 144];
  const v = parseInt(m[1], 16);
  return [(v >> 16) & 255, (v >> 8) & 255, v & 255];
}

/* Strip geometry shared by every culled edge instance: (t, side) pairs. */
function lineTessellation(segments) {
  const values = new Float32Array(segments * 2);
  for (let i = 0; i < segments; i++) {
    values[i * 2] = i / segments;
    values[i * 2 + 1] = (i + 1) / segments;
  }
  return values;
}

function edgeStrip(segments = EDGE_SEGMENTS) {
  const verts = new Float32Array((segments + 1) * 4);
  for (let i = 0; i <= segments; i++) {
    const t = i / segments;
    verts[i * 4] = t; verts[i * 4 + 1] = 1;
    verts[i * 4 + 2] = t; verts[i * 4 + 3] = -1;
  }
  return verts;
}

export function createShapesGl(canvas) {
  let gl = null;
  try {
    gl = canvas.getContext("webgl2", {
      alpha: true, antialias: false, premultipliedAlpha: true,
      depth: false, stencil: false, powerPreference: "high-performance",
    });
  } catch { gl = null; }
  if (!gl) return null;

  const quadProg = link(gl, EDGE_QUAD_VERT, EDGE_QUAD_FRAG);
  const lineProg = link(gl, LINE_VERT, LINE_FRAG);
  const sccArrowProg = link(gl, SCC_ARROW_VERT, SCC_ARROW_FRAG);
  const sccLineProg = link(gl, SCC_LINE_VERT, LINE_FRAG);
  const sccQuadProg = link(gl, SCC_QUAD_VERT, EDGE_QUAD_FRAG);
  const solidRectProg = link(gl, SOLID_RECT_VERT, SOLID_RECT_FRAG);
  const nodeProg = link(gl, NODE_VERT, NODE_FRAG);
  const U = (p, names) => Object.fromEntries(names.map(n => [n, gl.getUniformLocation(p, "u_" + n)]));
  const quadU = U(quadProg, ["translate", "scale", "view", "minPx", "widthBoost", "color",
    "alphaFloor", "transitDim"]);
  const lineU = U(lineProg, ["translate", "scale", "view", "color", "transitDim"]);
  const sccArrowU = U(sccArrowProg, ["translate", "scale", "view", "color", "geom", "instanceParts"]);
  const sccLineU = U(sccLineProg, ["translate", "scale", "view", "color", "geom", "instanceParts",
    "widthBoost", "transitDim", "alphaFloor"]);
  const sccQuadU = U(sccQuadProg, ["translate", "scale", "view", "minPx", "widthBoost",
    "color", "alphaFloor", "transitDim", "geom", "instanceParts"]);
  const solidRectU = U(solidRectProg, ["translate", "scale", "view", "center", "half", "color"]);
  const nodeU = U(nodeProg, ["translate", "scale", "view", "stroke", "rootStroke", "geom", "fill"]);

  const stripBuf = gl.createBuffer(), sccStripBuf = gl.createBuffer();
  const sccLineTessBuf = gl.createBuffer(), outerLineTessBuf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, stripBuf);
  gl.bufferData(gl.ARRAY_BUFFER, edgeStrip(), gl.STATIC_DRAW);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccStripBuf);
  gl.bufferData(gl.ARRAY_BUFFER, edgeStrip(3), gl.STATIC_DRAW);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccLineTessBuf);
  gl.bufferData(gl.ARRAY_BUFFER, lineTessellation(3), gl.STATIC_DRAW);
  gl.bindBuffer(gl.ARRAY_BUFFER, outerLineTessBuf);
  gl.bufferData(gl.ARRAY_BUFFER, lineTessellation(EDGE_SEGMENTS), gl.STATIC_DRAW);
  const cullBuf = gl.createBuffer(), selOutBuf = gl.createBuffer(), selInBuf = gl.createBuffer();
  const sccCullBuf = gl.createBuffer();
  const lineBuf = gl.createBuffer();
  const nodeIdx = gl.createBuffer();
  const geomTex = gl.createTexture(), fillTex = gl.createTexture();
  const outerGeomTex = gl.createTexture(), sccGeomTex = gl.createTexture();

  function quadVao(instBuf) {
    const vao = gl.createVertexArray();
    gl.bindVertexArray(vao);
    gl.bindBuffer(gl.ARRAY_BUFFER, stripBuf);
    gl.enableVertexAttribArray(0);
    gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 8, 0);
    gl.bindBuffer(gl.ARRAY_BUFFER, instBuf);
    gl.enableVertexAttribArray(1);
    gl.vertexAttribPointer(1, 4, gl.FLOAT, false, 36, 0);
    gl.vertexAttribDivisor(1, 1);
    gl.enableVertexAttribArray(2);
    gl.vertexAttribPointer(2, 4, gl.FLOAT, false, 36, 16);
    gl.vertexAttribDivisor(2, 1);
    gl.enableVertexAttribArray(3);
    gl.vertexAttribPointer(3, 1, gl.FLOAT, false, 36, 32);
    gl.vertexAttribDivisor(3, 1);
    gl.bindVertexArray(null);
    return vao;
  }
  const cullVao = gl.createVertexArray();
  gl.bindVertexArray(cullVao);
  gl.bindBuffer(gl.ARRAY_BUFFER, stripBuf);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 8, 0);
  gl.bindBuffer(gl.ARRAY_BUFFER, cullBuf);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 1, gl.FLOAT, false, 4, 0);
  gl.vertexAttribDivisor(1, 1);
  const selOutVao = quadVao(selOutBuf);
  const selInVao = quadVao(selInBuf);
  const sccCullVao = gl.createVertexArray();
  gl.bindVertexArray(sccCullVao);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccStripBuf);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 8, 0);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccCullBuf);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 1, gl.FLOAT, false, 4, 0);
  gl.vertexAttribDivisor(1, 1);
  const outerLineVao = gl.createVertexArray();
  gl.bindVertexArray(outerLineVao);
  gl.bindBuffer(gl.ARRAY_BUFFER, outerLineTessBuf);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 1, gl.FLOAT, false, 4, 0);
  gl.bindBuffer(gl.ARRAY_BUFFER, cullBuf);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 1, gl.FLOAT, false, 4, 0);
  gl.vertexAttribDivisor(1, 1);
  const sccLineVao = gl.createVertexArray();
  gl.bindVertexArray(sccLineVao);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccLineTessBuf);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 1, gl.FLOAT, false, 4, 0);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccCullBuf);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 1, gl.FLOAT, false, 4, 0);
  gl.vertexAttribDivisor(1, 1);
  const sccArrowVao = gl.createVertexArray();
  gl.bindVertexArray(sccArrowVao);
  gl.bindBuffer(gl.ARRAY_BUFFER, sccCullBuf);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 1, gl.FLOAT, false, 4, 0);
  gl.vertexAttribDivisor(1, 1);
  const solidRectVao = gl.createVertexArray();
  gl.bindVertexArray(null);

  const lineVao = gl.createVertexArray();
  gl.bindVertexArray(lineVao);
  gl.bindBuffer(gl.ARRAY_BUFFER, lineBuf);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 20, 0);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 20, 8);
  gl.enableVertexAttribArray(2);
  gl.vertexAttribPointer(2, 1, gl.FLOAT, false, 20, 16);
  gl.bindVertexArray(null);

  const nodeVao = gl.createVertexArray();
  gl.bindVertexArray(nodeVao);
  gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, nodeIdx);
  gl.bindVertexArray(null);

  gl.disable(gl.DEPTH_TEST);
  gl.enable(gl.BLEND);
  gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);   // premultiplied alpha

  let edgeData = null;    // p0, p3, p1, p2, width — 9 floats per edge (selection)
  let outerBvh = null, outerVisible = null, outerCullData = null;
  let sccEdgeData = null, sccEdgeBounds = null, sccFineBounds = null, sccCullData = null;
  let sccStarts = null, sccOwner = null;
  let sccMult = null, sccLabelPos = null;
  let sccBvh = null, sccVisible = null;
  let sccCullCount = 0;
  let edgeCount = 0, nodeCount = 0;
  let cullCount = -1;     // -1: no cull list -> wide line pass
  let selOutCount = 0, selInCount = 0;
  let disposed = false;
  const stats = { outerEdges: -1, sccEdges: 0, sccCandidates: 0, sccInstances: 0 };

  function upload(N, E, ew, fills) {
    edgeCount = E.length;
    edgeData = new Float32Array(edgeCount * 9);
    const outerTexData = new Float32Array(Math.max(1, Math.ceil(edgeCount * 3 / 1024)) * 1024 * 4);
    const outerBounds = new Float32Array(edgeCount * 4);
    outerVisible = new Uint32Array(edgeCount);
    outerCullData = new Float32Array(edgeCount);
    const lines = new Float32Array(edgeCount * 10);
    for (let i = 0; i < edgeCount; i++) {
      const edge = E[i], a = N[edge.s], t = N[edge.t], o = i * 9;
      const x0 = edge.x0 ?? a.x, y0 = edge.y0 ?? (a.y + a.hh + 2);
      const x1 = edge.x1 ?? t.x, y1 = edge.y1 ?? (t.y - t.hh - 4);
      const my = (y0 + y1) / 2;
      edgeData[o] = x0; edgeData[o + 1] = y0;
      edgeData[o + 2] = x1; edgeData[o + 3] = y1;
      edgeData[o + 4] = edge.c1x ?? x0; edgeData[o + 5] = edge.c1y ?? my;
      edgeData[o + 6] = edge.c2x ?? x1; edgeData[o + 7] = edge.c2y ?? my;
      edgeData[o + 8] = ew[i];
      const to = i * 12, tb = i * 4;
      outerTexData[to] = x0; outerTexData[to + 1] = y0;
      outerTexData[to + 2] = x1; outerTexData[to + 3] = y1;
      outerTexData[to + 4] = edgeData[o + 4]; outerTexData[to + 5] = edgeData[o + 5];
      outerTexData[to + 6] = edgeData[o + 6]; outerTexData[to + 7] = edgeData[o + 7];
      outerTexData[to + 8] = ew[i];
      outerBounds[tb] = Math.min(x0, x1, edgeData[o + 4], edgeData[o + 6]);
      outerBounds[tb + 1] = Math.min(y0, y1, edgeData[o + 5], edgeData[o + 7]);
      outerBounds[tb + 2] = Math.max(x0, x1, edgeData[o + 4], edgeData[o + 6]);
      outerBounds[tb + 3] = Math.max(y0, y1, edgeData[o + 5], edgeData[o + 7]);
      const l = i * 10;
      lines[l] = x0; lines[l + 1] = y0; lines[l + 2] = x1; lines[l + 3] = y1; lines[l + 4] = ew[i];
      lines[l + 5] = x1; lines[l + 6] = y1; lines[l + 7] = x0; lines[l + 8] = y0; lines[l + 9] = ew[i];
    }
    outerBvh = buildEdgeBvh(outerBounds, 32);
    const outerRows = Math.max(1, Math.ceil(edgeCount * 3 / 1024));
    gl.activeTexture(gl.TEXTURE2);
    gl.bindTexture(gl.TEXTURE_2D, outerGeomTex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA32F, 1024, outerRows, 0, gl.RGBA, gl.FLOAT, outerTexData);
    gl.bindBuffer(gl.ARRAY_BUFFER, lineBuf);
    gl.bufferData(gl.ARRAY_BUFFER, lines, gl.STATIC_DRAW);

    // SCC containers are painted by the overlay; plain nodes go to textures.
    let plain = 0;
    for (let u = 0; u < N.length; u++) if (!N[u].scc) plain++;
    nodeCount = plain;
    const rows = Math.max(1, Math.ceil(plain / 1024));
    const geom = new Float32Array(1024 * rows * 4);
    const fill = new Uint8Array(1024 * rows * 4);
    let w = 0;
    for (let u = 0; u < N.length; u++) {
      const n = N[u];
      if (n.scc) continue;
      geom[w * 4] = n.x; geom[w * 4 + 1] = n.y; geom[w * 4 + 2] = n.rad;
      geom[w * 4 + 3] = n.roots ? 1 : 0;
      const rgb = parseHex(fills[u]);
      fill[w * 4] = rgb[0]; fill[w * 4 + 1] = rgb[1]; fill[w * 4 + 2] = rgb[2]; fill[w * 4 + 3] = 255;
      w++;
    }
    const tex = (t, unit, internal, format, type, data) => {
      gl.activeTexture(gl.TEXTURE0 + unit);
      gl.bindTexture(gl.TEXTURE_2D, t);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
      gl.texImage2D(gl.TEXTURE_2D, 0, internal, 1024, rows, 0, format, type, data);
    };
    tex(geomTex, 0, gl.RGBA32F, gl.RGBA, gl.FLOAT, geom);
    tex(fillTex, 1, gl.RGBA8, gl.RGBA, gl.UNSIGNED_BYTE, fill);

    const idx = new Uint32Array(plain * 6);
    for (let i = 0; i < plain; i++) {
      const v = i * 4, o = i * 6;
      idx[o] = v; idx[o + 1] = v + 1; idx[o + 2] = v + 2;
      idx[o + 3] = v + 2; idx[o + 4] = v + 1; idx[o + 5] = v + 3;
    }
    gl.bindVertexArray(nodeVao);
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, nodeIdx);
    gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, idx, gl.STATIC_DRAW);
    gl.bindVertexArray(null);

    let internalCount = 0;
    for (const nd of N) if (nd.scc) internalCount += nd.scc.edges.length;
    sccEdgeData = new Float32Array(Math.max(1, Math.ceil(internalCount * 3 / 1024)) * 1024 * 4);
    sccEdgeBounds = new Float32Array(internalCount * 4);
    sccFineBounds = new Float32Array(internalCount * 16);
    sccCullData = new Float32Array(internalCount * 4);
    sccStarts = new Uint32Array(N.length);
    sccOwner = new Uint32Array(internalCount);
    sccMult = new Uint32Array(internalCount);
    sccLabelPos = new Float64Array(internalCount * 2);
    sccVisible = new Uint32Array(internalCount);
    let at = 0;
    for (let u = 0; u < N.length; u++) {
      const nd = N[u];
      if (!nd.scc) continue;
      sccStarts[u] = at;
      for (const e of nd.scc.edges) {
        const o = at * 12, b = at * 4;
        const x0 = nd.x + e.x1, y0 = nd.y + e.y1;
        const x1 = nd.x + e.x2, y1 = nd.y + e.y2;
        const c1x = nd.x + e.c1x, c1y = nd.y + e.c1y;
        const c2x = nd.x + e.c2x, c2y = nd.y + e.c2y;
        sccEdgeData[o] = x0; sccEdgeData[o + 1] = y0;
        sccEdgeData[o + 2] = x1; sccEdgeData[o + 3] = y1;
        sccEdgeData[o + 4] = c1x; sccEdgeData[o + 5] = c1y;
        sccEdgeData[o + 6] = c2x; sccEdgeData[o + 7] = c2y;
        sccOwner[at] = u;
        sccMult[at] = e.mult;
        sccLabelPos[at * 2] = nd.x + e.mx;
        sccLabelPos[at * 2 + 1] = nd.y + e.my;
        sccEdgeData[o + 8] = 0.8; // Canvas uses a constant 0.8 CSS-px stroke.
        sccEdgeBounds[b] = Math.min(x0, x1, c1x, c2x);
        sccEdgeBounds[b + 1] = Math.min(y0, y1, c1y, c2y);
        sccEdgeBounds[b + 2] = Math.max(x0, x1, c1x, c2x);
        sccEdgeBounds[b + 3] = Math.max(y0, y1, c1y, c2y);
        writeCubicSubcurveBounds(x0, y0, c1x, c1y, c2x, c2y, x1, y1, sccFineBounds, at * 16);
        at++;
      }
    }
    sccBvh = buildEdgeBvh(sccEdgeBounds, 32);
    const sccRows = Math.max(1, Math.ceil(internalCount * 3 / 1024));
    gl.activeTexture(gl.TEXTURE2);
    gl.bindTexture(gl.TEXTURE_2D, sccGeomTex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA32F, 1024, sccRows, 0, gl.RGBA, gl.FLOAT, sccEdgeData);
    sccEdgeData = null;
    gl.bindBuffer(gl.ARRAY_BUFFER, sccCullBuf);
    gl.bufferData(gl.ARRAY_BUFFER, sccCullData.byteLength, gl.DYNAMIC_DRAW);
  }

  function fillIds(buf, ids) {
    if (!ids || !ids.length || !edgeData) {
      gl.bindBuffer(gl.ARRAY_BUFFER, buf);
      gl.bufferData(gl.ARRAY_BUFFER, 0, gl.DYNAMIC_DRAW);
      return 0;
    }
    const data = new Float32Array(ids.length * 9);
    for (let i = 0; i < ids.length; i++)
      data.set(edgeData.subarray(ids[i] * 9, ids[i] * 9 + 9), i * 9);
    gl.bindBuffer(gl.ARRAY_BUFFER, buf);
    gl.bufferData(gl.ARRAY_BUFFER, data, gl.DYNAMIC_DRAW);
    return ids.length;
  }

  function cullOuter(x0, y0, x1, y1, maxEdges) {
    const count = queryEdgeBvh(outerBvh, x0, y0, x1, y1, outerVisible);
    if (count > maxEdges) cullCount = -1;
    else {
      cullCount = count;
      for (let i = 0; i < count; i++) outerCullData[i] = outerVisible[i];
      if (count) {
        gl.bindBuffer(gl.ARRAY_BUFFER, cullBuf);
        gl.bufferData(gl.ARRAY_BUFFER, outerCullData.subarray(0, count), gl.DYNAMIC_DRAW);
      }
    }
    stats.outerEdges = cullCount;
    return cullCount;
  }

  /* An empty list disables the zoom pass; null selects the wide line pass. */
  function setCull(ids) {
    cullCount = ids ? 0 : -1;
    stats.outerEdges = cullCount;
  }

  /* outIds/inIds: edge indices (or null to clear). */
  function setSelection(outIds, inIds) {
    selOutCount = fillIds(selOutBuf, outIds);
    selInCount = fillIds(selInBuf, inIds);
  }

  function prepareSccEdges(passes) {
    sccCullCount = 0;
    let visibleEdges = 0;
    const pad = 8; // Includes every arrowhead and the sub-pixel stroke.
    const single = passes.length === 1 ? passes[0] : null;
    const active = single ? null : new Map();
    for (const pass of passes) {
      if (!single) active.set(pass.u, pass);
      if (pass.edgeLabels) pass.edgeIds = [];
    }
    const first = passes[0];
    const x0 = first.vx0 - pad, y0 = first.vy0 - pad;
    const x1 = first.vx1 + pad, y1 = first.vy1 + pad;
    const visibleCount = queryEdgeBvh(sccBvh, x0, y0, x1, y1, sccVisible);
    for (let p = 0; p < visibleCount; p++) {
      const i = sccVisible[p], owner = sccOwner[i];
      if (single && owner !== single.u) continue;
      const pass = single || active.get(owner);
      if (!pass) continue;
      let visible = false;
      for (let part = 0; part < 4; part++) {
        const b = i * 16 + part * 4;
        if (sccFineBounds[b + 2] < x0 || sccFineBounds[b] > x1 ||
            sccFineBounds[b + 3] < y0 || sccFineBounds[b + 1] > y1) continue;
        visible = true;
        sccCullData[sccCullCount++] = i * 4 + part;
      }
      if (!visible) continue;
      visibleEdges++;
      if (pass.edgeLabels && sccMult[i] > 1 &&
          sccLabelPos[i * 2] >= pass.vx0 && sccLabelPos[i * 2] <= pass.vx1 &&
          sccLabelPos[i * 2 + 1] >= pass.vy0 && sccLabelPos[i * 2 + 1] <= pass.vy1)
        pass.edgeIds.push(i - sccStarts[owner]);
    }
    stats.sccCandidates = visibleCount;
    stats.sccEdges = visibleEdges;
    stats.sccInstances = sccCullCount;
    if (sccCullCount) {
      gl.bindBuffer(gl.ARRAY_BUFFER, sccCullBuf);
      gl.bufferData(gl.ARRAY_BUFFER, sccCullData.subarray(0, sccCullCount), gl.DYNAMIC_DRAW);
    }
  }

  function drawQuadPass(vao, count, zm, w, h, color, widthBoost, minPx, alphaFloor, transitDim) {
    if (!count) return;
    gl.bindVertexArray(vao);
    gl.uniform2f(quadU.translate, zm.x, zm.y);
    gl.uniform1f(quadU.scale, zm.k);
    gl.uniform2f(quadU.view, w, h);
    gl.uniform1f(quadU.minPx, minPx);
    gl.uniform1f(quadU.widthBoost, widthBoost);
    gl.uniform1f(quadU.alphaFloor, alphaFloor);
    gl.uniform1f(quadU.transitDim, transitDim);
    gl.uniform4f(quadU.color, color[0], color[1], color[2], color[3]);
    gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, (EDGE_SEGMENTS + 1) * 2, count);
  }

  function drawTexturedQuadPass(vao, count, zm, w, h, color, widthBoost, minPx, alphaFloor, transitDim,
    parts = 1, segments = EDGE_SEGMENTS) {
    if (!count) return;
    gl.useProgram(sccQuadProg);
    gl.bindVertexArray(vao);
    gl.uniform1i(sccQuadU.geom, 2);
    gl.uniform2f(sccQuadU.translate, zm.x, zm.y);
    gl.uniform1f(sccQuadU.scale, zm.k);
    gl.uniform2f(sccQuadU.view, w, h);
    gl.uniform1f(sccQuadU.minPx, minPx);
    gl.uniform1f(sccQuadU.widthBoost, widthBoost);
    gl.uniform1f(sccQuadU.alphaFloor, alphaFloor);
    gl.uniform1f(sccQuadU.transitDim, transitDim);
    gl.uniform1f(sccQuadU.instanceParts, parts);
    gl.uniform4f(sccQuadU.color, color[0], color[1], color[2], color[3]);
    gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, (segments + 1) * 2, count);
  }

  function draw(zm, w, h, dpr, sccPasses = []) {
    if (disposed || gl.isContextLost()) return;
    const pw = Math.max(1, Math.round(w * dpr)), ph = Math.max(1, Math.round(h * dpr));
    if (canvas.width !== pw || canvas.height !== ph) { canvas.width = pw; canvas.height = ph; }
    gl.viewport(0, 0, pw, ph);
    gl.clearColor(0, 0, 0, 0);
    gl.clear(gl.COLOR_BUFFER_BIT);

    if (cullCount >= 0) {
      gl.activeTexture(gl.TEXTURE2);
      gl.bindTexture(gl.TEXTURE_2D, outerGeomTex);
      if (zm.k < 0.35) {
        gl.useProgram(sccLineProg);
        gl.bindVertexArray(outerLineVao);
        gl.uniform1i(sccLineU.geom, 2);
        gl.uniform1f(sccLineU.instanceParts, 1);
        gl.uniform1f(sccLineU.widthBoost, 1);
        gl.uniform1f(sccLineU.transitDim, TRANSIT_DIM);
        gl.uniform1f(sccLineU.alphaFloor, EDGE_ALPHA_FLOOR);
        gl.uniform2f(sccLineU.translate, zm.x, zm.y);
        gl.uniform1f(sccLineU.scale, zm.k);
        gl.uniform2f(sccLineU.view, w, h);
        gl.uniform4f(sccLineU.color, EDGE_RGBA[0], EDGE_RGBA[1], EDGE_RGBA[2], EDGE_RGBA[3]);
        gl.drawArraysInstanced(gl.LINES, 0, EDGE_SEGMENTS * 2, cullCount);
      } else {
        drawTexturedQuadPass(cullVao, cullCount, zm, w, h, EDGE_RGBA, 1, EDGE_MIN_PX,
          EDGE_ALPHA_FLOOR, TRANSIT_DIM);
      }
    } else if (edgeCount) {
      gl.useProgram(lineProg);
      gl.bindVertexArray(lineVao);
      gl.uniform2f(lineU.translate, zm.x, zm.y);
      gl.uniform1f(lineU.scale, zm.k);
      gl.uniform2f(lineU.view, w, h);
      gl.uniform1f(lineU.transitDim, TRANSIT_DIM);
      gl.uniform4f(lineU.color, EDGE_RGBA[0], EDGE_RGBA[1], EDGE_RGBA[2], EDGE_RGBA[3]);
      gl.drawArrays(gl.LINES, 0, edgeCount * 2);
    }

    if (nodeCount) {
      gl.useProgram(nodeProg);
      gl.bindVertexArray(nodeVao);
      gl.activeTexture(gl.TEXTURE0);
      gl.bindTexture(gl.TEXTURE_2D, geomTex);
      gl.activeTexture(gl.TEXTURE1);
      gl.bindTexture(gl.TEXTURE_2D, fillTex);
      gl.uniform1i(nodeU.geom, 0);
      gl.uniform1i(nodeU.fill, 1);
      gl.uniform2f(nodeU.translate, zm.x, zm.y);
      gl.uniform1f(nodeU.scale, zm.k);
      gl.uniform2f(nodeU.view, w, h);
      gl.uniform3f(nodeU.stroke, NODE_STROKE[0], NODE_STROKE[1], NODE_STROKE[2]);
      gl.uniform3f(nodeU.rootStroke, ROOT_STROKE[0], ROOT_STROKE[1], ROOT_STROKE[2]);
      gl.drawElements(gl.TRIANGLES, nodeCount * 6, gl.UNSIGNED_INT, 0);
    }

    if (selOutCount || selInCount) {
      gl.useProgram(quadProg);
      drawQuadPass(selOutVao, selOutCount, zm, w, h, EDGE_OUT_RGBA, 1.5, 1.25, 1, 1);
      drawQuadPass(selInVao, selInCount, zm, w, h, EDGE_IN_RGBA, 1.5, 1.25, 1, 1);
    }

    if (sccPasses.length) {
      prepareSccEdges(sccPasses);
      gl.useProgram(solidRectProg);
      gl.bindVertexArray(solidRectVao);
      gl.uniform2f(solidRectU.translate, zm.x, zm.y);
      gl.uniform1f(solidRectU.scale, zm.k);
      gl.uniform2f(solidRectU.view, w, h);
      gl.uniform4f(solidRectU.color, SCC_FILL_RGBA[0], SCC_FILL_RGBA[1], SCC_FILL_RGBA[2], 1);
      for (const pass of sccPasses) {
        gl.uniform2f(solidRectU.center, pass.x, pass.y);
        gl.uniform2f(solidRectU.half, pass.hw, pass.hh);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      }
      if (sccCullCount) {
        gl.activeTexture(gl.TEXTURE2);
        gl.bindTexture(gl.TEXTURE_2D, sccGeomTex);
        if (zm.k < 0.35) {
          gl.useProgram(sccLineProg);
          gl.bindVertexArray(sccLineVao);
          gl.uniform1i(sccLineU.geom, 2);
          gl.uniform1f(sccLineU.instanceParts, 4);
          gl.uniform1f(sccLineU.widthBoost, 1 / zm.k);
          gl.uniform1f(sccLineU.transitDim, 1);
          gl.uniform1f(sccLineU.alphaFloor, 0);
          gl.uniform2f(sccLineU.translate, zm.x, zm.y);
          gl.uniform1f(sccLineU.scale, zm.k);
          gl.uniform2f(sccLineU.view, w, h);
          gl.uniform4f(sccLineU.color, INTERNAL_RGBA[0], INTERNAL_RGBA[1], INTERNAL_RGBA[2], INTERNAL_RGBA[3]);
          gl.drawArraysInstanced(gl.LINES, 0, 6, sccCullCount);
        } else {
          drawTexturedQuadPass(sccCullVao, sccCullCount, zm, w, h, INTERNAL_RGBA, 1 / zm.k,
            0.8, 1, 1, 4, 3);
        }
        gl.useProgram(sccArrowProg);
        gl.bindVertexArray(sccArrowVao);
        gl.uniform1i(sccArrowU.geom, 2);
        gl.uniform1f(sccArrowU.instanceParts, 4);
        gl.uniform2f(sccArrowU.translate, zm.x, zm.y);
        gl.uniform1f(sccArrowU.scale, zm.k);
        gl.uniform2f(sccArrowU.view, w, h);
        gl.uniform4f(sccArrowU.color, INTERNAL_RGBA[0], INTERNAL_RGBA[1], INTERNAL_RGBA[2], INTERNAL_RGBA[3]);
        gl.drawArraysInstanced(gl.TRIANGLES, 0, 3, sccCullCount);
      }
    }

    gl.bindVertexArray(null);
  }

  function dispose() {
    if (disposed) return;
    disposed = true;
    edgeData = null;
    outerBvh = null;
    outerVisible = null;
    outerCullData = null;
    sccEdgeData = null;
    sccEdgeBounds = null;
    sccFineBounds = null;
    sccCullData = null;
    sccStarts = null;
    sccOwner = null;
    sccMult = null;
    sccLabelPos = null;
    sccVisible = null;
    sccBvh = null;
    for (const b of [stripBuf, sccStripBuf, sccLineTessBuf, outerLineTessBuf,
      cullBuf, selOutBuf, selInBuf, sccCullBuf, lineBuf, nodeIdx]) gl.deleteBuffer(b);
    for (const v of [cullVao, selOutVao, selInVao, outerLineVao, sccCullVao,
      sccLineVao, sccArrowVao, solidRectVao, lineVao, nodeVao]) gl.deleteVertexArray(v);
    gl.deleteTexture(geomTex);
    gl.deleteTexture(fillTex);
    gl.deleteTexture(outerGeomTex);
    gl.deleteTexture(sccGeomTex);
    gl.deleteProgram(quadProg);
    gl.deleteProgram(lineProg);
    gl.deleteProgram(sccArrowProg);
    gl.deleteProgram(sccLineProg);
    gl.deleteProgram(sccQuadProg);
    gl.deleteProgram(solidRectProg);
    gl.deleteProgram(nodeProg);
    const lose = gl.getExtension("WEBGL_lose_context");
    if (lose) lose.loseContext();
    canvas.width = 1;
    canvas.height = 1;
  }

  return { upload, setCull, cullOuter, setSelection, draw, dispose, stats };
}

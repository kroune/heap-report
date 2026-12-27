"""Readers and consistency checks for the shapes wire artifacts.

SHP1 is a big-endian format produced by the Kotlin shapes tool.  This
module is deliberately independent of the job engine: corrupt input is reported
as :class:`ShapesArtifactError`, and no subprocess or dump-store state is needed
to inspect an artifact.
"""
from __future__ import annotations

import json
import os
import struct


_METADATA_MAGIC = b"SMD1"
_SCC_MAGIC = b"SCC3"
_FLAT_MAGIC = b"FQG1"
_KINDS = ("leaf", "node", "scc")
_SHAPE_ROW_SIZE = 70
_EDGE_ROW_SIZE = 16
_ROOT_ROW_SIZE = 12


class ShapesArtifactError(RuntimeError):
    """A malformed, truncated, or internally inconsistent shapes artifact."""


class _Reader:
    def __init__(self, path):
        self.path = path
        self.file = open(path, "rb")
        self.size = os.fstat(self.file.fileno()).st_size
        self.offset = 0

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.file.close()

    def read(self, size, what="data"):
        if size < 0 or size > self.size - self.offset:
            raise ShapesArtifactError(
                f"truncated {what} in {self.path} at byte {self.offset}")
        data = self.file.read(size)
        if len(data) != size:
            raise ShapesArtifactError(
                f"truncated {what} in {self.path} at byte {self.offset}")
        self.offset += size
        return data

    def unpack(self, fmt, what="value"):
        size = struct.calcsize(fmt)
        values = struct.unpack(fmt, self.read(size, what))
        return values if len(values) > 1 else values[0]

    def count(self, what, row_size):
        value = self.unpack(">i", f"{what} count")
        if value < 0 or (row_size and value > (self.size - self.offset) // row_size):
            raise ShapesArtifactError(f"invalid {what} count {value} in {self.path}")
        return value

    def skip(self, size, what="data"):
        self.read(size, what)


def parse_shp1(path):
    """Parse a SHP1 artifact into the JSON payload served by the engine.

    Parsing is streaming and validates every count, index, enum, and trailer
    boundary. Current artifacts require SCC3 complete member groups and FQG1
    flattened nodes/absolute edges with exact per-group aggregates. Older SCC
    sections are rejected so an outdated artifact cannot masquerade as flat-
    graph-capable data. ``reachableCount``
    is the real scope population: quotient SCCs conceal members from the
    visible shape counts, but their exact counter is stored in the SMD1
    relaxation metadata and must be added back here. Lambda-inlined objects
    are likewise included from lambdaInlining metadata; their displayed edges
    are derived paths rather than raw references.
    """
    with _Reader(path) as reader:
        if reader.read(4, "SHP1 magic") != b"SHP1":
            raise ShapesArtifactError(f"not a SHP1 artifact: {path}")

        labels = []
        for _ in range(reader.count("label", 4)):
            size = reader.unpack(">i", "label length")
            raw = reader.read(size, "label")
            try:
                labels.append(raw.decode("utf-8"))
            except UnicodeDecodeError as exc:
                raise ShapesArtifactError(f"invalid UTF-8 label in {path}") from exc

        shapes = []
        for shape_id in range(reader.count("shape", _SHAPE_ROW_SIZE)):
            hi, lo = reader.unpack(">qq", "shape digest")
            kind = reader.unpack(">b", "shape kind")
            if not 0 <= kind < len(_KINDS):
                raise ShapesArtifactError(f"invalid shape kind {kind} in {path}")
            label_idx = reader.unpack(">i", "shape label index")
            if not 0 <= label_idx < len(labels):
                raise ShapesArtifactError(
                    f"shape #{shape_id} has invalid label index {label_idx} in {path}")
            count, shallow_total, shallow_min, shallow_max, roots = reader.unpack(
                ">qqqqq", "shape aggregates")
            scc_size, internal_edges, edge_mode = reader.unpack(
                ">iib", "shape SCC metadata")
            if (count < 0 or roots < 0 or shallow_total < 0 or shallow_min < 0
                    or shallow_max < shallow_min or scc_size <= 0 or internal_edges < 0):
                raise ShapesArtifactError(f"invalid aggregates for shape #{shape_id} in {path}")
            if edge_mode not in (0, 1, 2):
                raise ShapesArtifactError(
                    f"invalid edge multiplicity mode {edge_mode} for shape #{shape_id} in {path}")
            shapes.append({
                "id": shape_id,
                "digest": ((hi & 0xFFFFFFFFFFFFFFFF).to_bytes(8, "big").hex()
                           + (lo & 0xFFFFFFFFFFFFFFFF).to_bytes(8, "big").hex()),
                "kind": _KINDS[kind],
                "label": labels[label_idx],
                "count": count,
                "shallowTotal": shallow_total,
                "shallowMin": shallow_min,
                "shallowMax": shallow_max,
                "roots": roots,
                "sccSize": scc_size,
                "internalEdges": internal_edges,
                "edgesPerMember": edge_mode == 1,
                "edgesTotal": edge_mode == 2,
            })

        edges = []
        for _ in range(reader.count("edge", _EDGE_ROW_SIZE)):
            source, target, mult = reader.unpack(">iiq", "edge")
            if not (0 <= source < len(shapes) and 0 <= target < len(shapes)) or mult < 0:
                raise ShapesArtifactError(
                    f"invalid edge {source} -> {target} ({mult}) in {path}")
            edges.append([source, target, mult])

        roots_histogram = []
        for _ in range(reader.count("roots histogram", _ROOT_ROW_SIZE)):
            shape_id, count = reader.unpack(">iq", "roots histogram row")
            if not 0 <= shape_id < len(shapes) or count < 0:
                raise ShapesArtifactError(f"invalid roots histogram row in {path}")
            roots_histogram.append([shape_id, count])
        roots_histogram.sort(key=lambda row: -row[1])

        marker = reader.read(4, "SHP1 SCC section magic")
        if marker != _SCC_MAGIC:
            raise ShapesArtifactError(
                f"unsupported SHP1 SCC section {marker!r} in {path}; "
                "re-analyze with the current pipeline")
        described = set()
        for _ in range(reader.count("SCC shape", 9)):
            shape_id, group_count, flags = reader.unpack(">iiB", "SCC shape header")
            if (not 0 <= shape_id < len(shapes) or shape_id in described
                    or shapes[shape_id]["kind"] != "scc"):
                raise ShapesArtifactError(f"invalid SCC shape id {shape_id} in {path}")
            if flags not in (0, 1):
                raise ShapesArtifactError(f"invalid SCC flags {flags} in {path}")
            described.add(shape_id)
            shape = shapes[shape_id]
            complete = bool(flags)
            if not 0 < group_count <= shape["sccSize"]:
                raise ShapesArtifactError(
                    f"invalid SCC group count {group_count} for shape #{shape_id} in {path}")
            members = []
            covered_members = 0
            internal_total = 0
            for _group_index in range(group_count):
                label_idx, member_count = reader.unpack(">ii", "SCC group header")
                if not 0 <= label_idx < len(labels):
                    raise ShapesArtifactError(
                        f"invalid SCC member label index {label_idx} in {path}")
                if member_count <= 0:
                    raise ShapesArtifactError(
                        f"invalid SCC group member count {member_count} in {path}")
                covered_members += member_count
                internal = []
                previous_target = -1
                for _ in range(reader.count("SCC internal connection", 8)):
                    target, mult = reader.unpack(">ii", "SCC internal connection")
                    if (not 0 <= target < group_count or target <= previous_target
                            or mult <= 0):
                        raise ShapesArtifactError(
                            f"invalid SCC internal connection {target} ({mult}) in {path}")
                    previous_target = target
                    internal.append([target, mult])
                    internal_total += member_count * mult
                members.append({"label": labels[label_idx], "count": member_count,
                                "internal": internal})
            if covered_members > shape["sccSize"]:
                raise ShapesArtifactError(
                    f"SCC shape #{shape_id} groups cover {covered_members} members, "
                    f"more than sccSize {shape['sccSize']} in {path}")
            if complete and covered_members != shape["sccSize"]:
                raise ShapesArtifactError(
                    f"SCC shape #{shape_id} marked complete but groups cover "
                    f"{covered_members} of {shape['sccSize']} members in {path}")
            if complete and internal_total != shape["internalEdges"]:
                raise ShapesArtifactError(
                    f"SCC shape #{shape_id} has {internal_total} expanded internal edges, "
                    f"expected {shape['internalEdges']} in {path}")
            shape["members"] = members
            shape["membersComplete"] = complete
        for shape in shapes:
            if shape["kind"] == "scc" and shape["id"] not in described:
                raise ShapesArtifactError(
                    f"SCC shape #{shape['id']} has no SCC3 member graph in {path}")

        if reader.read(4, "flattened graph magic") != _FLAT_MAGIC:
            raise ShapesArtifactError(f"missing FQG1 flattened graph in {path}")
        flattened_nodes = []
        expected_shape_id = 0
        expected_member_index = -1
        expected_flat_count = sum(
            len(shape.get("members", [])) if shape["kind"] == "scc" else 1 for shape in shapes)
        for _ in range(reader.count("flattened node", 48)):
            shape_id, member_index = reader.unpack(">ii", "flattened node address")
            count, shallow_total, shallow_min, shallow_max, roots = reader.unpack(
                ">qqqqq", "flattened node aggregates")
            if (expected_shape_id < len(shapes) and expected_member_index == -1
                    and shapes[expected_shape_id]["kind"] == "scc"):
                expected_member_index = 0
            if expected_shape_id >= len(shapes):
                raise ShapesArtifactError(f"too many flattened nodes in {path}")
            expected_shape = shapes[expected_shape_id]
            if expected_shape["kind"] == "scc" and "members" not in expected_shape:
                raise ShapesArtifactError(
                    f"SCC shape #{expected_shape_id} has no member graph in {path}")
            if shape_id != expected_shape_id or member_index != expected_member_index:
                raise ShapesArtifactError(f"non-canonical flattened node order in {path}")
            if (count < 0 or roots < 0 or shallow_total < 0 or shallow_min < 0
                    or shallow_max < shallow_min):
                raise ShapesArtifactError(f"invalid flattened node aggregates in {path}")
            flattened_nodes.append({
                "id": len(flattened_nodes), "shapeId": shape_id, "memberIndex": member_index,
                "count": count, "shallowTotal": shallow_total, "shallowMin": shallow_min,
                "shallowMax": shallow_max, "roots": roots,
            })
            if expected_shape["kind"] == "scc":
                expected_member_index += 1
                if expected_member_index == len(expected_shape["members"]):
                    expected_shape_id += 1
                    expected_member_index = -1
            else:
                expected_shape_id += 1
        if len(flattened_nodes) != expected_flat_count or expected_shape_id != len(shapes):
            raise ShapesArtifactError(f"truncated flattened node table in {path}")

        flattened_edges = []
        previous_edge = None
        for _ in range(reader.count("flattened edge", 16)):
            source, target, mult = reader.unpack(">iiq", "flattened edge")
            pair = (source, target)
            if (not 0 <= source < len(flattened_nodes)
                    or not 0 <= target < len(flattened_nodes) or mult <= 0):
                raise ShapesArtifactError(f"invalid flattened edge {pair} in {path}")
            if previous_edge is not None and pair <= previous_edge:
                raise ShapesArtifactError(f"non-canonical flattened edge order in {path}")
            previous_edge = pair
            flattened_edges.append([source, target, mult])

        marker = None
        if reader.offset < reader.size:
            marker = reader.read(4, "metadata magic")

        metadata = None
        if marker is not None:
            if marker != _METADATA_MAGIC:
                raise ShapesArtifactError(f"unknown SHP1 metadata in {path}")
            length = reader.unpack(">i", "metadata length")
            raw = reader.read(length, "metadata")
            if reader.offset != reader.size:
                raise ShapesArtifactError(f"trailing data after SHP1 metadata in {path}")
            try:
                metadata = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise ShapesArtifactError(f"invalid SHP1 metadata JSON in {path}") from exc
            if not isinstance(metadata, dict):
                raise ShapesArtifactError(f"SHP1 metadata must be an object in {path}")

    collapsed_count = sum(shape["count"] for shape in shapes)
    if sum(node["count"] for node in flattened_nodes) != collapsed_count:
        raise ShapesArtifactError(f"flattened object totals do not match shapes in {path}")
    if sum(node["shallowTotal"] for node in flattened_nodes) != sum(
            shape["shallowTotal"] for shape in shapes):
        raise ShapesArtifactError(f"flattened shallow totals do not match shapes in {path}")
    concealed_count = _concealed_objects(metadata)
    inlined_count = _inlining_counter(metadata, "inlinedObjects")
    return {
        "shapes": shapes,
        "edges": edges,
        "flattenedNodes": flattened_nodes,
        "flattenedEdges": flattened_edges,
        "rootsHistogram": roots_histogram,
        "reachableCount": collapsed_count + concealed_count + inlined_count,
        "analysis": metadata,
    }


def _relaxation_counter(relaxation, name):
    value = relaxation.get(name, 0)
    if not isinstance(value, int) or isinstance(value, bool) or value < 0:
        raise ShapesArtifactError(f"invalid {name} metadata")
    return value


def _inlining_counter(metadata, name):
    if not metadata:
        return 0
    inlining = metadata.get("lambdaInlining", {})
    if inlining is None:
        return 0
    if not isinstance(inlining, dict):
        raise ShapesArtifactError("SHP1 lambda-inlining metadata must be an object")
    value = inlining.get(name, 0)
    if not isinstance(value, int) or isinstance(value, bool) or value < 0:
        raise ShapesArtifactError(f"invalid lambda-inlining {name} metadata")
    return value


def _concealed_objects(metadata):
    if not metadata:
        return 0
    relaxation = metadata.get("relaxation", {})
    if relaxation is None:
        return 0
    if not isinstance(relaxation, dict):
        raise ShapesArtifactError("SHP1 relaxation metadata must be an object")
    return _relaxation_counter(relaxation, "setChildrenConcealedObjects")


def validate_projection(path, metadata):
    """Check emitted aggregates against independent extraction statistics.

    Source refs and projected refs are deliberately different quantities.
    Relaxed classes conceal edges/members intentionally; their exact analyzer
    counters are included rather than treating the visible graph as raw heap.
    """
    payload = parse_shp1(path)
    if "lambdaInlining" not in metadata and payload.get("analysis"):
        # Experimental standalone artifacts carry the transform's exact counters.
        metadata = dict(metadata)
        metadata["lambdaInlining"] = payload["analysis"].get("lambdaInlining", {})
    rows = payload["shapes"]
    relaxation = metadata.get("relaxation") or {}
    if not isinstance(relaxation, dict):
        raise ShapesArtifactError("SHP1 relaxation metadata must be an object")
    concealed_objects = _concealed_objects(metadata)
    collapsed_count = sum(row["count"] for row in rows)
    totals = {
        "objects": (collapsed_count + concealed_objects
                    + _inlining_counter(metadata, "inlinedObjects")),
        "roots": (sum(row[1] for row in payload["rootsHistogram"])
                  + _inlining_counter(metadata, "inlinedRoots")),
        "shallowTotal": (sum(row["shallowTotal"] for row in rows)
                         + _inlining_counter(metadata, "inlinedShallowTotal")),
    }
    accounted = sum(
        row["internalEdges"] * (row["count"] // row["sccSize"]) for row in rows)
    for source, _target, mult in payload["edges"]:
        row = rows[source]
        if row.get("edgesTotal"):
            accounted += mult
        else:
            instances = (row["count"] if row["edgesPerMember"]
                         else row["count"] // row["sccSize"])
            accounted += mult * instances
    flattened_accounted = sum(edge[2] for edge in payload["flattenedEdges"])
    if flattened_accounted != accounted:
        raise ShapesArtifactError(
            f"flattened edges: emitted {flattened_accounted} != shape-level {accounted}")
    concealed_edges = (_relaxation_counter(relaxation, "classOnlyHiddenEdges")
                       + _relaxation_counter(relaxation, "setChildrenHiddenEdges"))
    totals["projectedEdges"] = (accounted + concealed_edges
                                  + _inlining_counter(metadata, "inlinedReferences")
                                  - _inlining_counter(metadata, "derivedReferences"))
    for key, actual in totals.items():
        if actual != metadata.get(key):
            raise ShapesArtifactError(
                f"shapes {key}: emitted {actual} != extracted {metadata.get(key)}")

"""Job orchestration for exact structural shapes.

The Kotlin tool reads the HPROF file directly (no MAT indexes) and performs
extraction and collapse in one JVM.  This module owns the heap-wide pipeline
and atomic publication; binary formats live in ``shapes_artifact`` and JVM
lifecycle in ``shapes_java``.  The server always runs a prebuilt jar, never
Gradle.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
import re
import shutil
import struct
import tempfile

from .. import core
from .shapes_artifact import (
    parse_shp1,
    validate_projection as _validate_projection,
)
from .shapes_java import run_java


_HERE = os.path.dirname(os.path.abspath(__file__))
_REPO = os.path.dirname(os.path.dirname(_HERE))
_DEFAULT_JAR = os.path.join(
    _REPO, "experiments", "shapes", "build", "libs", "shapes-experiment-all.jar")
_DEFAULT_RELAX_FILE = os.path.join(_REPO, "experiments", "shapes", "relax.tsv")

# One JVM owns extraction, the off-heap graph, and analysis. The graph lives
# in file-backed mappings outside the Java heap, so a small heap suffices even
# for multi-hundred-million-object dumps.
SHAPES_XMX_ANALYZE = os.environ.get("SHAPES_XMX_ANALYZE", "2g")
SHAPES_RELAX_FILE = os.environ.get("SHAPES_RELAX_FILE", _DEFAULT_RELAX_FILE)
PIPELINE_VERSION = 12
_METADATA_MAGIC = b"SMD1"
WL_ALGORITHM = "wl-subtree-kernel-approx-exact-totals-v1"
WL_DEFAULTS = {
    "exactDepth": 1,
    "iterations": 2,
    "radius": 2,
    "threshold": 0.20,
    "maxCandidates": 32,
    "degreeWindow": 4,
    "maxNeighborhoodNodes": 64,
}


def shapes_jar():
    """Resolve the prebuilt tool, failing at request time with an action."""
    path = os.environ.get("SHAPES_JAR", _DEFAULT_JAR)
    if not os.path.isfile(path):
        raise core.ApiError(
            "bad_state",
            f"shapes tool jar not found: {path} — build it once with "
            "`cd experiments/shapes && ./gradlew fatJar` "
            "(or point SHAPES_JAR at a prebuilt shapes-experiment-all.jar)", 400)
    return path


def artifact_path(data_dir, cls=None, variant="exact"):
    """Stable artifact path; experimental quotients live beside the exact artifact."""
    if cls is None:
        if variant != "exact":
            if not re.fullmatch(r"[a-z0-9-]{1,80}", variant):
                raise core.ApiError("bad_request", f"invalid shapes variant: {variant!r}", 400)
            return os.path.join(data_dir, "shapes", "variants", f"{variant}.shp1")
        return os.path.join(data_dir, "shapes", "heap.shp1")
    base = re.sub(r"[^A-Za-z0-9_$.-]", "_", cls)[-80:] or "cls"
    suffix = hashlib.sha1(cls.encode()).hexdigest()[:8]
    return os.path.join(data_dir, "shapes", f"{base}-{suffix}.shp1")


def variant_index(data_dir):
    """Small generated index, not the graph payloads themselves."""
    path = os.path.join(data_dir, "shapes", "variants", "index.json")
    if not os.path.isfile(path):
        return []
    with open(path, encoding="utf-8") as index_file:
        payload = json.load(index_file)
    variants = payload.get("variants", [])
    if not isinstance(variants, list) or any(not isinstance(v, dict) for v in variants):
        raise RuntimeError("shapes variant index must contain a variants list of objects")
    variants = [dict(v) for v in variants]
    if payload.get("algorithm") == WL_ALGORITHM:
        parameters = payload.get("parameters", {})
        for variant in variants:
            if variant.get("semantics") == "wl-subtree-kernel-approximate":
                variant.setdefault("algorithm", WL_ALGORITHM)
                variant.setdefault("wl", parameters)
            elif variant.get("id", "").startswith("exact-d"):
                variant.setdefault("wlBaseline", True)
            if payload.get("inlineLambdas"):
                variant.setdefault("inlineLambdas", True)
    return [variant for variant in variants
            if variant.get("id") == "class" or variant.get("wlBaseline")
            or variant.get("semantics") == "wl-subtree-kernel-approximate"]


def normalize_local_mode(value):
    if value not in ("class", "wl-exact", "wl-approximate"):
        raise core.ApiError("bad_request", f"unknown local shapes mode: {value!r}", 400)
    return value


def local_mode_label(mode):
    return {"class": "Class", "wl-exact": "WL exact",
            "wl-approximate": "WL approximate"}[mode]


def normalize_wl_config(value):
    """Validate the browser-facing WL configuration and fill omitted defaults."""
    if value is None:
        value = {}
    if not isinstance(value, dict):
        raise core.ApiError("bad_request", "wl must be a JSON object", 400)
    unknown = sorted(set(value) - set(WL_DEFAULTS))
    if unknown:
        raise core.ApiError("bad_request", f"unknown WL parameters: {', '.join(unknown)}", 400)
    config = {}
    integer_bounds = {
        "exactDepth": (0, 8), "iterations": (0, 8), "radius": (0, 8),
        "maxCandidates": (1, 4096), "degreeWindow": (0, 1_000_000),
        "maxNeighborhoodNodes": (1, 4096),
    }
    for name, default in WL_DEFAULTS.items():
        raw = value.get(name, default)
        if name == "threshold":
            if isinstance(raw, bool) or not isinstance(raw, (int, float)):
                raise core.ApiError("bad_request", "WL threshold must be a number", 400)
            number = float(raw)
            if not math.isfinite(number) or not 0.0 <= number <= 1.0:
                raise core.ApiError("bad_request", "WL threshold must be finite and in 0..1", 400)
            config[name] = number
            continue
        if isinstance(raw, bool) or not isinstance(raw, int):
            raise core.ApiError("bad_request", f"WL {name} must be an integer", 400)
        lower, upper = integer_bounds[name]
        if not lower <= raw <= upper:
            raise core.ApiError(
                "bad_request", f"WL {name} must be in {lower}..{upper}", 400)
        config[name] = raw
    return config


def local_job_detail(mode, config):
    """Active-job identity; the generated variant id replaces it on completion."""
    if mode == "class":
        return "Class queued"
    if mode == "wl-exact":
        return f"WL exact queued e{config['exactDepth']}"
    return ("WL approximate queued "
            f"e{config['exactDepth']} i{config['iterations']} r{config['radius']} "
            f"t{config['threshold']:g} c{config['maxCandidates']} "
            f"g{config['degreeWindow']} n{config['maxNeighborhoodNodes']}")


def _run_java(job, jobs, abort, args, what, xmx=None):
    """Compatibility seam for job tests; implementation is in shapes_java."""
    return run_java(
        job, jobs, abort, args, what, jar=shapes_jar(), repo_root=_REPO,
        default_xmx=SHAPES_XMX_ANALYZE, xmx=xmx)


def _relax_file():
    """Resolve rules without silently ignoring an explicitly misspelled path."""
    configured = os.environ.get("SHAPES_RELAX_FILE")
    if configured and not os.path.isfile(configured):
        raise RuntimeError(f"SHAPES_RELAX_FILE does not exist: {configured}")
    if SHAPES_RELAX_FILE and os.path.isfile(SHAPES_RELAX_FILE):
        return SHAPES_RELAX_FILE
    return None


def _publication_metadata(stats, cls, extraction_mode):
    """Translate the tool's extraction stats into publication metadata.

    The validator cross-checks artifact aggregates against these totals, so
    they must come from the extractor's independent counters, never from the
    artifact itself. The raw stats ride along for diagnostics.
    """
    expected_scope = "whole-heap" if cls is None else cls
    if stats.get("scope") != expected_scope:
        raise RuntimeError("shapes extraction scope does not match the request")
    for key in ("objects", "shallowTotal", "edges", "roots"):
        value = stats.get(key)
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise RuntimeError(f"shapes extraction stats missing {key}")
    mode = {"type": "heap"} if cls is None else {
        "type": extraction_mode, "className": cls}
    return {
        "extractionMode": mode,
        "objects": stats["objects"],
        "roots": stats["roots"],
        "shallowTotal": stats["shallowTotal"],
        "projectedEdges": stats["edges"],
        # Raw non-null references seen in the dump; the UI shows this as
        # "source refs in heap" next to the projected count.
        "sourceEdges": stats.get("rawNonNullRefs", 0),
        "extraction": stats,
    }


def analyze(job, jobs, hprof, cls, dst, abort=None, extraction_mode="reachable"):
    """Run direct HPROF extract + collapse → validate → atomic publish.

    ``cls=None`` selects the complete live non-class heap
    (``extraction_mode='heap'``); a class name selects its reachable closure
    (CLI diagnostics only). All intermediates live in one unique temporary
    directory on the destination filesystem. Failure preserves the previous
    artifact; success replaces it only after every aggregate and metadata
    setting has been validated.
    """
    expected_mode = "heap" if cls is None else "reachable"
    if extraction_mode != expected_mode:
        raise core.ApiError(
            "bad_request", f"extraction mode must be {expected_mode}", 400)
    out_dir = os.path.dirname(dst)
    os.makedirs(out_dir, exist_ok=True)
    relax_file = _relax_file()
    with tempfile.TemporaryDirectory(prefix=".shapes-", dir=out_dir) as work:
        stats_path = os.path.join(work, "extract.json")
        relax_stats_path = os.path.join(work, "relax.json")
        tmp = os.path.join(work, "artifact.shp1")

        analyze_args = [
            "hprof-analyze", "--hprof", hprof, "--out", tmp,
            "--stats", stats_path, "--relax-stats", relax_stats_path,
        ]
        analyze_args += ["--whole-heap"] if cls is None else ["--class", cls]
        if relax_file:
            analyze_args += ["--relax", relax_file]
            jobs.log(job, f"  relax rules: {relax_file}")
        jobs.log(job, f"  extractionMode={extraction_mode}")
        jobs.log(job, f"  direct HPROF extract + analyze -> -Xmx{SHAPES_XMX_ANALYZE}")
        _run_java(job, jobs, abort, analyze_args, "analyze", xmx=SHAPES_XMX_ANALYZE)

        with open(stats_path, encoding="utf-8") as stats_file:
            stats = json.load(stats_file)
        with open(relax_stats_path, encoding="utf-8") as relax_file_handle:
            relax_stats = json.load(relax_file_handle)
        metadata = _publication_metadata(stats, cls, extraction_mode)
        if relax_file:
            with open(relax_file, "rb") as rules_file:
                relax_sha = hashlib.sha1(rules_file.read()).hexdigest()[:8]
            metadata["relaxation"] = {
                "file": os.path.basename(relax_file), "sha1": relax_sha,
                **relax_stats,
            }
        metadata.update(pipelineVersion=PIPELINE_VERSION)
        _validate_projection(tmp, metadata)

        encoded = json.dumps(metadata, separators=(",", ":")).encode("utf-8")
        if len(encoded) > 0x7FFFFFFF:
            raise RuntimeError("shapes metadata is too large")
        with open(tmp, "ab") as artifact:
            artifact.write(_METADATA_MAGIC + struct.pack(">i", len(encoded)) + encoded)
            artifact.flush()
            os.fsync(artifact.fileno())
        os.replace(tmp, dst)
        jobs.log(job, f"  shapes artifact: {dst} ({os.path.getsize(dst)} bytes)")


def analyze_local(job, jobs, hprof, data_dir, mode, config, abort=None):
    """Run, validate and atomically merge exactly one selected local variant."""
    mode = normalize_local_mode(mode)
    config = normalize_wl_config(config)
    shapes_dir = os.path.join(data_dir, "shapes")
    os.makedirs(shapes_dir, exist_ok=True)
    relax_file = _relax_file()
    with tempfile.TemporaryDirectory(prefix=".shapes-local-", dir=shapes_dir) as work:
        variants_tmp = os.path.join(work, "shapes", "variants")
        stats_path = os.path.join(work, "extract.json")
        args = [
            "hprof-analyze", "--hprof", hprof, "--whole-heap",
            "--stats", stats_path,
            "--local-variants", variants_tmp, "--local-mode", mode,
        ]
        if relax_file:
            args += ["--relax", relax_file]
            jobs.log(job, f"  relax rules: {relax_file}")
        if mode != "class":
            args += [
                "--local-approx-exact-depth", str(config["exactDepth"]),
                "--local-approx-iterations", str(config["iterations"]),
                "--local-approx-radius", str(config["radius"]),
                "--local-approx-threshold", str(config["threshold"]),
                "--local-approx-candidates", str(config["maxCandidates"]),
                "--local-approx-degree-window", str(config["degreeWindow"]),
                "--local-approx-neighborhood", str(config["maxNeighborhoodNodes"]),
            ]
        jobs.log(job, f"  {local_job_detail(mode, config).replace('queued', 'running')}")
        jobs.log(job, f"  direct HPROF extract + {local_mode_label(mode)} quotient")
        _run_java(job, jobs, abort, args, mode, xmx=SHAPES_XMX_ANALYZE)

        with open(stats_path, encoding="utf-8") as stats_file:
            stats = json.load(stats_file)
        metadata = _publication_metadata(stats, None, "heap")
        generated = variant_index(work)
        if len(generated) != 1:
            raise RuntimeError(f"{mode} analysis must emit exactly one variant")
        variant = generated[0]
        valid_kind = (
            mode == "class" and variant.get("id") == "class"
            or mode == "wl-exact" and variant.get("wlBaseline")
            or mode == "wl-approximate"
            and variant.get("semantics") == "wl-subtree-kernel-approximate"
        )
        if not valid_kind:
            raise RuntimeError(f"{mode} analysis emitted an incompatible variant")
        source = artifact_path(work, variant=variant["id"])
        _validate_projection(source, metadata)

        variants_dir = os.path.join(shapes_dir, "variants")
        os.makedirs(variants_dir, exist_ok=True)
        existing = variant_index(data_dir)
        target = artifact_path(data_dir, variant=variant["id"])
        _replace_file(source, target, variants_dir)
        jobs.log(job, f"  published {variant['id']}: "
                      f"{variant['shapes']} groups, {variant['edges']} exact-total edges")
        merged = [item for item in existing if item.get("id") != variant["id"]] + [variant]
        _write_json_atomic(os.path.join(variants_dir, "index.json"), {
            "algorithm": "mixed-shapes-variants-v1",
            "objects": stats["objects"],
            "references": stats["edges"],
            "variants": merged,
        }, variants_dir)
        return {"variant": variant["id"]}


def _replace_file(source, target, directory):
    temporary = tempfile.NamedTemporaryFile(
        prefix=".publish-", suffix=".shp1", dir=directory, delete=False)
    try:
        with open(source, "rb") as source_file, temporary as target_file:
            shutil.copyfileobj(source_file, target_file)
            target_file.flush()
            os.fsync(target_file.fileno())
        os.replace(temporary.name, target)
    finally:
        if os.path.exists(temporary.name):
            os.remove(temporary.name)


def _write_json_atomic(path, payload, directory):
    temporary = tempfile.NamedTemporaryFile(
        mode="w", encoding="utf-8", prefix=".index-", suffix=".json",
        dir=directory, delete=False)
    try:
        with temporary as index_file:
            json.dump(payload, index_file, separators=(",", ":"))
            index_file.flush()
            os.fsync(index_file.fileno())
        os.replace(temporary.name, path)
    finally:
        if os.path.exists(temporary.name):
            os.remove(temporary.name)

"""SHP1 artifact parsing (backend/mat/shapes.py). No dumps, no MAT — the
fixture is built by hand with struct, mirroring the SHP1 artifact writer."""
import os
import struct
import tempfile
import unittest

from unittest import mock

from backend.mat.shapes import (PIPELINE_VERSION, WL_ALGORITHM, WL_DEFAULTS,
                                artifact_path, parse_shp1, analyze, analyze_local,
                                normalize_wl_config, variant_index, _validate_projection)


def build_shp1(labels, shapes, edges, roots, scc_details=None, sections=True,
               flattened_edges=None):
    """Mirror the current SCC3/FQG1 writer with independently editable edges."""
    out = [b"SHP1"]
    out.append(struct.pack(">i", len(labels)))
    for l in labels:
        b = l.encode()
        out.append(struct.pack(">i", len(b)) + b)
    out.append(struct.pack(">i", len(shapes)))
    for s in shapes:
        out.append(struct.pack(">qqbi", s["hi"], s["lo"], s["kind"],
                               s["labelIdx"]))
        out.append(struct.pack(">qqqqq", s["count"], s["shallowTotal"],
                               s["shallowMin"], s["shallowMax"], s["roots"]))
        edge_mode = 2 if s.get("edgesTotal") else (1 if s["edgesPerMember"] else 0)
        out.append(struct.pack(">iib", s["sccSize"], s["internalEdges"], edge_mode))
    out.append(struct.pack(">i", len(edges)))
    for e in edges:
        out.append(struct.pack(">iiq", *e))
    out.append(struct.pack(">i", len(roots)))
    for r in roots:
        out.append(struct.pack(">iq", *r))
    if not sections:
        return b"".join(out)

    details_by_id = {detail[0]: detail[1] for detail in (scc_details or [])}
    out.append(b"SCC3")
    out.append(struct.pack(">i", len(scc_details or [])))
    for detail in scc_details or []:
        shape_id, members = detail[:2]
        complete = detail[2] if len(detail) > 2 else True
        out.append(struct.pack(">iiB", shape_id, len(members), 1 if complete else 0))
        for member in members:
            out.append(struct.pack(">iii", member["labelIdx"],
                                   member.get("count", 1), len(member["internal"])))
            for target, mult in member["internal"]:
                out.append(struct.pack(">ii", target, mult))

    flat_nodes, offsets = [], {}
    for shape_id, shape in enumerate(shapes):
        offsets[shape.get("id", shape_id)] = len(flat_nodes)
        if shape["kind"] == 2:
            members = details_by_id.get(shape.get("id", shape_id), [])
            instances = shape["count"] // shape["sccSize"]
            for member_index, member in enumerate(members):
                first = member_index == 0
                flat_nodes.append({
                    "shapeId": shape.get("id", shape_id), "memberIndex": member_index,
                    "count": member.get("count", 1) * instances,
                    "shallowTotal": shape["shallowTotal"] if first else 0,
                    "shallowMin": shape["shallowMin"] if first else 0,
                    "shallowMax": shape["shallowMax"] if first else 0,
                    "roots": shape["roots"] if first else 0,
                })
        else:
            flat_nodes.append({
                "shapeId": shape.get("id", shape_id), "memberIndex": -1,
                "count": shape["count"], "shallowTotal": shape["shallowTotal"],
                "shallowMin": shape["shallowMin"], "shallowMax": shape["shallowMax"],
                "roots": shape["roots"],
            })

    if flattened_edges is None:
        totals = {}
        def add_edge(source, target, mult):
            if mult:
                totals[source, target] = totals.get((source, target), 0) + mult
        for source, target, mult in edges:
            row = shapes[source]
            expanded = mult if row.get("edgesTotal") else mult * (
                row["count"] if row["edgesPerMember"] else row["count"] // row["sccSize"])
            add_edge(offsets[source], offsets[target], expanded)
        for shape_id, members in details_by_id.items():
            row = shapes[shape_id]
            instances = row["count"] // row["sccSize"]
            for source_member, member in enumerate(members):
                for target_member, mult in member["internal"]:
                    add_edge(offsets[shape_id] + source_member,
                             offsets[shape_id] + target_member,
                             mult * member.get("count", 1) * instances)
        flattened_edges = [[source, target, mult]
                           for (source, target), mult in sorted(totals.items())]

    out.append(b"FQG1")
    out.append(struct.pack(">i", len(flat_nodes)))
    for node in flat_nodes:
        out.append(struct.pack(">iiqqqqq", node["shapeId"], node["memberIndex"],
                               node["count"], node["shallowTotal"], node["shallowMin"],
                               node["shallowMax"], node["roots"]))
    out.append(struct.pack(">i", len(flattened_edges)))
    for edge in flattened_edges:
        out.append(struct.pack(">iiq", *edge))
    return b"".join(out)


class TestShp1(unittest.TestCase):
    def test_parse_roundtrip(self):
        fixture = build_shp1(
            ["synth.Module", "synth.Deps"],
            [{"hi": -1, "lo": 2, "kind": 1, "labelIdx": 0, "count": 30,
              "shallowTotal": 3600, "shallowMin": 120, "shallowMax": 120,
              "roots": 30, "sccSize": 1, "internalEdges": 0,
              "edgesPerMember": True},
             {"hi": 0, "lo": 0, "kind": 2, "labelIdx": 1, "count": 9,
              "shallowTotal": 700, "shallowMin": 100, "shallowMax": 100,
              "roots": 0, "sccSize": 3, "internalEdges": 4,
              "edgesPerMember": True}],
            [(0, 1, 2)],
            [(0, 30)],
            [(1, [
                {"labelIdx": 0, "internal": [[1, 2]]},
                {"labelIdx": 1, "count": 2, "internal": [[0, 1]]},
            ])],
        )
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            p = parse_shp1(path)
        finally:
            os.remove(path)
        self.assertEqual(len(p["shapes"]), 2)
        s0, s1 = p["shapes"]
        self.assertEqual(s0["id"], 0)
        self.assertEqual(s0["kind"], "node")
        self.assertEqual(s0["label"], "synth.Module")
        self.assertEqual(s0["digest"], "ffffffffffffffff" + "0000000000000002")
        self.assertEqual(s0["count"], 30)
        self.assertTrue(s0["edgesPerMember"])
        self.assertEqual(s1["kind"], "scc")
        self.assertEqual(s1["sccSize"], 3)
        self.assertEqual(s1["internalEdges"], 4)
        self.assertEqual(p["edges"], [[0, 1, 2]])
        self.assertEqual(p["rootsHistogram"], [[0, 30]])
        # aggregate() counts OBJECTS per shape for every kind: 30 + 9
        self.assertEqual(p["reachableCount"], 39)

    def test_absolute_total_edges_roundtrip_and_validate(self):
        row = {"hi": 0, "lo": 1, "kind": 1, "labelIdx": 0, "count": 2,
               "shallowTotal": 32, "shallowMin": 16, "shallowMax": 16,
               "roots": 0, "sccSize": 1, "internalEdges": 0,
               "edgesPerMember": False, "edgesTotal": True}
        fixture = build_shp1(["A"], [row], [(0, 0, 5)], [])
        metadata = {"objects": 2, "roots": 0, "shallowTotal": 32,
                    "projectedEdges": 5, "extractionMode": {"type": "heap"}}
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            payload = parse_shp1(path)
            self.assertTrue(payload["shapes"][0]["edgesTotal"])
            self.assertFalse(payload["shapes"][0]["edgesPerMember"])
            _validate_projection(path, metadata)
        finally:
            os.remove(path)

    def test_lambda_inlining_accounting(self):
        row = {"hi": 0, "lo": 1, "kind": 1, "labelIdx": 0, "count": 2,
               "shallowTotal": 32, "shallowMin": 16, "shallowMax": 16,
               "roots": 0, "sccSize": 1, "internalEdges": 0,
               "edgesPerMember": False, "edgesTotal": True}
        metadata = {
            "objects": 3, "roots": 1, "shallowTotal": 48, "projectedEdges": 6,
            "extractionMode": {"type": "heap"},
            "lambdaInlining": {"inlinedObjects": 1, "inlinedShallowTotal": 16,
                               "inlinedRoots": 1, "inlinedReferences": 3,
                               "derivedReferences": 2},
        }
        import json
        encoded = json.dumps(metadata).encode()
        fixture = (build_shp1(["A"], [row], [(0, 0, 5)], []) + b"SMD1"
                   + struct.pack(">i", len(encoded)) + encoded)
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            self.assertEqual(3, parse_shp1(path)["reachableCount"])
            _validate_projection(path, metadata)
        finally:
            os.remove(path)

    def test_parse_scc_member_graph(self):
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 4,
               "shallowTotal": 40, "shallowMin": 5, "shallowMax": 5,
               "roots": 2, "sccSize": 2, "internalEdges": 3,
               "edgesPerMember": False}
        details = [(0, [
            {"labelIdx": 1, "internal": [[1, 2]]},
            {"labelIdx": 2, "internal": [[0, 1]]},
        ])]
        fixture = build_shp1(["scc[A,B]", "A", "B"], [row], [], [(0, 2)], details)
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            shape = parse_shp1(path)["shapes"][0]
        finally:
            os.remove(path)
        self.assertEqual(shape["members"], [
            {"label": "A", "count": 1, "internal": [[1, 2]]},
            {"label": "B", "count": 1, "internal": [[0, 1]]},
        ])
        self.assertTrue(shape["membersComplete"])

    def test_parse_scc_quotient_groups(self):
        # One ×3 group: 3 members, each with one edge back into the group.
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 6,
               "shallowTotal": 60, "shallowMin": 5, "shallowMax": 5,
               "roots": 0, "sccSize": 3, "internalEdges": 3,
               "edgesPerMember": False}
        details = [(0, [{"labelIdx": 1, "count": 3, "internal": [[0, 1]]}])]
        fixture = build_shp1(["scc[N\u00d73]", "N"], [row], [], [], details)
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            shape = parse_shp1(path)["shapes"][0]
        finally:
            os.remove(path)
        self.assertEqual(shape["members"],
                         [{"label": "N", "count": 3, "internal": [[0, 1]]}])
        self.assertTrue(shape["membersComplete"])

    def test_rejects_quotient_cover_mismatch(self):
        # complete=1 but groups cover 2 of 3 members / expanded edges mismatch.
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 3,
               "shallowTotal": 30, "shallowMin": 5, "shallowMax": 5,
               "roots": 0, "sccSize": 3, "internalEdges": 3,
               "edgesPerMember": False}
        under_cover = [(0, [{"labelIdx": 1, "count": 2, "internal": [[0, 1]]}])]
        over_cover = [(0, [{"labelIdx": 1, "count": 4, "internal": [[0, 1]]}])]
        bad_expansion = [(0, [{"labelIdx": 1, "count": 3, "internal": [[0, 2]]}])]
        for details in (under_cover, over_cover, bad_expansion):
            fixture = build_shp1(["scc[N\u00d73]", "N"], [row], [], [], details)
            with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
                f.write(fixture)
                path = f.name
            try:
                with self.assertRaisesRegex(RuntimeError, "SCC"):
                    parse_shp1(path)
            finally:
                os.remove(path)

    def test_legacy_scc_sections_are_rejected(self):
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 2,
               "shallowTotal": 10, "shallowMin": 5, "shallowMax": 5,
               "roots": 0, "sccSize": 2, "internalEdges": 2,
               "edgesPerMember": False}
        prefix = build_shp1(["scc[A,B]", "A", "B"], [row], [], [], sections=False)
        for magic in (b"SCC1", b"SCC2"):
            with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
                f.write(prefix + magic)
                path = f.name
            try:
                with self.assertRaisesRegex(RuntimeError, "re-analyze"):
                    parse_shp1(path)
            finally:
                os.remove(path)

    def test_rejects_invalid_scc_member_graph(self):
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 2,
               "shallowTotal": 10, "shallowMin": 5, "shallowMax": 5,
               "roots": 0, "sccSize": 2, "internalEdges": 2,
               "edgesPerMember": False}
        bad_target = [(0, [{"labelIdx": 1, "internal": [[2, 1]]},
                           {"labelIdx": 2, "internal": [[0, 1]]}])]
        bad_total = [(0, [{"labelIdx": 1, "internal": []},
                          {"labelIdx": 2, "internal": [[0, 1]]}])]
        duplicate = [(0, [{"labelIdx": 1, "internal": [[1, 1], [1, 1]]},
                          {"labelIdx": 2, "internal": []}])]
        for details in (bad_target, bad_total, duplicate):
            fixture = build_shp1(["scc[A,B]", "A", "B"], [row], [], [], details)
            with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
                f.write(fixture)
                path = f.name
            try:
                with self.assertRaisesRegex(RuntimeError, "SCC"):
                    parse_shp1(path)
            finally:
                os.remove(path)

    def test_incomplete_scc_graph_is_explicit_not_count_inferred(self):
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 2,
               "shallowTotal": 10, "shallowMin": 5, "shallowMax": 5,
               "roots": 0, "sccSize": 2, "internalEdges": 2,
               "edgesPerMember": False}
        details = [(0, [{"labelIdx": 1, "internal": []},
                          {"labelIdx": 2, "internal": []}], False)]
        fixture = build_shp1(["scc[A,B]", "A", "B"], [row], [], [], details)
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            shape = parse_shp1(path)["shapes"][0]
        finally:
            os.remove(path)
        self.assertEqual(len(shape["members"]), 2)
        self.assertFalse(shape["membersComplete"])

    def test_empty_scc_section_can_be_followed_by_metadata(self):
        import json
        row = {"hi": 0, "lo": 1, "kind": 0, "labelIdx": 0, "count": 1,
               "shallowTotal": 5, "shallowMin": 5, "shallowMax": 5,
               "roots": 1, "sccSize": 1, "internalEdges": 0,
               "edgesPerMember": False}
        encoded = json.dumps({"objects": 1}).encode()
        fixture = build_shp1(["C"], [row], [], [(0, 1)], []) + b"SMD1" + \
            struct.pack(">i", len(encoded)) + encoded
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            payload = parse_shp1(path)
        finally:
            os.remove(path)
        self.assertNotIn("members", payload["shapes"][0])
        self.assertEqual(payload["analysis"], {"objects": 1})

    def test_rejects_wrong_extraction_mode(self):
        from backend.core import ApiError
        with self.assertRaises(ApiError):
            analyze(None, mock.Mock(), "heap.hprof", None, "dst", extraction_mode="retained")
        with self.assertRaises(ApiError):
            analyze(None, mock.Mock(), "heap.hprof", "C", "dst", extraction_mode="heap")

    def test_publish_projected_pipeline(self):
        import json
        row = {"hi": 0, "lo": 1, "kind": 0, "labelIdx": 0, "count": 2,
               "shallowTotal": 32, "shallowMin": 16, "shallowMax": 16,
               "roots": 2, "sccSize": 1, "internalEdges": 0, "edgesPerMember": False}
        stats = dict(scope="C", objects=2, roots=2, shallowTotal=32, edges=0,
                     nodes=2, rawNonNullRefs=1)
        calls = []
        def run(job, jobs, abort, args, what, xmx=None):
            calls.append((args, what, xmx))
            target = args[args.index("--out") + 1]
            with open(args[args.index("--stats") + 1], "w") as f:
                json.dump(stats, f)
            with open(target, "wb") as f:
                f.write(build_shp1(["C"], [row], [], [(0, 2)], []))
            with open(args[args.index("--relax-stats") + 1], "w") as f:
                json.dump({"classOnlyHiddenEdges": 0,
                           "setChildrenHiddenEdges": 0,
                           "setChildrenConcealedObjects": 0}, f)
        with tempfile.TemporaryDirectory() as d:
            dst = artifact_path(d, "C")
            with mock.patch("backend.mat.shapes._run_java", side_effect=run):
                analyze(None, mock.Mock(), "heap.hprof", "C", dst)
            p = parse_shp1(dst)
            self.assertEqual(p["analysis"]["extractionMode"],
                             {"type": "reachable", "className": "C"})
            self.assertEqual(p["analysis"]["extraction"]["rawNonNullRefs"], 1)
            self.assertEqual(p["analysis"]["pipelineVersion"], PIPELINE_VERSION)
            self.assertEqual(len(calls), 1)
            self.assertEqual(calls[0][0][0], "hprof-analyze")
            self.assertIn("--class", calls[0][0])
            self.assertEqual(calls[0][1], "analyze")
            self.assertEqual(os.listdir(os.path.dirname(dst)), [os.path.basename(dst)])
            bad = dict(p["analysis"], objects=3)
            with self.assertRaisesRegex(RuntimeError, "objects"):
                _validate_projection(dst, bad)

    def test_publish_heap_wide_pipeline(self):
        import json
        row = {"hi": 0, "lo": 1, "kind": 0, "labelIdx": 0, "count": 2,
               "shallowTotal": 32, "shallowMin": 16, "shallowMax": 16,
               "roots": 0, "sccSize": 1, "internalEdges": 0, "edgesPerMember": False}
        stats = dict(scope="whole-heap", objects=2, roots=0, shallowTotal=32,
                     edges=0)
        calls = []

        def run(job, jobs, abort, args, what, xmx=None):
            calls.append(args)
            target = args[args.index("--out") + 1]
            with open(args[args.index("--stats") + 1], "w") as f:
                json.dump(stats, f)
            with open(target, "wb") as f:
                f.write(build_shp1(["C"], [row], [], [], []))
            with open(args[args.index("--relax-stats") + 1], "w") as f:
                json.dump({}, f)

        with tempfile.TemporaryDirectory() as d:
            dst = artifact_path(d)
            with mock.patch("backend.mat.shapes._run_java", side_effect=run):
                analyze(None, mock.Mock(), "heap.hprof", None, dst, extraction_mode="heap")
            self.assertEqual(parse_shp1(dst)["analysis"]["extractionMode"]["type"], "heap")
            for args in calls:
                self.assertIn("--whole-heap", args)
                self.assertNotIn("--class", args)
                self.assertEqual(args[0], "hprof-analyze")

    def test_reachable_count_includes_quotient_concealed_objects(self):
        import json
        row = {"hi": 0, "lo": 1, "kind": 2, "labelIdx": 0, "count": 3,
               "shallowTotal": 30, "shallowMin": 5, "shallowMax": 5,
               "roots": 0, "sccSize": 3, "internalEdges": 2,
               "edgesPerMember": False}
        metadata = {"objects": 8, "relaxation": {"setChildrenConcealedObjects": 5}}
        encoded = json.dumps(metadata).encode()
        details = [(0, [{"labelIdx": 0, "count": 3, "internal": []}], False)]
        fixture = build_shp1(["scc[C]"], [row], [], [], details) + b"SMD1" + \
            struct.pack(">i", len(encoded)) + encoded
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(fixture)
            path = f.name
        try:
            self.assertEqual(parse_shp1(path)["reachableCount"], 8)
        finally:
            os.remove(path)

    def test_rejects_truncated_shp1_and_invalid_edge(self):
        row = {"hi": 0, "lo": 1, "kind": 0, "labelIdx": 0, "count": 1,
               "shallowTotal": 1, "shallowMin": 1, "shallowMax": 1,
               "roots": 0, "sccSize": 1, "internalEdges": 0,
               "edgesPerMember": False}
        valid = build_shp1(["C"], [row], [], [])
        invalid_edge = build_shp1(["C"], [row], [(0, 1, 1)], [], flattened_edges=[])
        for fixture in (valid[:-1], invalid_edge, valid + b"junk"):
            with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
                f.write(fixture)
                path = f.name
            try:
                with self.assertRaises(RuntimeError):
                    parse_shp1(path)
            finally:
                os.remove(path)

    def test_failed_analysis_preserves_artifact_and_cleans_workspace(self):
        with tempfile.TemporaryDirectory() as d:
            dst = artifact_path(d, "C")
            os.makedirs(os.path.dirname(dst))
            with open(dst, "wb") as f:
                f.write(b"previous artifact")
            with mock.patch("backend.mat.shapes._run_java",
                            side_effect=RuntimeError("extract failed")):
                with self.assertRaisesRegex(RuntimeError, "extract failed"):
                    analyze(None, mock.Mock(), "heap.hprof", "C", dst)
            with open(dst, "rb") as f:
                self.assertEqual(f.read(), b"previous artifact")
            self.assertEqual(os.listdir(os.path.dirname(dst)), [os.path.basename(dst)])

    def test_heap_wide_analysis_job(self):
        from backend.mat.engine import MatQueryEngine
        from backend import core
        engine = object.__new__(MatQueryEngine)
        engine._prepare_shapes = mock.Mock(return_value="heap.hprof")
        engine._jobs = mock.Mock()
        engine._jobs.submit.side_effect = lambda *args: args
        with mock.patch("backend.mat.shapes.shapes_jar", return_value="shapes.jar"):
            submitted = engine.analyze_shapes("dump")
        self.assertEqual(core.JobKind.SHAPES, submitted[0])
        self.assertEqual("whole heap", submitted[2])
        engine._prepare_shapes.assert_called_with("dump")

    def test_wl_analysis_job_publishes_result_variant_in_detail(self):
        from backend.mat.engine import MatQueryEngine
        from backend import core
        engine = object.__new__(MatQueryEngine)
        engine._prepare_shapes = mock.Mock(return_value="heap.hprof")
        engine._jobs = mock.Mock()
        engine._jobs.submit.side_effect = lambda *args: args
        engine._store = mock.Mock()
        engine._store.dir_of.return_value = "/dump"
        engine.invalidate = mock.Mock()
        with mock.patch("backend.mat.shapes.shapes_jar", return_value="shapes.jar"):
            submitted = engine.analyze_shapes("dump", wl={"threshold": 0.35})
        self.assertEqual(core.JobKind.SHAPES, submitted[0])
        self.assertIn("WL approximate queued", submitted[2])
        job = core.Job(1, core.JobKind.SHAPES, "dump", submitted[2])
        with mock.patch("backend.mat.shapes.analyze_local",
                        return_value={"variant": "approx-wl-test"}) as run:
            submitted[3](job)
        self.assertEqual("WL approximate approx-wl-test", job.detail)
        self.assertEqual("wl-approximate", run.call_args.args[4])
        self.assertEqual({"threshold": 0.35, **{k: v for k, v in WL_DEFAULTS.items()
                                               if k != "threshold"}}, run.call_args.args[5])
        engine.invalidate.assert_called_once_with("dump")

    def test_wl_config_validation(self):
        from backend.core import ApiError
        self.assertEqual(WL_DEFAULTS, normalize_wl_config({}))
        self.assertEqual(0.35, normalize_wl_config({"threshold": 0.35})["threshold"])
        for invalid in ({"unknown": 1}, {"threshold": True}, {"threshold": 2},
                        {"maxCandidates": 0}, {"radius": 1.5}):
            with self.assertRaises(ApiError):
                normalize_wl_config(invalid)

    def test_publish_selected_wl_approximate_and_preserve_existing_variants(self):
        import json
        row = {"hi": 0, "lo": 1, "kind": 1, "labelIdx": 0, "count": 2,
               "shallowTotal": 32, "shallowMin": 16, "shallowMax": 16,
               "roots": 0, "sccSize": 1, "internalEdges": 0,
               "edgesPerMember": False, "edgesTotal": True}
        stats = dict(scope="whole-heap", objects=2, roots=0, shallowTotal=32, edges=0)
        approximate_id = "approx-e1-wl2-r2-t0p2-n64-c32-g4"
        calls = []

        def run(job, jobs, abort, args, what, xmx=None):
            calls.append(args)
            output = args[args.index("--local-variants") + 1]
            os.makedirs(output)
            with open(args[args.index("--stats") + 1], "w") as stats_file:
                json.dump(stats, stats_file)
            generated = [
                {"id": approximate_id, "semantics": "wl-subtree-kernel-approximate",
                 "down": 1, "up": 0, "shapes": 1, "edges": 0},
            ]
            for variant in generated:
                with open(os.path.join(output, variant["id"] + ".shp1"), "wb") as artifact:
                    artifact.write(build_shp1(["C"], [row], [], [], []))
            with open(os.path.join(output, "index.json"), "w") as index_file:
                json.dump({"algorithm": WL_ALGORITHM, "parameters": WL_DEFAULTS,
                           "variants": generated}, index_file)

        with tempfile.TemporaryDirectory() as data:
            variants = os.path.join(data, "shapes", "variants")
            os.makedirs(variants)
            with open(os.path.join(variants, "index.json"), "w") as index_file:
                json.dump({"variants": [{"id": "class", "semantics": "multiset"}]}, index_file)
            with mock.patch("backend.mat.shapes._run_java", side_effect=run):
                published = analyze_local(
                    None, mock.Mock(), "heap.hprof", data, "wl-approximate", {})
            self.assertEqual(approximate_id, published["variant"])
            indexed = variant_index(data)
            self.assertEqual({"class", approximate_id},
                             {variant["id"] for variant in indexed})
            approximate = next(v for v in indexed if v["id"] == approximate_id)
            self.assertEqual(WL_DEFAULTS, approximate["wl"])
            self.assertEqual(WL_ALGORITHM, approximate["algorithm"])
            self.assertTrue(os.path.isfile(artifact_path(data, variant=approximate_id)))
            args = calls[0]
            self.assertEqual("wl-approximate", args[args.index("--local-mode") + 1])
            self.assertNotIn("--local-approx", args)
            self.assertIn("--relax", args)
            self.assertTrue(os.path.isfile(args[args.index("--relax") + 1]))
            self.assertEqual("64", args[args.index("--local-approx-neighborhood") + 1])

    def test_class_and_wl_exact_publish_only_the_selected_variant(self):
        import json
        row = {"hi": 0, "lo": 1, "kind": 1, "labelIdx": 0, "count": 2,
               "shallowTotal": 32, "shallowMin": 16, "shallowMax": 16,
               "roots": 0, "sccSize": 1, "internalEdges": 0,
               "edgesPerMember": False, "edgesTotal": True}
        stats = dict(scope="whole-heap", objects=2, roots=0, shallowTotal=32, edges=0)
        for mode, variant_id in (("class", "class"), ("wl-exact", "exact-d1")):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as data:
                calls = []

                def run(job, jobs, abort, args, what, xmx=None):
                    calls.append(args)
                    output = args[args.index("--local-variants") + 1]
                    os.makedirs(output)
                    with open(args[args.index("--stats") + 1], "w") as stats_file:
                        json.dump(stats, stats_file)
                    variant = {"id": variant_id, "semantics": "multiset",
                               "down": 0 if mode == "class" else 1,
                               "up": 0, "shapes": 1, "edges": 0}
                    if mode == "wl-exact":
                        variant["wlBaseline"] = True
                    with open(os.path.join(output, variant_id + ".shp1"), "wb") as artifact:
                        artifact.write(build_shp1(["C"], [row], [], [], []))
                    index = {"variants": [variant]}
                    if mode == "wl-exact":
                        index.update(algorithm=WL_ALGORITHM, parameters=WL_DEFAULTS)
                    with open(os.path.join(output, "index.json"), "w") as index_file:
                        json.dump(index, index_file)

                with mock.patch("backend.mat.shapes._run_java", side_effect=run):
                    published = analyze_local(
                        None, mock.Mock(), "heap.hprof", data, mode, {})
                self.assertEqual({"variant": variant_id}, published)
                self.assertEqual([variant_id], [v["id"] for v in variant_index(data)])
                args = calls[0]
                self.assertEqual(mode, args[args.index("--local-mode") + 1])
                self.assertEqual(1, len(calls))

    def test_rejects_non_shp1(self):
        with tempfile.NamedTemporaryFile(suffix=".shp1", delete=False) as f:
            f.write(b"NOPE" + b"\x00" * 32)
            path = f.name
        try:
            with self.assertRaises(RuntimeError):
                parse_shp1(path)
        finally:
            os.remove(path)

    def test_variant_index_and_paths(self):
        with tempfile.TemporaryDirectory() as data:
            variants = os.path.join(data, "shapes", "variants")
            os.makedirs(variants)
            expected = [{"id": "class", "shapes": 10, "edges": 20}]
            with open(os.path.join(variants, "index.json"), "w") as index_file:
                import json
                json.dump({"variants": expected}, index_file)
            self.assertEqual(expected, variant_index(data))
            self.assertEqual(os.path.join(variants, "class.shp1"),
                             artifact_path(data, variant="class"))
            self.assertEqual(os.path.join(data, "shapes", "heap.shp1"),
                             artifact_path(data))

    def test_missing_selected_variant_still_exposes_existing_modes(self):
        import json
        from backend.mat.engine import MatQueryEngine
        with tempfile.TemporaryDirectory() as data:
            variants = os.path.join(data, "shapes", "variants")
            os.makedirs(variants)
            with open(os.path.join(variants, "index.json"), "w") as index_file:
                json.dump({"variants": [{"id": "class", "semantics": "multiset"}]}, index_file)
            engine = object.__new__(MatQueryEngine)
            engine._data_shapes = mock.Mock(return_value=data)
            payload = engine.shapes("dump", variant="exact")
            self.assertEqual([], payload["shapes"])
            self.assertEqual("exact", payload["variant"])
            self.assertEqual(["class"], [item["id"] for item in payload["variants"]])

    def test_artifact_path_deterministic(self):
        a = artifact_path("/data", "org.gradle.util.Path")
        b = artifact_path("/data", "org.gradle.util.Path")
        c = artifact_path("/data", "java.lang.String")
        self.assertEqual(a, b)
        self.assertNotEqual(a, c)
        self.assertTrue(a.startswith(os.path.join("/data", "shapes")))
        self.assertTrue(a.endswith(".shp1"))
        self.assertEqual(artifact_path("/data"),
                         os.path.join("/data", "shapes", "heap.shp1"))


if __name__ == "__main__":
    unittest.main()

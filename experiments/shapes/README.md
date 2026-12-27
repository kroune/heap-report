# shapes — exact structural collapse

Implementation of `backend/mat/SHAPES.md`, in Kotlin. The analyzer operates on
a compact graph behind the `AnalysisGraph` interface; real dumps are read by
`hprof-analyze`, a standalone parallel HPROF reader. On the
15.6 GB / 260.8M-object `run-jfr-38` dump, a fresh JVM completed in
**310.7 s end-to-end with four processors at Xmx 2g**, with byte-identical
output to the original implementation (measurement details below).

Spec section references below are to SHAPES.md.

## What is implemented

- **Definitions** — object graph of live non-class objects + outbound
  references. The backend's heap-wide mode selects every live non-class object
  and intentionally has no class-root counts; `--class X` selects the
  reachable closure of a class's instances for diagnostics.
- **Equality rules** — leaf / acyclic / SCC keys exactly as specified.
  Multi-edges preserved (`Object[]{x,x}` ≠ `Object[]{x,y}` when x,y differ
  structurally). SCC: color refinement over `(class, internal-neighbor
  colors, child-shape colors)` and merge on the WL-fixpoint signature.
  Self-loops take the same SCC path. Large components intern lazily by an
  isomorphism-invariant signature (below). **shallow is NOT part of the key**.
- **Hashing discipline** — cons-map key is the full structural tuple
  (`LeafLk`/`NodeLk`/`SccLk`), equality is exact via interned child shape
  identity, never via the digest. Separate 128-bit cross-dump digest over a
  canonical binary encoding (class by name, children as sorted 128-bit
  digests) — XXH3-128 with a fixed zero seed, streamed through hash4j's
  `HashStream128` (little-endian primitives, length-delimited UTF-8), verified
  against `xxhsum`.
- **Pipeline** — reach → iterative Tarjan (components come out in reverse
  topo order, so bottom-up cons = plain component-id order) → cons →
  aggregates. Shape ids assigned post-merge by digest sort → deterministic.
- **Aggregates** — `instanceCount`, `shallowTotal/Min/Max`, `rootCount`,
  complete edge table `(shapeId, childShapeId, multiplicity)`. Edge
  multiplicity is **per member** of the source shape (expanded totals =
  mult × instanceCount). Non-uniform merged SCCs emit per-collapsed-instance
  totals instead (`edgesPerMember = false`).
- **Phase 5 emit** — binary artifact (`SHP1` with `SCC3` and `FQG1`; layout
  documented in `artifact/Shp1ArtifactWriter.kt`). SCC3 preserves every SCC
  member group and internal connection without a size cap. FQG1 exports
  ordinary flattened nodes with exact aggregates and absolute edges between
  source/target member groups for cyclic layouts.
- **Correctness invariants** — `ShapeInvariantVerifier` implements smoke
  tests 1–4; `ShapeEdgeAccountingVerifier` (`--verify-edges`) re-derives
  every reference against the artifact; determinism is covered by tests.

## Deferred / current limitations

- Per-object retained-size annotation (`retainedTotal` column).
- Per-class drill-down from the heap-wide artifact requires a persisted
  object→shape mapping; the current UI serves the aggregate graph only.
- Tarjan and the overall collapse loop are single-threaded. Extraction,
  liveness, independent WL collision computations, and large scanned-SCC
  summaries are parallel.

## Layout

The program is one driver per command (`Drivers.kt`), reading top to bottom.
Extraction is a pipeline — the dump changes representation at every stage —
and analysis is a dataflow over one graph, where every stage takes the graph
plus the facts it needs and returns one new fact:

```kotlin
val references = indexHprof(path, log).use { dump -> dump.extractReferences(projection, log) }
references.select(selection, log).use { graph ->
    val components  = graph.findComponents(log)
    val relaxations = graph.relax(components, shapeRules, log)
    val shapes      = graph.collapse(components, relaxations, log)
    val result      = graph.aggregate(components, shapes, log)
    // sinks: artifact, stats, verifiers, console
}
```

Each stage is an extension function on its primary input that builds a stage
class and invokes it; a value gets a name and a type only when more than one
later consumer needs it, and types are named for what they contain.

- `Drivers.kt`, `Configs.kt`, `Log.kt` — the drivers, their resolved
  configurations, and the Kotlin Logging `phase` timer.
- `graph/` — `AnalysisGraph` (the analysis input contract: every node is in
  scope, `roots` are the analysis roots), `ObjectGraph` (compact in-memory
  implementation for tests and demos, with `select(roots)` for the reachable
  closure; `graph/storage/` hides its CSR references and packed values).
- `hprof/` — the extraction pipeline: `indexHprof` → `HprofDump` (classes,
  dense ids, roots), `extractReferences` → `ObjectReferences` (projected
  CSR over every object, dead included), `select` → `HeapGraph` (live,
  in-scope, leaves folded). `ReferenceExtractor` owns the parallel record
  walk, chain expansion and scatter; `ObjectSelector` owns liveness, scope,
  folding and compaction. See "HPROF pipeline" below.
- `analysis/` — the four analysis stages (`AnalysisStages.kt`) and the public
  result. `analysis/internal/` holds the stage classes and their facts:
  `ComponentFinder` → `StronglyConnectedComponents`, `RelaxationResolver` →
  `ObjectRelaxations`, `ShapeCollapser` → `CanonicalShapes` (with the
  acyclic interner, WL refinement and the cyclic collapser behind it),
  `ShapeAggregator` → `ShapeAnalysisResult`.
- `relaxation/` — typed structural/field rules, TSV parser and exact counters.
- `artifact/` — SHP1/SCC3/FQG1 writer.
- `verification/` — invariant and full edge-accounting verifiers; both take
  the facts they audit as plain arguments.
- `report/` — sinks: console summary, JSON reports, extraction stats, edge
  histogram.
- `cli/` — Clikt commands that parse flags into configs and call a driver.
  `SccClassMatrixReport.kt` (SCC investigation probes) remains parked in a
  block comment; cached components are now available for a future driver.
- `cache/` — content fingerprints, checksummed atomic cache files and the
  analysis-result codec. `hprof/HeapGraphCache.kt` and
  `analysis/internal/ComponentCache.kt` persist the other cache boundaries.
- `synthetic/` — synthetic graphs used by tests.

## Run

```bash
./gradlew build                                          # compile + all tests
./gradlew run --args="--help"                            # commands and typed options
./gradlew fatJar   # build/libs/shapes-experiment-all.jar — what the heap-report
                   # backend runs (SHAPES_JAR)

# whole heap straight from HPROF:
java -Xmx1500m -jar build/libs/shapes-experiment-all.jar hprof-analyze \
  --hprof dump.hprof --whole-heap --relax relax.tsv --out heap.shp1 --stats s.json

# Isolated JMH kernels, using JDK 21 and four active processors in each fork:
SHAPES_BENCHMARK_HPROF=small.hprof ./gradlew jmh \
  -PjmhArgs='HprofReadBenchmark -wi 1 -i 3 -f 1'
./gradlew jmh -PjmhArgs='ShapeCollapseBenchmark -wi 2 -i 5 -f 1'
```

`jmh` defaults to both benchmark families. `-PbenchmarkHprof=...` is an
alternative to the environment variable. Reader kernels compare the production
buffered reader with positional-channel buffered, direct file, and direct
mapped-window reads; SCC kernels compare ordered and relabeled duplicate
components. The positional-channel reader is benchmark-only: a short local run
favored the production buffered reader (102.860 versus 195.015 ms/op), while a
direct mapped-window experiment regressed full-dump indexing and was reverted.
These short warm-kernel numbers are directional, not stable speedup estimates.
JMH measures only its selected operation; the fresh-JVM artifact comparison is
the end-to-end acceptance test. JMH dependencies are test-only and are not
included in the fat JAR.

Headline result on the synthetic 3000-module heap: 18001 objects collapse
to 6 shapes, roots histogram is a single row `(synth.Module, 3000)` —
exactly the spec's target.

## Class and WL quotients

`--local-variants DIR --local-mode MODE` skips exact-recursive collapse and
writes exactly one selected variant: `class`, `wl-exact` or `wl-approximate`.
It uses an unfolded graph and exact **absolute edge totals** (SHP1 edge mode
2), so merging identities never conceals residual references. `--relax` has
the same field-concealment and analyzer-rule semantics as exact analysis;
the backend supplies its default `relax.tsv` to local runs too. Relaxation
changes WL keys and feature neighborhoods, never the exact totals:

```bash
java -Xmx4g -jar build/libs/shapes-experiment-all.jar hprof-analyze \
  --hprof ../../dumps/run-jfr-50/daemon.hprof --whole-heap \
  --local-variants build/collapse-variants/run-jfr-50/class \
  --local-mode class
```

Lambda inlining is enabled by default for all three modes; use
`--no-inline-lambdas` to disable it. JVM/Kotlin lambda objects are forwarded
to their captured targets. Displayed edges are **derived reference paths**,
not raw heap references. Metadata retains inlined objects, bytes and roots and
checks `visible paths + inlined raw refs − derived paths = original refs`.

### Exact and approximate WL

`wl-exact` performs `--local-approx-exact-depth` child-WL rounds (default 1)
and writes that exact quotient. It does not run approximate matching.

```bash
java -Xmx4g -jar build/libs/shapes-experiment-all.jar hprof-analyze \
  --hprof ../../dumps/run-jfr-50/daemon.hprof --whole-heap \
  --local-variants build/collapse-variants/run-jfr-50/approx \
  --local-mode wl-approximate --local-approx-threshold 0.20
```

`wl-approximate` uses exact-WL groups as an intermediate, but does not
aggregate or publish a separate exact artifact. One representative of each
exact group gets a sparse feature map from its rooted outgoing subgraph,
capped by `--local-approx-neighborhood` (default 64 unique nodes) and
`--local-approx-radius` (default 2). A feature is the count of a global WL
label at each of `--local-approx-iterations` refinements (default 2),
including iteration zero. This is a bounded WL graph-kernel approximation,
not graph-isomorphism equality.

For feature maps `x` and `y`, distance is `sqrt(1 - K(x,y) /
sqrt(K(x,x)K(y,y)))`: identical maps have distance 0 and orthogonal maps 1.
`--local-approx-threshold` (default 0.20) accepts a merge at or below this
distance. Matching is greedy against the first member of each cluster, rather
than transitive union-find, so a chain of similar graphs cannot drift away
from its cluster center. Different classes are never merged.

Cheap filters require the same class and truncation state and limit the root
out-degree difference to `--local-approx-degree-window` (default 4).
`--local-approx-candidates` (default 32) caps kernel comparisons per exact
group; candidates are considered nearest-degree first. These bounds avoid
all-pairs object comparisons. The output `index.json` records comparisons,
cap hits, truncated vectors, accepted distances, timings and group/edge
counts. Approximation changes only identity; the final quotient sums every
object, byte, root and reference and passes the exact-total invariant checks.

The viewer offers **DAG** and **Sugiyama** layouts. DAG nests complete SCC
member graphs in containers. Sugiyama instead uses the flattened FQG1 graph:
SCC members are ordinary nodes and cyclic components go directly to the
optimized ELK Layered WASM build. Small acyclic components use optimal d3-dag
decrossing; large acyclic components use ELK. Every edge is preserved, layout
runs in a Web Worker, and failures are reported instead of silently using DAG
coordinates.

## Persistent stage cache

`hprof-analyze` caches by default in `$XDG_CACHE_HOME/shapes`, or
`~/.cache/shapes` when `XDG_CACHE_HOME` is unset. Use `--cache-dir` to relocate
it. Three expensive boundaries are persisted:

| stage | cached value | inputs that determine its key |
| --- | --- | --- |
| `graph` | selected `HeapGraph` + extraction counters | full HPROF SHA-256, selection/folding, reference filtering and field-concealment semantics |
| `scc` | component assignment and membership | graph key + SCC implementation version |
| `analysis` | final aggregates + relaxation statistics | graph key + analyzer relaxation semantics + analysis implementation version |

Changing only `class-only`/`set-children` rules in `relax.tsv` reuses the graph
and SCCs. Changing concealment rules, the dump, scope, folding or reference
filtering also invalidates the graph and all descendants. Comments and reasons
in relaxation TSVs do not invalidate entries: keys contain parsed semantics,
not incidental formatting. A final analysis hit skips SCC loading as well as
all analysis phases. `--verify-edges` intentionally bypasses analysis reads so
it always audits freshly derived intermediate facts (graph and SCC reads still
apply).

### What each iteration still does

| input / option | reused | work that remains |
| --- | --- | --- |
| unchanged inputs, or only TSV comments/reasons changed | graph + final analysis (SCC need not be loaded) | HPROF fingerprint, cache checksum/load, requested output writers |
| only `class-only` / `set-children` semantics changed | graph + SCC | HPROF fingerprint, graph/SCC checksum and load, relaxation, collapse, aggregation |
| `conceal-field` / `conceal-field:*` changed | only older matching variants | full HPROF index, extraction and selection, then SCC and analysis |
| HPROF, `--class`, `--whole-heap`, `--no-fold` or `--raw-references` changed | only older matching variants | the full pipeline for the new graph key |
| `--refresh-cache analysis` | graph + SCC | relaxation, collapse and aggregation |
| `--refresh-cache scc` | graph | Tarjan SCC plus relaxation, collapse and aggregation |
| `--refresh-cache graph` / `all` | none | the full pipeline; refreshed results replace the same-key entries |
| `--verify-edges` | graph + SCC when available | analysis and edge accounting even when a final-analysis entry exists |
| only output paths or verification flags changed | all otherwise matching entries | the requested writers/checks; output paths are deliberately absent from cache keys |

Analyzer-rule iteration is therefore not just a JSON rewrite: structural
collapse still examines the condensation DAG. Unchanged-rule reruns are the
fast path; analyzer edits skip HPROF extraction and Tarjan, while concealment
edits skip nothing. The remaining stages are visible in the logs as `relax`,
`cons` and `aggregate` (plus `scc` when components are recomputed). Cache
`hit` and `saved` messages report their checksum/load or serialization/write
time, respectively; `fingerprint` reports the full HPROF hash separately.

### Measured `run-jfr-38` timings

These are single runs on `dumps/run-jfr-38/daemon.hprof` (15,582,180,880
bytes), each in a fresh JVM with `-Xmx2g`, `-XX:ActiveProcessorCount=4` and no
JFR. Totals include startup, input hashing, cache I/O and output writing.
Speedup is relative to the cold run, not a guaranteed speedup on other storage
or heaps.

| scenario | entries reused | total | speedup vs cold |
| --- | --- | ---: | ---: |
| cold: populate graph, SCC and analysis | none | 436.0 s | 1.0× |
| unchanged baseline, first rerun | graph + analysis | 40.3 s | 10.8× |
| unchanged baseline, second rerun | graph + analysis | 28.8 s | 15.1× |
| changed analyzer-only rules | graph + SCC | 143.4 s | 3.0× |
| rerun of those analyzer rules | graph + analysis | 27.8 s | 15.7× |
| `--refresh-cache scc` | graph | 157.9 s | 2.8× |

The analyzer-rule benchmark appended one `class-only` rule for a nonexistent
class. This forces a semantic analysis miss and full downstream analysis while
preserving the expected output, allowing direct output-equivalence checks. A
concealment or other graph-affecting edit follows the cold full-pipeline path;
it was not benchmarked separately.

Individual phases in those runs were:

| phase | cold | analyzer-only edit | forced SCC refresh |
| --- | ---: | ---: | ---: |
| full HPROF SHA-256 | 34.9 s | 13.3 s | 14.4 s |
| graph checksum/load | — | 4.4 s | 4.7 s |
| HPROF index | 31.1 s | — | — |
| extraction | 84.0 s | — | — |
| selection/compaction | 52.6 s | — | — |
| SCC checksum/load | — | 3.5 s | bypassed |
| Tarjan SCC | 44.4 s | — | 60.6 s (+ 3.0 s save) |
| relaxation | 1.8 s | 5.5 s | 0.7 s |
| structural collapse | 146.0 s | 110.2 s | 68.0 s |
| aggregation | 5.1 s | 3.6 s | 3.6 s |
| final-analysis save | — | 0.1 s | 0.1 s |

An analyzer edit avoids indexing, extraction, selection and Tarjan, but still
pays for collapse and aggregation. A final-analysis hit avoids all of those;
its remaining mandatory cost is hashing the complete HPROF plus graph and
analysis cache reads. The measured fingerprint alone ranged from 13.3 to 34.9
seconds across these runs, so filesystem state and concurrent load make these
numbers directional rather than stable benchmark promises.

The populated cache occupied 3.3 G for the graph, 1.7 G for SCCs and 37 M for
two final-analysis variants (`du` sizes). There is no automatic eviction.

Each run fingerprints the complete HPROF rather than trusting path, size or
mtime. Cache files carry their key and a SHA-256 payload checksum, are written
to a temporary file and moved atomically. Invalid or incomplete entries are
ignored, deleted and recomputed; cache write failures only produce a warning.
Different input variants coexist, and there is no automatic eviction—account
for this when caching several large heaps.

```bash
# Recompute only the final analysis, reusing graph and SCC entries:
java -jar build/libs/shapes-experiment-all.jar hprof-analyze ... \
  --refresh-cache analysis

# Refresh SCCs and analysis; refresh the graph and both descendants similarly:
java -jar build/libs/shapes-experiment-all.jar hprof-analyze ... \
  --refresh-cache scc

# Accepted stages: graph, scc, analysis, all (repeat the option as needed).
# Bypass every cache read and write:
java -jar build/libs/shapes-experiment-all.jar hprof-analyze ... --no-cache
```

When a pipeline's semantics change, bump its corresponding version in
`cache/CacheKeys.kt`; snapshot-layout changes also have explicit codec magics.
Tests cover byte-identical cold/warm artifacts and reports, selective
invalidation and refresh, content-addressed dump copies, corruption recovery,
and edge verification.

## Reference-kind filtering and relaxed classes

Two noise-elimination mechanisms, both measured and opt-out:

- **Reference filtering** (extraction, default on; `--raw-references`
  disables): `java.lang.ref.Reference` fields `referent`/`queue`/`next`/
  `discovered` are VM/library mechanics — a soft/weak/phantom reference does
  not retain its referent, so those edges never enter the scope and GC state
  (cleared-vs-alive soft references) never splits shapes. Subclass-declared
  payload (e.g. a weak map entry's strong `value`) is kept; subtyping comes
  from the dump's class hierarchy, not names.
- **Relaxed classes** (`--relax <tsv>`, backend defaults to `relax.tsv`):
  per-class rules that weaken the structural key — `class-only` (only the
  class matters; children concealed from the key, stay in scope) or
  `set-children` (child multiplicities → 1). Every rule must state which
  merge it unblocks; the concealed edges are counted exactly
  (`--relax-stats`) and verified (`--verify-edges` exempts relaxed
  sources). The default `relax.tsv` contains only JVM/runtime rules; keep
  application-specific experiments in a separate explicitly supplied file.

Product-level finding that shaped the feature (run-jfr-38, Gradle daemon):
the reachable closure of any service-graph anchor is one giant blob —
PatternSet (114k instances) and DefaultLegacyConfiguration (201k) close over
the *identical* set of 256.9M objects, 98.9% of the heap. Only value/data
classes (String, File, Path) give bounded class scopes; the web UI therefore
serves exactly one whole-heap artifact.

Class-scope reference results (reachable, exact):

| class                                   | roots   | R objects | shapes |
|-----------------------------------------|---------|-----------|--------|
| java.lang.String                        | 8.0M    | 15.8M     | 2      |
| org.gradle.util.Path                    | 1.59M   | 6.1M      | 13     |
| java.io.File                            | 1.01M   | 3.0M      | 17     |
| ...catalog.DependencyModel              | 105k    | 1.37M     | 9      |

`Path` roots histogram is the spec's headline view working on real data:
927k root paths `(Path → String[]{String×3})`, 654k nested `(Path →
parent + segments)`, plus a long tail of deeper chains — 1.59M instances
in 7 root shapes, exact. `File` surfaces a real merged SCC:
`scc[LinuxFileSystem, LinuxFileSystemProvider, UnixPath]` — 3 members,
4 internal edges per instance (the parent↔child cycle of spec open
point 4, discretized by class and merged exactly).

## HPROF pipeline (`hprof-analyze`, `shapes/hprof/`)

Reads the dump directly in one small-heap JVM. Large graph arrays live in
unlinked file-backed mappings, allowing the OS to reclaim resident pages under
pressure instead of growing the Java heap. Pipeline:

1. **Directory scan** — one pass over top-level records: UTF-8 strings,
   `LOAD_CLASS`, heap-segment extents (HotSpot writes ~1 MiB segments; they
   are grouped into ~64 MiB chunks for balanced parallel walks).
2. **Heap index (walk A, parallel)** — `CLASS_DUMP` layouts (reference-field
   byte offsets over the super chain, static/loader retained addresses), GC
   roots incl. per-thread locals, object addresses per chunk.
3. **Address table** — dense ids are address ranks; strictly ordered,
   eight-byte-aligned addresses use one 64-bit occupancy mask per 512-byte
   span for constant-time rank lookup. Other inputs use the u16-delta span
   representation with binary search, built by parallel counting sort.
4. **Record walk (walk B, parallel)** — per-class extraction plans apply the
   reference-mechanics filter, conceal rules and all structural projections
   (map/table flattening per SHAPES.md "projection") from raw field bytes;
   per-object deduplicated main edges spill to per-chunk temp files, dropped
   edges are kept separately for liveness, hash-table chains and
   `next/before/after` links defer to assembly. Thread stack locals become
   thread-object edges.
5. **Assembly (pass C)** — chain expansion, CSR scatter (offsets + targets in
   unlinked file-backed mappings), GC-root liveness with a class-statics
   fixpoint, optional class-scope BFS, leaf folding (zero-out-degree objects
   collapse to per-class leaf pseudo-shapes with exact aggregates), followed by
   in-place compaction to live non-leaf nodes.
6. The analyzer runs unchanged on the folded graph: Tarjan skips leaf targets,
   cons treats them as pre-collapsed children, and SCCs above 1024 members
   take a **lazy-WL** path: one streaming pass computes an isomorphism-
   invariant signature (member count, internal edge count, class histogram,
   external child-shape totals, relaxation rules applied). A unique signature
   — the common case, including the mega-SCC — interns the shape identity with
   no WL adjudication. A complete presentation quotient is still emitted. On collision, exact ordered primitive CSR comparisons
   run first. Remaining candidates materialize independent exact WL canonical
   forms in parallel (the same machinery as small SCCs). Every submitted form
   is joined before adjudication or advancing to another component; adjudication
   and interning retain stable bucket order. Shapes merge only on a canonical-digest match;
   otherwise the shapes stay distinct with an ordinal-discriminated digest.
   Ordered duplicates merge at any size. Colliding pairs beyond 2^21 members
   otherwise stay distinct (the conservative direction) with a logged warning.
   Large scanned SCC summaries are partitioned over disjoint object ranges.
   Every lazy shape carries its complete presentation quotient regardless of
   size. FQG1 separately aggregates exact flat-node statistics and absolute
   source/target member-group edges across all merged component instances.

Semantics notes, pinned by measurement on run-jfr-38:

- Live set = GC-root liveness (roots + class-statics fixpoint) over the
  filtered graph; class objects are excluded from the graph, including the
  primitive classes (`int.class`..`void.class`).
- Per-object target dedup is uniform: each object's references form a target
  set; duplicate targets collapse before projection.
- Class-static referents are reached through the class's **loader only**
  (statics do not make every class a root).
- Shallow sizes use the compressed-oops layout model, auto-detected via max
  heap address < 32 GiB; arrays carry explicit overrides.
- Set-children members of lazy SCCs aggregate external totals over actual
  members (deduped per member); like all relaxed components they are exempt
  from edge-accounting verification.

### Whole-heap result (run-jfr-38, i7-13700H, four processors)

259,731,971 selected objects / 510,745,821 graph edges → 23,503 shapes
(collapse 11,051×). Fresh-JVM timings with JFR enabled, four processors and
Xmx 2g:

| Phase       | Baseline | Optimized |
|-------------|---------:|----------:|
| Index       |  80.927 s |   75.490 s |
| Extraction  | 247.361 s |  115.347 s |
| Selection   |  79.852 s |   29.315 s |
| Tarjan SCC  |  12.446 s |   12.021 s |
| Collapse    | 127.496 s |   70.227 s |
| Aggregation |   4.209 s |    3.588 s |
| **Total**   | **557.819 s** | **310.698 s** |

With all 20 available processors, the final implementation completed in
**178.619 s**. Indexing took 22.128 s, extraction 53.180 s, selection 17.648 s,
Tarjan 10.222 s, collapse 67.638 s and aggregation 3.722 s. The
four-processor baseline is the
controlled reference; baseline and final all-processor runs are not a controlled
processor-scaling comparison.

The final SHP1, extraction JSON and relaxation JSON were byte-identical to the
baseline at both processor counts. The small fresh-JVM run was also identical
and completed in 5.011 s. Every timing starts a new JVM and includes startup,
input processing and saving the result; these are not controlled
cold-filesystem measurements, and OS cache state and external load can vary.
These measurements predate persistent caching; no cross-run application cache
was used for them.
Optimized runs at Xmx 2g have reached 8.38–11.04 GiB peak RSS, including
memory-mapped input and file-backed graph pages; RSS varies with OS page
reclamation. SCC descriptor storage alone removes two 138.7M-entry Java int
arrays (~1.03 GiB) in favor of one file-backed mapping.
`--verify` passes inv1/2/4; inv3 differs by exactly the class-only concealed
edge count when relax rules are active (those edges are accounted by
`ShapeRelaxationStats`).

The mega-SCC is real and exact: 139,136,834 members / 3,057 distinct classes /
279,776,747 internal edges in one strongly connected component.

Diagnostics: `hprof-scan` (reader validation counts), `--edge-histogram`
(per-class instance/out-edge TSV for cross-run reconciliation), `--no-fold`
(verification mode; proven structurally identical to the folded run).
Class scopes (`--class X`, reachable semantics) disable folding because roots
may be leaves.

Validation history: before the MAT-based extractor was removed, the HPROF
pipeline was verified against it digest-for-digest on three class scopes
(String / Path / File — identical artifacts incl. shallow sizes), on the
whole-heap live set (equal modulo MAT's synthesized pseudo class-loader
object), and on the mega-SCC membership, class histogram and internal edge
count. Lazy-WL interning was verified against eager WL on all 31 large SCCs
of this dump (identical membership, counts, internal edges), and both
collision outcomes are unit-tested.

## Analyzer performance notes (JFR-driven)

1. `BitSet.clear(i)` is O(words) — was 98.6% of Tarjan → ByteArray
   (170 s → 1.5 s on 15.8M objects).
2. Boxed member lists and per-node `IntArray` shells → CSR storage
   throughout; 15.8M objects analyze in 1 g heap (~26 B/object live).
3. Per-lookup cons-key allocations → open-addressed cons-map over packed
   `(classIdx, kids)` keys, zero allocation on hits.
4. ConsMap hash mixed weakly in the low bits → fmix32 finalizer + double
   hashing + per-shape keyHash precheck (maxProbe 350k → 42).
5. WL refinement uses flat primitive scratch reused across rounds
   (~12 B/member + 4 B/internal edge) plus a uniform-regular fast path;
   large components avoid it entirely via the lazy signature.
6. Footprint pass: packed class indices/shallow sizes, sign-coded
   index/compOf, per-frame Tarjan stacks, singleton components inlined out
   of the members CSR, off-heap component assignment, per-phase arenas.
7. Correctness audit (`--verify-edges`): merged non-uniform SCCs must emit
   per-INSTANCE totals (`edgesPerMember=false`), not the first member's
   edges — found by exact edge re-derivation, 600M refs reconciled.

Backend note: `backend/mat/shapes.py` invokes `hprof-analyze` (pipeline
version 7); `_publication_metadata` maps `HprofExtractionStats` onto the
published SMD1 keys and `validate_projection` cross-checks artifact
aggregates against the extractor's independent counters.

## Flow comparison diagnostics

See [FLOW-COMPARISON.md](FLOW-COMPARISON.md) — conclusions of the
flow-vs-shapes investigation and the design decisions they justify.
Headline: the 32-root retained sample yields 416 shapes versus 243 flow
classes on identical adjacency; the full retained scope yields 234,834 raw
shapes versus 7,821 after diagnostic map normalization, and the residual is
fully explained by per-module dependency content plus three identified
dump-time artifacts. The diagnostic numbers are not a promise for every dump
or every collection implementation.

## Known limitations / notes for review

- `Edge`/`Shape` graphs are interned and acyclic (DAG + SCC payloads), so
  structural equality via interned identity is exact and O(1).
- WL-equivalence is a superset of isomorphism; for heap SCCs (lists, maps,
  trees) it is exact in practice, and counts/totals stay exact regardless
  because same-color members carry identical edges.
- Tarjan and the outer cons loop are single-threaded; liveness and independent
  SCC collision refinements use the available processors.

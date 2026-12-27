# SHAPES.md — exact structural collapse for the heap graph

Status: **supported heap-wide implementation; pipeline v12.** When this
document and the code disagree, one of them is wrong — update both in the
same commit.

The Shapes tab collapses the complete live non-class object graph into a
shape-DAG, where each node groups structurally identical objects. Everything
served is exact: counts, shallow sums, edge multiplicities. The analysis tool
(`experiments/shapes`, run as a prebuilt fat jar) reads the HPROF file
directly in one small-heap JVM — no shared indexes, no serial analysis queue,
only the dump file. Class-scoped extraction remains available in the
standalone CLI for diagnostics, but is no longer part of the web UI or HTTP
API.

## Why (design rationale)

- Sampling error is unbounded on skewed heaps — 8 instances of 3000 modules
  tell you nothing about the tail. Exactness must be structural, not
  statistical.
- The collapse ratio does the scaling work: on repetitive heaps (3000
  modules) unique shapes ≪ objects, so one exact heap-wide analysis is much
  smaller to serve and explore than the original object graph.
- The collapse target is the **object graph**, not the dominator tree: the
  view must match class dependencies in code (diamond `A→B→D, A→C→D` keeps
  `B→D`, `C→D`; the dom tree would hang D directly under A and destroy
  exactly the edges we want to show).

## UI/backend pipeline

The shapes UI runs the prebuilt fat jar; Gradle is never invoked by the
server. One analysis selects the **whole heap** — every live non-class
object. There is no class or scope selector. Re-analysis atomically replaces
`data/shapes/heap.shp1`; old per-class artifacts are not served by the web
API. `backend/mat/shapes.py` owns job orchestration, publication metadata and
validation; `SHAPES_XMX_ANALYZE` sizes the JVM and defaults to 2g (the graph
lives off-heap in file-backed mappings). Heap-wide artifacts have no
queried-class roots: root counts and the roots histogram are zero and the UI
does not expose root metrics.

Class-scoped CLI extraction (`hprof-analyze --class X`) selects the reachable
closure of the class's instances over the filtered source references.
Reference mechanics and `conceal-field` rules participate in this traversal.
Map projection never adds or removes objects; the analyzer keeps every
selected object even if projection removes its path from a root.

Projection is field-aware (`ClassExtractionPlans`). Two rule sets:

- **Exact-name rules** for closed JDK/library internals: the hash-table entry
  nodes (`HashMap$Node`, `LinkedHashMap$Entry`, `HashMap$TreeNode`,
  `CHM$Node`/`$TreeNode`, `Hashtable$Entry`, `WeakHashMap$Entry`,
  `TreeMap$Entry`, `LinkedList$Node`, `CLQ$Node`, Groovy's
  `MetaMethodIndex$Entry`), their backbone arrays, the lazily instantiated
  map views (NO_EDGES), and the reflective copy chains
  (`Method`/`Constructor`/`Field.root`). Chain, order and tree-balance links
  (`next`/`before`/`after`/`left`/`right`/`parent`/`prev`) drop; tables and
  backbones point to all entries, independent of buckets, insertion order and
  treeification. Tree nodes project to their plain node class
  (`HashMap$TreeNode` → `HashMap$Node`); CHM bin containers
  (`TreeBin`/`ForwardingNode`/`ReservationNode`) are walked through and kept
  only as liveness extras. The global VM bookkeeping chains
  (`jdk.internal.ref.Cleaner.next/prev`, `java.lang.ref.Finalizer.next/prev` —
  the `discovered` category) drop: the dump catches every cleaner/finalizer
  linked in one list, and the chain position otherwise splits every
  `DirectByteBuffer` and everything holding one. A shadowed name matches its
  most-derived occurrence only (`WeakHashMap$Entry.next` is the bucket link;
  `Reference.next` stays GC mechanics).
- **Super-chain rules** for public containers (`HashMap`, `LinkedHashMap`,
  `TreeMap`, `Hashtable`, `WeakHashMap`, `IdentityHashMap`, `LinkedList`,
  `ConcurrentLinkedQueue`), applied to subclasses too: lazy view fields
  (`keySet`/`values`/`entrySet`/...) drop — a map's identity must not depend
  on whether a view was ever requested — and non-array backbones
  (`TreeMap.root`, `LinkedList.first/last`, `CLQ.head/tail`) expand to the
  element set at assembly.

Key/value targets survive, including an alias also referenced through a
removed technical field. No object, count, shallow bytes or root is dropped;
the projection changes **reference semantics**, not the population. Ordering
is intentionally absent in this projection.

An optional `SMD1` length-prefixed JSON trailer in the same SHP1 file records
extraction mode, pipeline version, object/root/shallow totals, the raw
non-null reference count and the projected reference count, plus the full
extraction statistics for diagnostics. Displayed edges are explicitly
**projected** edges; do not compare them as raw heap edges. Before atomic
publication the backend checks all object, root, shallow and expanded
projected-edge totals against the extractor's independent counters
(`validate_projection`). The served `reachableCount` includes
`setChildrenConcealedObjects`: it is the real scope population, not merely
the sum of visible quotient-SCC counts.

Current artifacts require `SCC3` and `FQG1` sections between the roots
histogram and optional `SMD1`. SCC3 stores every SCC's complete WL quotient
and internal connections without a member cap. FQG1 flattens non-SCC shapes
and SCC member groups into ordinary nodes with exact count/shallow/root
aggregates; its absolute-total edges name both endpoint groups, including
SCC-to-SCC connections. DAG uses SCC3 for nested containers, while cyclic
layouts use FQG1 directly. SCC1/SCC2 artifacts and pre-FQG1 analysis caches
are rejected rather than silently reused.

## Definitions

- **Object graph** G: live heap objects + outbound references, EXCEPT:
  - class objects (`java.lang.Class` instances — they carry statics, which
    would drag in most of the heap). This includes the 9 primitive class
    objects (`int.class`..`void.class`). Class-static referents stay live
    through the class **loader**, not through per-class roots.
  - `java.lang.ref.Reference.discovered` — the GC's discovered-list
    linkage. That list is VM bookkeeping captured mid-flight, not program
    state (a dump catches ~100k references linked in one chain regardless
    of their types), and it poisons the exact collapse: a list of length k
    is a different shape than k−1, so the chain alone produced ~30k
    shapes/layers for 1 MB of data (evidence: run-jfr-38,
    105,329 × `discovered -> WeakReference`).
- **Roots** (class-scoped CLI only): every instance of the queried class. The
  heap-wide UI has no class roots.
- **Scope** R: the web pipeline selects every live non-class object in G. The
  CLI can instead select objects reachable from queried-class roots.
- **SCC**: maximal strongly connected component. The condensation of R is a
  DAG. Cycles are rare and mostly collections/back-pointers.
- **Shape**: structural identity of a condensation-DAG node, computed
  bottom-up. Every object belongs to exactly one shape — **shapes partition
  R** (per-node sums are exact and sum to the exact total; sharing distorts
  nothing at node level, only DAG rollups, which are occurrence-counts).
- **Shape-DAG**: nodes = shapes; edge S→T with multiplicity m = each member
  of S holds m references to members of T. In-degree > 1 = sharing.

## Scope: reference-kind filtering (GC semantics)

`java.lang.ref.Reference` fields `referent` / `queue` / `next` / `discovered`
are VM/library mechanics, not program structure. A soft/weak/phantom
reference does **not** retain its referent — the GC clears it under
pressure — so those edges never pull objects into the scope and never
split shapes with GC state (observed on run-jfr-38: the pre-OOM GC had
cleared some `SoftReference`s, splitting 606 otherwise identical
configurations from 2,289 untouched ones). Fields **declared by Reference
subclasses** (e.g. a weak map entry's strong `value`) are payload and are
kept; subtyping is computed from the dump's class hierarchy, not names.
Disable with `--raw-references`.

## Relaxed classes (analyzer)

The exact key can be deliberately weakened for listed classes via a
versioned rules file (`experiments/shapes/relax.tsv`, `--relax <file>`,
backend default; every rule must state which merge it unblocks). The default
file is limited to JVM/runtime machinery. Gradle, AGP, IDE and application
policies must live in a separate file passed explicitly with `--relax`:

- **class-only**: only the class matters. The object conses as a LEAF of
  its class; its children stay in scope and keep their counts but are not
  part of the key. For objects whose children are deliberately irrelevant
  to the owner graph: lazy infrastructure state (e.g. an HTTP client that
  may or may not have been instantiated yet), or resolved-artifact contents
  when the requested class-anatomy view is closure-insensitive.
- **set-children**: class + SET of child shapes; multiplicities collapse
  to 1 for that class's outgoing edges. On an SCC member the rule
  quotients the **whole SCC**: the SCC is one strongly-connected object,
  and the multiplicity of identical members inside it (e.g. 7
  ElementShadows per direct project dependency of a configuration) is a
  children-list fact — the SCC is keyed by its WL-color quotient, and
  instance accounting counts quotient-size per SCC instance so
  `instanceCount / sccInstanceSize` stays the instance count. The dropped
  members are real objects concealed from the artifact's `count` —
  accounted exactly in `--relax-stats` as `setChildrenConcealedObjects`
  and added back by the backend's publication check (like concealed edges).

Class-only concealment **cascades**: an object whose every path from the
scope roots crosses a concealing edge has unobservable identity — no
surviving key distinguishes by it — so the analyzer relaxes it to its class
row as well (one descending sweep over the condensation DAG; SCC-internal
wiring never conceals, so observability is a per-component fact). Without
the cascade every class-only rule strands its children as "ghost" rows:
fully-split subtrees floating at the top of the DAG that nothing references.
Cascaded objects and their concealed edges are accounted in `--relax-stats`
like rule-driven class-only ones; population and byte totals remain exact.

The class column is an exact name by default, or `regex:<pattern>` for a
full-match regex over class names. Exact rules always win over regexes;
when several regexes match, the first in file order wins; a regex that
matches no class in the graph warns like an unknown exact class. Regexes
are for namespace-wide policies over open-ended class sets (generated
method-handle species, `$$Lambda` captures, JFR event machinery), not a
shorthand for a few stable names. `conceal-field` accepts a regex class
too (for codegen field families such as Gradle's `_gr_*` fields and for
service packages).

Rules apply inside SCC members as well (external edges of relaxed members
are concealed / set-collapsed; internal SCC wiring stays exact for
class-only). Relaxed edges are **concealed, not removed**: the analyzer
counts them exactly (`--relax-stats`), `--verify-edges` exempts relaxed
sources (and every member of a quotiented SCC), and the backend's
publication check subtracts the concealed counters instead of assuming
them. The rule set is validated in `experiments/shapes/FLOW-COMPARISON.md`.

### Level 3: field concealment (extraction)

`conceal-field:<name>` rules drop **one named field** of a class and all its
subclasses at extraction time (the analyzer's graph has no field names, so
this level lives in the extractor's per-class plans; `hprof-analyze` applies
both rule kinds in one JVM). The edge never enters the graph — its target may
leave the scope entirely. This is the surgical choice for a lazy/cache field
whose *presence* is state, not structure, e.g.:

- `ExternalResourceResolver.cachedArtifactResolver` — lazy create-on-first-
  download field (null in cache-served resolutions). Class-only relaxation
  of `MavenResolver` was the broader alternative; the field rule hides
  exactly this edge and keeps the rest of the resolver exact.
- `DefaultConfiguration.description` — UI text. Shared
  description Strings (e.g. captured by the IDE tooling model mid-sync) get
  cut from the retained set and split otherwise-identical SCCs by a missing
  `String×k`; concealing the field removes the split *and* the uniform
  noise, identically for every module.

Like the reference filter, field concealment participates in the scope
restriction: objects reachable only through concealed edges are dropped
(counted in the extraction stats). Rules are resolved through the dump's
class hierarchy — a rule on `DefaultConfiguration` covers the runtime
`_Decorated` subclasses.

`conceal-field:*` drops **every** reference field: the instance stays in the
graph as an opaque leaf whose identity is its class, and its targets stay
alive (liveness-only). The default rules use this only for JDK dynamic proxy
wiring. The former broad Gradle service-scope policies are not defaults;
keep such experiments in an explicitly supplied rules file.

## Class and bounded-WL quotients

The standalone `--local-variants DIR --local-mode MODE` path is separate from
default exact-recursive analysis and emits exactly one selected mode: `class`,
`wl-exact` or `wl-approximate`. It uses the same `relax.tsv` rules as exact
recursive analysis: `class-only` removes children from WL keys and feature
neighborhoods, while `set-children` deduplicates child colors at each refinement;
object, byte and residual-edge totals still come from the unmodified graph.
Exact WL performs only the requested child-WL refinement; approximate WL uses
those colors as an intermediate without aggregating or publishing an exact
artifact. Every merged row retains exact object, shallow-byte and reference
totals; self/cycle and
residual edges stay in the payload. SHP1 edge mode **2** therefore means
**absolute total**, unlike modes 0 (per collapsed instance) and 1 (per object).
See `experiments/shapes/README.md` for commands and the WL-kernel definition.

Lambda inlining is enabled by default for all local modes;
`--no-inline-lambdas` disables it. Lambda objects are removed from the
presentation graph and referrers are forwarded to captured targets;
lambda-only cycles stay opaque. Displayed edges are derived reference paths,
not raw references. `lambdaInlining` metadata records inlined objects, shallow
bytes, roots, original references touching lambdas, and derived path counts.
Publication checks use
`visible paths + inlined raw refs − derived paths = original refs`, and
`reachableCount` includes inlined objects. No behavioral equivalence is
assumed. The viewer retains DAG and component-wise Sugiyama layouts; the
latter runs d3-dag/ELK in a Web Worker and preserves every edge.

## Equality rules

- **Leaf** (no children within R): key = `(class)`.
- **Acyclic node**: key = `(class, sorted multiset of child shape keys)`.
  Multi-edges are preserved: `Object[]{x,x}` ≠ `Object[]{x,y}`.
- **SCC node**: canonical form via color refinement over members
  (colors from `(class, internal-neighbor colors, child-shape colors)`,
  iterate to fixpoint):
  - merge key = the WL-fixpoint signature: multiset of per-member
    `(class, internal-neighbor color ranks, external child shapes)`.
    Automorphism-invariant, so it is canonical **whether or not**
    refinement fully discretizes — symmetric SCCs (e.g. a 2-cycle of
    identical `LinkedHashMap` entries) merge too. WL-equivalence is a
    superset of isomorphism; for heap SCCs (lists, maps, trees) it is
    exact in practice, and counts/totals stay exact regardless because
    same-color members carry identical edges. (The earlier
    discretize-or-unique rule produced 201k duplicate shapes on
    run-jfr-38 — every symmetric small SCC became its own shape.)
  - components above 1024 members intern **lazily**: a streaming
    isomorphism-invariant signature (member count, internal edge count,
    class histogram, external child-shape totals) decides interning, and
    WL refinement runs only to adjudicate signature collisions — merge on
    canonical-form match, distinct shapes otherwise. Colliding pairs
    beyond 2^21 members stay distinct (conservative) with a logged
    warning.
  - a self-loop object is a size-1 SCC with an internal edge → SCC path.
- **shallow is NOT part of the key** (author decision, open point 3):
  `byte[16]` = `byte[1MB]` = one shape. Correctness is unaffected —
  `shallowTotal` is an exact sum over actual members either way — what
  changes is *resolution*: size variants collapse into one shape, and size
  information lives in the per-shape aggregates (sum/min/max), not in the
  graph structure.

## Hashing discipline

- The cons-map key **is the structural tuple**; the 64-bit hash is only the
  bucket. Insert verifies full tuple equality on collision. Exactness is
  deterministic, never probabilistic. Memory cost ∝ unique shapes, not
  objects.
- Cross-dump identity: separate **128-bit digest** over a canonical binary
  encoding — class by **name** (object ids are per-dump), children as
  sorted 128-bit digests. Stable across runs, JVMs and dumps; this is what
  the compare tab diffs. Hash function: XXH3-128 with a fixed zero seed,
  streamed through hash4j's `HashStream128` using little-endian primitives
  and length-delimited UTF-8 strings; never `Object.hashCode`.

## Pipeline (one SHAPES job, one JVM)

Extraction reads the HPROF file directly: a parallel directory scan, a
parallel heap-index walk (class layouts, GC roots, object addresses), a
parallel record walk applying filtering/concealment/projection from raw
field bytes, then assembly — CSR scatter into unlinked file-backed mappings,
GC-root liveness with a class-statics fixpoint, and leaf folding
(zero-out-degree objects pre-collapse to per-class leaf shapes with exact
aggregates). The analyzer then runs reach → iterative Tarjan → bottom-up
cons → aggregates, and emits the artifact. Shape ids are assigned post-merge
by digest sort → deterministic (two runs produce byte-identical artifacts).
Stage-by-stage detail, measured timings and the memory model live in
`experiments/shapes/README.md` ("HPROF pipeline").

Measured envelope on a 15.6 GB / 260M-object dump: ~150–240 s end-to-end,
≤4 GB physical footprint at `-Xmx1500m` (CSR pages are evictable).

## Correctness invariants (smoke tests)

1. Σ `shallowTotal` over shapes == Σ shallow over R (vs the extractor's
   independent counters).
2. Σ `rootCount` == instance count of the queried class (class scopes only).
3. Σ edge multiplicities (expanded) + concealed-edge counters == total
   projected reference count within R.
4. Every object in R has exactly one shape-id.
5. Determinism: two runs, different thread counts → identical digests.

These run as `--verify` / `--verify-edges` in the CLI; the backend
re-derives invariants 1–3 from the artifact at publication time.

## Open points (iterate here)

1. **Scope**: resolved for the web UI — one whole-heap pass. Reachable class
   scopes remain CLI diagnostics only.
2. **Global vs per-class pass**: resolved — one whole-heap artifact per dump.
   Per-class drill-down from it still needs a persisted object→shape mapping.
3. **Shallow in label**: resolved — OUT (author). `byte[16]` and
   `byte[1MB]` are one shape; size resolution lives in aggregates
   (sum/min/max per shape). Refinements if the loss hurts: array length
   back into the key for array classes only, or log2 size buckets. Each
   re-split multiplies shape count — measure collapse ratio before/after
   on a real dump before adopting.
4. **SCC canonicalization**: color-refinement merged on the WL-fixpoint
   signature (above) — symmetric SCCs merge; large components go through
   the lazy signature. Alternative (never merge SCCs) rejected:
   back-pointer SCCs (child→parent) are common in Gradle heaps and would
   block collapse of everything above them.
5. **Per-instance drill-down** needs a persisted shape-id array
   (zstd, ~800 MB → ~100–200 MB/dump) — v2. Strings/values: attach one
   representative instance per shape later (bounded by unique shapes).

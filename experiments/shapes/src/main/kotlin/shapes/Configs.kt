package shapes

import shapes.hprof.ProjectionRules
import shapes.hprof.Selection
import shapes.relaxation.ShapeRelaxationRules
import java.nio.file.Path

/** Fully resolved configuration of one `hprof-analyze` run; no paths to rules, no nulls to interpret. */
class HprofAnalyzeConfig(
    val hprof: Path,
    val projection: ProjectionRules,
    val selection: Selection,
    val shapeRules: ShapeRelaxationRules,
    val artifact: Path?,
    val extractionStats: Path?,
    val relaxationStats: Path?,
    val edgeHistogram: Path?,
    val verifyInvariants: Boolean,
    val verifyEdges: Boolean,
    val cache: HprofCacheConfig = HprofCacheConfig(),
    val localVariants: LocalVariantConfig? = null,
)

enum class LocalVariantMode(val id: String) {
    CLASS("class"),
    WL_EXACT("wl-exact"),
    WL_APPROXIMATE("wl-approximate"),
}

/** One selected quotient with exact object/edge totals. */
class LocalVariantConfig(
    val outputDirectory: Path,
    val mode: LocalVariantMode,
    val inlineLambdas: Boolean = true,
    val approximate: LocalApproxConfig = LocalApproxConfig(),
)

/** Approximate matching of exact local groups by a normalized WL subtree-kernel distance. */
class LocalApproxConfig(
    val exactDepth: Int = 1,
    val iterations: Int = 2,
    val radius: Int = 2,
    val threshold: Double = 0.20,
    val maxCandidates: Int = 32,
    val degreeWindow: Int = 4,
    val maxNeighborhoodNodes: Int = 64,
) {
    init {
        require(exactDepth in 0..8) { "approximate exact depth must be in 0..8" }
        require(iterations in 0..8) { "approximate WL iterations must be in 0..8" }
        require(radius in 0..8) { "approximate subgraph radius must be in 0..8" }
        require(threshold.isFinite() && threshold in 0.0..1.0) {
            "approximate distance threshold must be finite and in 0..1"
        }
        require(maxCandidates > 0) { "approximate candidate limit must be positive" }
        require(degreeWindow >= 0) { "approximate degree window must be non-negative" }
        require(maxNeighborhoodNodes > 0) { "approximate neighborhood cap must be positive" }
    }
}

/** Persistent pipeline boundaries, ordered from the HPROF towards the report. */
enum class HprofCacheStage(internal val cacheName: String) {
    GRAPH("graph"),
    SCC("scc"),
    ANALYSIS("analysis"),
    ;

    internal val directoryName: String
        get() = cacheName
}

class HprofCacheConfig(
    /** Null disables both cache reads and writes. */
    val directory: Path? = null,
    refresh: Set<HprofCacheStage> = emptySet(),
) {
    /** Refreshed stages and their downstream stages ignore existing entries; refreshed results are saved. */
    val refresh: Set<HprofCacheStage> = buildSet {
        addAll(refresh)
        if (HprofCacheStage.GRAPH in refresh) {
            add(HprofCacheStage.SCC)
            add(HprofCacheStage.ANALYSIS)
        }
        if (HprofCacheStage.SCC in refresh) add(HprofCacheStage.ANALYSIS)
    }
}

/** Thrown by a driver when a requested verification reports violations. */
class VerificationFailed(val check: String) : RuntimeException("$check: violations found")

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
)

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

class DemoConfig(
    val moduleCount: Int,
    val verifyInvariants: Boolean,
)

/** Thrown by a driver when a requested verification reports violations. */
class VerificationFailed(val check: String) : RuntimeException("$check: violations found")

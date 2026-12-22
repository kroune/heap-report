package shapes.cli

import com.github.ajalt.clikt.parameters.groups.mutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.required
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import shapes.HprofAnalyzeConfig
import shapes.HprofCacheConfig
import shapes.HprofCacheStage
import shapes.LocalApproxConfig
import shapes.LocalVariantConfig
import shapes.LocalVariantMode
import shapes.hprof.ProjectionRules
import shapes.hprof.Selection
import shapes.runHprofAnalyze

private sealed interface HprofRootChoice {
    data class RootClass(val className: String) : HprofRootChoice
    data object WholeHeap : HprofRootChoice
}

private enum class CacheRefreshOption(val stages: Set<HprofCacheStage>) {
    GRAPH(setOf(HprofCacheStage.GRAPH)),
    SCC(setOf(HprofCacheStage.SCC)),
    ANALYSIS(setOf(HprofCacheStage.ANALYSIS)),
    ALL(HprofCacheStage.entries.toSet()),
}

private fun defaultCacheDirectory(): java.nio.file.Path {
    val xdgCache = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
    val base = xdgCache?.let(java.nio.file.Path::of)
        ?: java.nio.file.Path.of(System.getProperty("user.home"), ".cache")
    return base.resolve("shapes")
}

/** Direct HPROF extraction + shape analysis in one JVM. */
internal class HprofAnalyzeCommand : ShapesCommand(
    "hprof-analyze",
    "Extract and analyze a heap dump straight from HPROF in one JVM",
) {
    private val hprof by option("--hprof", help = "Heap dump file")
        .path(mustExist = true, canBeDir = false)
        .required()

    private val rootChoice: HprofRootChoice by mutuallyExclusiveOptions(
        option("--class", help = "Class whose live instances seed a reachable scope")
            .convert { HprofRootChoice.RootClass(it) },
        option("--whole-heap", help = "Analyze every live non-class object")
            .flag()
            .convert { HprofRootChoice.WholeHeap },
    ).required()

    private val noFold by option(
        "--no-fold",
        help = "Keep leaf objects as graph nodes (verification mode)",
    ).flag()

    private val rawReferences by option(
        "--raw-references",
        help = "Keep soft/weak/phantom-reference edges",
    ).flag()

    private val relaxationRules by option(
        "--relax",
        help = "Class relaxation and field-concealment rules TSV",
    ).path(mustExist = true, canBeDir = false)

    private val outputArtifact by option("--out", help = "Write the SHP1 artifact to this file").path()

    private val stats by option("--stats", help = "Write extraction statistics as JSON").path()

    private val relaxationStats by option(
        "--relax-stats",
        help = "Write relaxation statistics as JSON",
    ).path()

    private val edgeHistogram by option(
        "--edge-histogram",
        help = "Write per-class instance/out-edge counts as TSV",
    ).path()

    private val verifyInvariants by option("--verify", help = "Verify analyzer invariants").flag()

    private val verifyEdgeAccounting by option(
        "--verify-edges",
        help = "Verify exact edge accounting",
    ).flag()

    private val cacheDirectory by option(
        "--cache-dir",
        help = "Persistent stage cache directory (default: ${defaultCacheDirectory()})",
    ).path(canBeFile = false).default(defaultCacheDirectory())

    private val noCache by option(
        "--no-cache",
        help = "Disable all persistent cache reads and writes",
    ).flag()

    private val localVariantDirectory by option(
        "--local-variants",
        help = "Write one selected class/WL variant here instead of running exact collapse",
    ).path(canBeFile = false)

    private val localMode by option(
        "--local-mode",
        help = "Quotient to write for --local-variants",
    ).choice(
        "class" to LocalVariantMode.CLASS,
        "wl-exact" to LocalVariantMode.WL_EXACT,
        "wl-approximate" to LocalVariantMode.WL_APPROXIMATE,
    ).default(LocalVariantMode.WL_APPROXIMATE)

    private val inlineLambdas by option(
        "--inline-lambdas", "--no-inline-lambdas",
        help = "Inline JVM and Kotlin lambda objects in --local-variants (default: enabled)",
    ).flag(default = true)

    private val localApproxExactDepth by option(
        "--local-approx-exact-depth",
        help = "Exact child-WL grouping depth before approximate matching (default: 1)",
    ).int().default(1)

    private val localApproxIterations by option(
        "--local-approx-iterations",
        help = "WL label-refinement iterations used by the subtree kernel (default: 2)",
    ).int().default(2)

    private val localApproxRadius by option(
        "--local-approx-radius",
        help = "Rooted subgraph traversal radius for WL feature counts (default: 2)",
    ).int().default(2)

    private val localApproxThreshold by option(
        "--local-approx-threshold",
        help = "Maximum normalized WL-kernel distance in 0..1 (default: 0.2)",
    ).double().default(0.20)

    private val localApproxCandidates by option(
        "--local-approx-candidates",
        help = "Maximum kernel comparisons per exact group (default: 32)",
    ).int().default(32)

    private val localApproxDegreeWindow by option(
        "--local-approx-degree-window",
        help = "Candidate filter: maximum root out-degree difference (default: 4)",
    ).int().default(4)

    private val localApproxNeighborhood by option(
        "--local-approx-neighborhood",
        help = "Maximum unique nodes in each rooted feature subgraph (default: 64)",
    ).int().default(64)

    private val refreshCache by option(
        "--refresh-cache",
        help = "Recompute a cache stage and its descendants; repeatable (graph|scc|analysis|all)",
    ).choice(
        "graph" to CacheRefreshOption.GRAPH,
        "scc" to CacheRefreshOption.SCC,
        "analysis" to CacheRefreshOption.ANALYSIS,
        "all" to CacheRefreshOption.ALL,
    ).multiple()

    override fun run() {
        val rules = loadRelaxationRules(relaxationRules)
        val config = HprofAnalyzeConfig(
            hprof = hprof,
            projection = ProjectionRules(
                concealment = rules.fieldConcealmentRules,
                filterReferenceMechanics = !rawReferences,
            ),
            selection = when (val choice = rootChoice) {
                is HprofRootChoice.RootClass -> Selection.ClassClosure(choice.className)
                HprofRootChoice.WholeHeap -> Selection.WholeHeap(
                    foldLeaves = !noFold && localVariantDirectory == null,
                )
            },
            shapeRules = rules.shapeRules,
            artifact = outputArtifact,
            extractionStats = stats,
            relaxationStats = relaxationStats,
            edgeHistogram = edgeHistogram,
            verifyInvariants = verifyInvariants,
            verifyEdges = verifyEdgeAccounting,
            cache = HprofCacheConfig(
                directory = if (noCache) null else cacheDirectory,
                refresh = refreshCache.flatMapTo(mutableSetOf()) { it.stages },
            ),
            localVariants = localVariantDirectory?.let {
                LocalVariantConfig(
                    outputDirectory = it,
                    mode = localMode,
                    inlineLambdas = inlineLambdas,
                    approximate = LocalApproxConfig(
                        exactDepth = localApproxExactDepth,
                        iterations = localApproxIterations,
                        radius = localApproxRadius,
                        threshold = localApproxThreshold,
                        maxCandidates = localApproxCandidates,
                        degreeWindow = localApproxDegreeWindow,
                        maxNeighborhoodNodes = localApproxNeighborhood,
                    ),
                )
            },
        )
        drive { runHprofAnalyze(config) }
    }
}

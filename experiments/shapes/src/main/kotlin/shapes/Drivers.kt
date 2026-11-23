package shapes

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import shapes.analysis.aggregate
import shapes.analysis.collapse
import shapes.analysis.findComponents
import shapes.analysis.relax
import shapes.analysis.internal.CanonicalShapes
import shapes.analysis.internal.ObjectRelaxations
import shapes.analysis.internal.StronglyConnectedComponents
import shapes.analysis.internal.readCachedComponents
import shapes.analysis.internal.writeCachedComponents
import shapes.artifact.writeArtifact
import shapes.cache.CacheKeys
import shapes.cache.CachedAnalysis
import shapes.cache.PipelineCache
import shapes.cache.readCachedAnalysis
import shapes.cache.writeCachedAnalysis
import shapes.hprof.SelectedHeapGraph
import shapes.hprof.extractReferences
import shapes.hprof.indexHprof
import shapes.hprof.readCachedGraph
import shapes.hprof.select
import shapes.hprof.writeCachedGraph
import shapes.relaxation.ShapeRelaxationRules
import shapes.relaxation.ShapeRelaxationStats
import shapes.report.printSummary
import shapes.report.writeEdgeHistogram
import shapes.report.writeExtractionStats
import shapes.report.writeJsonReport
import shapes.synthetic.SyntheticObjectGraphs
import shapes.verification.ShapeEdgeAccountingVerifier
import shapes.verification.ShapeInvariantVerifier

private val logger = KotlinLogging.logger {}

/**
 * The whole program, top to bottom. Extraction is a pipeline (the dump
 * changes representation at every step), analysis is a dataflow over one
 * graph (every step adds a fact about it), and the sinks at the end read
 * whichever facts they report on.
 */
fun runHprofAnalyze(config: HprofAnalyzeConfig, log: KLogger = logger) {
    val cache = PipelineCache(config, log)
    val graphKey = if (cache.enabled) {
        log.phase("fingerprint", { "HPROF SHA-256 $it" }) { CacheKeys.file(config.hprof) }
            .let { CacheKeys.graph(config, it) }
    } else {
        null
    }
    val selected = graphKey?.let { key ->
        cache.read(HprofCacheStage.GRAPH, key, decode = ::readCachedGraph)
    } ?: extractSelectedGraph(config, log).also { snapshot ->
        if (graphKey != null) {
            cache.write(HprofCacheStage.GRAPH, graphKey) { writer ->
                writeCachedGraph(snapshot, writer)
            }
        }
    }

    selected.graph.use { graph ->
        config.extractionStats?.let { path ->
            writeExtractionStats(path, graph, selected.counters, config.projection, config.selection)
            log.info { "extraction stats written: $path" }
        }
        config.edgeHistogram?.let { path ->
            writeEdgeHistogram(path, graph)
            log.info { "edge histogram written: $path" }
        }

        val analysisKey = graphKey?.let { CacheKeys.analysis(it, config.shapeRules) }
        var components: StronglyConnectedComponents? = null
        var relaxations: ObjectRelaxations? = null
        var shapes: CanonicalShapes? = null
        val cached = if (analysisKey != null && !config.verifyEdges) {
            cache.read(
                HprofCacheStage.ANALYSIS,
                analysisKey,
                buffered = true,
                decode = ::readCachedAnalysis,
            )
        } else {
            null
        }
        val analysis = cached ?: run {
            val componentKey = graphKey?.let(CacheKeys::components)
            val actualComponents = componentKey?.let { key ->
                cache.read(HprofCacheStage.SCC, key) { reader ->
                    readCachedComponents(reader, graph.size)
                }
            } ?: graph.findComponents(log).also { computed ->
                if (componentKey != null) {
                    cache.write(HprofCacheStage.SCC, componentKey) { writer ->
                        writeCachedComponents(computed, writer)
                    }
                }
            }
            components = actualComponents
            val actualRelaxations = graph.relax(actualComponents, config.shapeRules, log)
            relaxations = actualRelaxations
            val actualShapes = graph.collapse(actualComponents, actualRelaxations, log)
            shapes = actualShapes
            val result = graph.aggregate(actualComponents, actualShapes, log)
            CachedAnalysis(result, actualShapes.relaxationStats).also { computed ->
                if (analysisKey != null) {
                    cache.write(HprofCacheStage.ANALYSIS, analysisKey) { writer ->
                        writeCachedAnalysis(computed, writer)
                    }
                }
            }
        }
        val result = analysis.result

        config.artifact?.let { path ->
            result.writeArtifact(path)
            log.info { "artifact written: $path" }
        }
        logRelaxationStats(analysis.relaxationStats, log)
        config.relaxationStats?.let { path ->
            writeJsonReport(path, analysis.relaxationStats)
            log.info { "relax stats written: $path" }
        }
        if (config.verifyEdges) {
            val violations = ShapeEdgeAccountingVerifier.verify(
                graph, components!!, relaxations!!, shapes!!, result, log,
            )
            failOnViolations("verify-edges", "edge accounting exact", violations, log)
        } else {
            result.printSummary()
        }
        if (config.verifyInvariants) {
            val violations = ShapeInvariantVerifier.verify(graph, result)
            failOnViolations("verify", "all invariants hold", violations, log)
        }
    }
}

private fun extractSelectedGraph(config: HprofAnalyzeConfig, log: KLogger): SelectedHeapGraph {
    val references = indexHprof(config.hprof, log).use { dump ->
        dump.extractReferences(config.projection, log)
    }
    return SelectedHeapGraph(references.select(config.selection, log), references.counters)
}

fun runDemo(config: DemoConfig, log: KLogger = logger) {
    val (objects, roots) = SyntheticObjectGraphs.modules(config.moduleCount)
    log.info { "synthetic heap: ${objects.size} objects, ${roots.size} module roots" }
    val graph = objects.select(roots)

    val components = graph.findComponents(log)
    val relaxations = graph.relax(components, ShapeRelaxationRules(), log)
    val shapes = graph.collapse(components, relaxations, log)
    val result = graph.aggregate(components, shapes, log)

    result.printSummary()
    if (config.verifyInvariants) {
        val violations = ShapeInvariantVerifier.verify(graph, result)
        failOnViolations("verify", "all invariants hold", violations, log)
    }
}

private fun logRelaxationStats(stats: ShapeRelaxationStats, log: KLogger) {
    if (stats.relaxedObjects > 0) {
        log.info {
            "relax: ${stats.relaxedObjects} relaxed objects; concealed edges: " +
                "${stats.classOnlyHiddenEdges} (class-only) + " +
                "${stats.setChildrenHiddenEdges} (set-children)"
        }
    }
}

private fun failOnViolations(
    check: String,
    successMessage: String,
    violations: List<String>,
    log: KLogger,
) {
    if (violations.isEmpty()) {
        log.info { "$check: $successMessage" }
        return
    }
    log.info { "$check: VIOLATIONS:" }
    violations.forEach { violation -> log.info { "  - $violation" } }
    throw VerificationFailed(check)
}

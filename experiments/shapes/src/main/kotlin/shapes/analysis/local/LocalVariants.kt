package shapes.analysis.local

import io.github.oshai.kotlinlogging.KLogger
import it.unimi.dsi.fastutil.ints.IntArrays
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import shapes.LocalVariantConfig
import shapes.LocalVariantMode
import shapes.analysis.ShapeAnalysisResult
import shapes.analysis.ShapeEdge
import shapes.analysis.ShapeEntry
import shapes.analysis.ShapeKind
import shapes.analysis.computeShapeDigest
import shapes.analysis.findComponents
import shapes.analysis.internal.ObjectRelaxations
import shapes.analysis.relax
import shapes.artifact.writeArtifact
import shapes.graph.AnalysisGraph
import shapes.phase
import shapes.relaxation.ShapeRelaxationRules
import shapes.relaxation.StructuralRelaxation
import shapes.verification.ShapeInvariantVerifier
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.BitSet

/** Runs only the selected quotient; all modes retain exact object and edge totals. */
internal fun AnalysisGraph.runLocalVariants(
    config: LocalVariantConfig,
    log: KLogger,
    rules: ShapeRelaxationRules = ShapeRelaxationRules(),
) {
    val inlined = if (config.inlineLambdas) inlineLambdaGraph(this) else null
    val graph = inlined?.graph ?: this
    require(graph.leafShapes.isEmpty()) { "local variants need an unfolded object graph" }
    require(graph.totalEdgeCount <= Int.MAX_VALUE) { "local variants need at most ${Int.MAX_VALUE} edges" }
    Files.createDirectories(config.outputDirectory)

    // Class colors already ignore all child structure. WL modes use the same
    // rule resolution and observability cascade as exact recursive collapse.
    val relaxations = if (rules.isEmpty() || config.mode == LocalVariantMode.CLASS) {
        null
    } else {
        val components = graph.findComponents(log)
        graph.relax(components, rules, log)
    }
    log.phase("local-${config.mode.id}-total") {
        when (config.mode) {
            LocalVariantMode.CLASS -> {
                val result = log.phase("local-aggregate-class", { "${it.entries.size} groups" }) {
                    graph.localQuotient(graph.initialClassColors(), "class")
                }
                graph.writeLocalVariant(config, this, "class", result, 0, inlined?.stats)
            }
            LocalVariantMode.WL_EXACT -> graph.runExactLocalVariant(
                config, log, this, inlined?.stats, relaxations,
            )
            LocalVariantMode.WL_APPROXIMATE -> graph.runApproximateLocalVariant(
                config, log, this, inlined?.stats, relaxations,
            )
        }
    }
}

internal fun AnalysisGraph.writeLocalVariant(
    config: LocalVariantConfig,
    source: AnalysisGraph,
    variantId: String,
    result: ShapeAnalysisResult,
    down: Int,
    inlining: LambdaInliningStats?,
    approximateStats: ApproximateLocalStats? = null,
) {
    val violations = ShapeInvariantVerifier.verify(this, result)
    check(violations.isEmpty()) { "$variantId: ${violations.joinToString()}" }
    val artifact = config.outputDirectory.resolve("$variantId.shp1")
    result.writeArtifact(artifact)
    source.appendLocalMetadata(artifact, variantId, down, inlining, approximateStats)
    writeLocalVariantIndex(config, source, variantId, result, inlining, approximateStats)
}

private fun AnalysisGraph.writeLocalVariantIndex(
    config: LocalVariantConfig,
    source: AnalysisGraph,
    variantId: String,
    result: ShapeAnalysisResult,
    inlining: LambdaInliningStats?,
    approximateStats: ApproximateLocalStats? = null,
) {
    val wl = config.approximate
    val index = buildJsonObject {
        put("algorithm", if (config.mode == LocalVariantMode.CLASS) {
            "bounded-wl-exact-totals-v1"
        } else {
            APPROX_LOCAL_ALGORITHM
        })
        put("objects", source.totalObjectCount)
        put("references", source.totalEdgeCount)
        if (inlining != null) put("inlineLambdas", true)
        if (config.mode != LocalVariantMode.CLASS) {
            putJsonObject("parameters") {
                put("exactDepth", wl.exactDepth)
                put("iterations", wl.iterations)
                put("radius", wl.radius)
                put("threshold", wl.threshold)
                put("maxCandidates", wl.maxCandidates)
                put("degreeWindow", wl.degreeWindow)
                put("maxNeighborhoodNodes", wl.maxNeighborhoodNodes)
            }
        }
        if (approximateStats != null) {
            putJsonObject("statistics") {
                put("exactGroups", approximateStats.exactGroups)
                put("approximateGroups", approximateStats.approximateGroups)
                put("mergedExactGroups", approximateStats.exactGroups - approximateStats.approximateGroups)
                put("candidateComparisons", approximateStats.candidateComparisons)
                put("candidateCapReached", approximateStats.candidateCapReached)
                put("truncatedVectors", approximateStats.truncatedVectors)
                put("maxVectorNodes", approximateStats.maxVectorNodes)
                put("acceptedDistanceTotal", approximateStats.acceptedDistanceTotal)
                put("maxAcceptedDistance", approximateStats.maxAcceptedDistance)
                put("refinementMillis", approximateStats.refinementMillis)
                put("featuresMillis", approximateStats.featuresMillis)
                put("matchingMillis", approximateStats.matchingMillis)
                put("approximateAggregationMillis", approximateStats.approximateAggregationMillis)
            }
        }
        putJsonArray("variants") {
            add(buildJsonObject {
                put("id", variantId)
                put("semantics", if (config.mode == LocalVariantMode.WL_APPROXIMATE) {
                    "wl-subtree-kernel-approximate"
                } else {
                    "multiset"
                })
                put("down", if (config.mode == LocalVariantMode.CLASS) 0 else wl.exactDepth)
                if (config.mode == LocalVariantMode.WL_EXACT) put("wlBaseline", true)
                if (config.mode == LocalVariantMode.WL_APPROXIMATE) put("algorithm", APPROX_LOCAL_ALGORITHM)
                if (inlining != null) put("inlineLambdas", true)
                if (config.mode == LocalVariantMode.WL_APPROXIMATE) {
                    putJsonObject("wl") {
                        put("exactDepth", wl.exactDepth)
                        put("iterations", wl.iterations)
                        put("radius", wl.radius)
                        put("threshold", wl.threshold)
                        put("maxCandidates", wl.maxCandidates)
                        put("degreeWindow", wl.degreeWindow)
                        put("maxNeighborhoodNodes", wl.maxNeighborhoodNodes)
                    }
                }
                put("shapes", result.entries.size)
                put("edges", result.edges.size)
            })
        }
    }
    Files.writeString(config.outputDirectory.resolve("index.json"), index.toString())
}

private fun AnalysisGraph.appendLocalMetadata(
    artifact: java.nio.file.Path,
    name: String,
    down: Int,
    inlining: LambdaInliningStats?,
    approximate: ApproximateLocalStats? = null,
) {
    var shallowTotal = 0L
    for (node in 0 until size) shallowTotal += shallowSize(node).toLong()
    val metadata = buildJsonObject {
        putJsonObject("extractionMode") { put("type", "heap") }
        put("objects", totalObjectCount)
        put("roots", roots.size)
        put("shallowTotal", shallowTotal)
        put("projectedEdges", totalEdgeCount)
        put("edgeMultiplicity", if (inlining == null) "absolute-total" else "derived-reference-paths")
        if (inlining != null) {
            putJsonObject("lambdaInlining") {
                put("inlinedObjects", inlining.inlinedObjects)
                put("inlinedShallowTotal", inlining.inlinedShallowTotal.toLong())
                put("inlinedRoots", inlining.inlinedRoots)
                put("inlinedReferences", inlining.inlinedReferences)
                put("derivedReferences", inlining.derivedReferences)
            }
        }
        putJsonObject("localVariant") {
            put("algorithm", if (approximate == null) "bounded-wl-exact-totals-v1" else APPROX_LOCAL_ALGORITHM)
            put("id", name)
            put("semantics", "multiset")
            put("down", down)
            if (approximate != null) {
                val config = approximate.config
                putJsonObject("approximate") {
                    put("distance", "sqrt(1-cosine(WL-subtree-kernel))")
                    put("exactDepth", config.exactDepth)
                    put("iterations", config.iterations)
                    put("radius", config.radius)
                    put("threshold", config.threshold)
                    put("maxCandidates", config.maxCandidates)
                    put("degreeWindow", config.degreeWindow)
                    put("maxNeighborhoodNodes", config.maxNeighborhoodNodes)
                    put("exactGroups", approximate.exactGroups)
                    put("approximateGroups", approximate.approximateGroups)
                    put("candidateComparisons", approximate.candidateComparisons)
                    put("candidateCapReached", approximate.candidateCapReached)
                    put("truncatedVectors", approximate.truncatedVectors)
                    put("maxAcceptedDistance", approximate.maxAcceptedDistance)
                }
            }
        }
    }.toString().toByteArray(Charsets.UTF_8)
    DataOutputStream(
        Files.newOutputStream(artifact, StandardOpenOption.APPEND).buffered(),
    ).use { output ->
        output.writeBytes("SMD1")
        output.writeInt(metadata.size)
        output.write(metadata)
    }
}

internal fun AnalysisGraph.initialClassColors(): IntArray {
    val colorByClass = IntArray(classNames.size)
    classNames.indices.sortedBy { classNames[it].name }.forEachIndexed { color, classIndex ->
        colorByClass[classIndex] = color
    }
    return IntArray(size) { colorByClass[classIndex(it)] }
}

/** Outgoing CSR adjacency used by exact WL refinement and kernel features. */
internal class Neighborhood(
    val offsets: IntArray,
    val targets: IntArray,
    private val relaxations: ObjectRelaxations?,
) {
    fun relaxationOf(node: Int): StructuralRelaxation =
        relaxations?.relaxationOf(node) ?: StructuralRelaxation.EXACT

    fun refine(graph: AnalysisGraph, previous: IntArray): Pair<IntArray, Int> {
        val neighborColors = IntArray(targets.size)
        for (edge in targets.indices) neighborColors[edge] = previous[targets[edge]]
        for (node in 0 until graph.size) {
            Arrays.sort(neighborColors, offsets[node], offsets[node + 1])
        }
        val lengths = IntArray(graph.size) { node -> signatureLength(node, neighborColors) }

        fun compareSignatures(first: Int, second: Int): Int {
            val colorComparison = previous[first].compareTo(previous[second])
            if (colorComparison != 0) return colorComparison
            val lengthComparison = lengths[first].compareTo(lengths[second])
            if (lengthComparison != 0) return lengthComparison
            var firstIndex = offsets[first]
            var secondIndex = offsets[second]
            val firstEnd = offsets[first + 1]
            val secondEnd = offsets[second + 1]
            val firstIsSet = relaxationOf(first) == StructuralRelaxation.SET_CHILDREN
            val secondIsSet = relaxationOf(second) == StructuralRelaxation.SET_CHILDREN
            var remaining = lengths[first]
            while (remaining > 0) {
                val comparison = neighborColors[firstIndex].compareTo(neighborColors[secondIndex])
                if (comparison != 0) return comparison
                val firstColor = neighborColors[firstIndex]
                val secondColor = neighborColors[secondIndex]
                if (firstIsSet) {
                    while (firstIndex < firstEnd && neighborColors[firstIndex] == firstColor) firstIndex++
                } else {
                    firstIndex++
                }
                if (secondIsSet) {
                    while (secondIndex < secondEnd && neighborColors[secondIndex] == secondColor) secondIndex++
                } else {
                    secondIndex++
                }
                remaining--
            }
            return 0
        }

        val order = IntArray(graph.size) { it }
        IntArrays.quickSort(order, ::compareSignatures)
        val next = IntArray(graph.size)
        var colorCount = 0
        for (position in order.indices) {
            val node = order[position]
            if (position == 0 || compareSignatures(order[position - 1], node) != 0) colorCount++
            next[node] = colorCount - 1
        }
        return next to colorCount
    }

    /** Degree in the relaxed key graph, used for approximate candidate filtering. */
    fun keyDegrees(childColors: IntArray): IntArray {
        val uniqueColors = IntOpenHashSet()
        return IntArray(offsets.size - 1) { node ->
            when (relaxationOf(node)) {
                StructuralRelaxation.CLASS_ONLY -> 0
                StructuralRelaxation.EXACT -> offsets[node + 1] - offsets[node]
                StructuralRelaxation.SET_CHILDREN -> {
                    uniqueColors.clear()
                    for (edge in offsets[node] until offsets[node + 1]) {
                        uniqueColors.add(childColors[targets[edge]])
                    }
                    uniqueColors.size
                }
            }
        }
    }

    private fun signatureLength(node: Int, neighborColors: IntArray): Int {
        val start = offsets[node]
        val end = offsets[node + 1]
        return when (relaxationOf(node)) {
            StructuralRelaxation.CLASS_ONLY -> 0
            StructuralRelaxation.EXACT -> end - start
            StructuralRelaxation.SET_CHILDREN -> {
                var count = 0
                var previousColor = -1
                for (index in start until end) {
                    val color = neighborColors[index]
                    if (index == start || color != previousColor) count++
                    previousColor = color
                }
                count
            }
        }
    }

    companion object {
        fun outgoing(graph: AnalysisGraph, relaxations: ObjectRelaxations? = null): Neighborhood {
            val offsets = IntArray(graph.size + 1)
            val targets = IntArray(graph.totalEdgeCount.toInt())
            var fill = 0
            for (node in 0 until graph.size) {
                offsets[node] = fill
                val range = graph.referenceRange(node)
                for (flat in range.start until range.end) {
                    val target = graph.referenceAtFlat(flat)
                    require(target >= 0) { "local variants need unfolded leaf targets" }
                    targets[fill++] = target
                }
            }
            offsets[graph.size] = fill
            check(fill == targets.size) { "graph edge count changed during local analysis" }
            return Neighborhood(offsets, targets, relaxations)
        }
    }
}

/** Groups objects by WL color and sums exact object, byte, root and edge facts. */
internal fun AnalysisGraph.localQuotient(colors: IntArray, variant: String): ShapeAnalysisResult {
    val order = IntArray(size) { it }
    IntArrays.quickSort(order) { first, second -> colors[first].compareTo(colors[second]) }
    val groupOfNode = IntArray(size)
    var groupCount = 0
    for (position in order.indices) {
        val node = order[position]
        if (position == 0 || colors[order[position - 1]] != colors[node]) groupCount++
        groupOfNode[node] = groupCount - 1
    }

    val counts = LongArray(groupCount)
    val shallowTotals = ULongArray(groupCount)
    val shallowMinimums = ULongArray(groupCount) { ULong.MAX_VALUE }
    val shallowMaximums = ULongArray(groupCount)
    val rootCounts = LongArray(groupCount)
    val classIndices = IntArray(groupCount) { -1 }
    val groupColors = IntArray(groupCount)
    for (node in 0 until size) {
        val group = groupOfNode[node]
        counts[group]++
        val shallow = shallowSize(node)
        shallowTotals[group] += shallow
        if (shallow < shallowMinimums[group]) shallowMinimums[group] = shallow
        if (shallow > shallowMaximums[group]) shallowMaximums[group] = shallow
        val classIndex = classIndex(node)
        check(classIndices[group] < 0 || classIndices[group] == classIndex) {
            "local refinement merged different classes"
        }
        classIndices[group] = classIndex
        groupColors[group] = colors[node]
    }

    val rootMembership = BitSet(size)
    val rootsHistogram = LinkedHashMap<Int, Long>()
    for (root in roots) {
        val group = groupOfNode[root]
        rootsHistogram.merge(group, 1L, Long::plus)
        if (!rootMembership.get(root)) {
            rootMembership.set(root)
            rootCounts[group]++
        }
    }

    val edgeTotals = Long2LongOpenHashMap()
    for (source in 0 until size) {
        val sourceGroup = groupOfNode[source]
        val range = referenceRange(source)
        for (flat in range.start until range.end) {
            val targetGroup = groupOfNode[referenceAtFlat(flat)]
            val key = (sourceGroup.toLong() shl 32) or (targetGroup.toLong() and 0xFFFFFFFFL)
            edgeTotals.addTo(key, 1L)
        }
    }
    val edges = ArrayList<ShapeEdge>(edgeTotals.size)
    val iterator = edgeTotals.long2LongEntrySet().iterator()
    while (iterator.hasNext()) {
        val edge = iterator.next()
        edges += ShapeEdge((edge.longKey ushr 32).toInt(), edge.longKey.toInt(), edge.longValue)
    }
    edges.sortWith(compareBy(ShapeEdge::shapeId, ShapeEdge::childShapeId))

    val outgoingCounts = IntArray(groupCount)
    for (edge in edges) outgoingCounts[edge.shapeId]++
    val classGroupCounts = IntArray(classNames.size)
    for (classIndex in classIndices) classGroupCounts[classIndex]++
    val entries = List(groupCount) { group ->
        val className = classNames[classIndices[group]].name
        val label = if (classGroupCounts[classIndices[group]] == 1) {
            className
        } else {
            "$className ⟨d${groupColors[group]}⟩"
        }
        val digest = computeShapeDigest {
            writeByte(100)
            writeUtf8(variant)
            writeUtf8(className)
            writeInt(groupColors[group])
        }
        ShapeEntry(
            id = group,
            digest = digest,
            kind = if (outgoingCounts[group] == 0) ShapeKind.LEAF else ShapeKind.NODE,
            label = label,
            instanceCount = counts[group],
            shallowTotal = shallowTotals[group],
            shallowMin = shallowMinimums[group],
            shallowMax = shallowMaximums[group],
            rootCount = rootCounts[group],
            sccInstanceSize = 1,
            internalEdgesPerInstance = 0,
            edgesPerMember = false,
            members = null,
            membersComplete = false,
            edgesTotal = true,
        )
    }
    return ShapeAnalysisResult(totalObjectCount, entries, edges, rootsHistogram)
}

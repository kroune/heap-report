package shapes.analysis.local

import io.github.oshai.kotlinlogging.KLogger
import it.unimi.dsi.fastutil.ints.IntArrays
import it.unimi.dsi.fastutil.ints.IntComparator
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import shapes.LocalApproxConfig
import shapes.LocalVariantConfig
import shapes.analysis.ShapeAnalysisResult
import shapes.analysis.internal.ObjectRelaxations
import shapes.graph.AnalysisGraph
import shapes.relaxation.StructuralRelaxation
import shapes.phase
import java.util.Arrays
import java.util.TreeMap
import kotlin.math.sqrt

internal const val APPROX_LOCAL_ALGORITHM = "wl-subtree-kernel-approx-exact-totals-v1"

internal class ApproximateLocalStats(
    val config: LocalApproxConfig,
    val exactGroups: Int,
    val approximateGroups: Int,
    val candidateComparisons: Long,
    val candidateCapReached: Int,
    val truncatedVectors: Int,
    val maxVectorNodes: Int,
    val acceptedDistanceTotal: Double,
    val maxAcceptedDistance: Double,
    val refinementMillis: Long,
    val featuresMillis: Long,
    val matchingMillis: Long,
    val approximateAggregationMillis: Long,
)

internal class ApproximateLocalCollapse(
    val approximateId: String,
    val approximate: ShapeAnalysisResult,
    val stats: ApproximateLocalStats,
)

/** Computes and publishes only the exact-WL quotient selected by the caller. */
internal fun AnalysisGraph.runExactLocalVariant(
    config: LocalVariantConfig,
    log: KLogger,
    source: AnalysisGraph,
    inlining: LambdaInliningStats?,
    relaxations: ObjectRelaxations?,
) {
    val result = computeExactLocalCollapse(config.approximate, log, relaxations)
    val variantId = "exact-d${config.approximate.exactDepth}"
    writeLocalVariant(config, source, variantId, result, config.approximate.exactDepth, inlining)
}

internal fun AnalysisGraph.computeExactLocalCollapse(
    config: LocalApproxConfig,
    log: KLogger,
    relaxations: ObjectRelaxations? = null,
): ShapeAnalysisResult {
    val outgoing = log.phase("local-exact-outgoing") { Neighborhood.outgoing(this, relaxations) }
    var colors = initialClassColors()
    for (depth in 1..config.exactDepth) {
        colors = log.phase("local-exact-down-$depth", { "${it.second} colors" }) {
            outgoing.refine(this, colors)
        }.first
    }
    val variantId = "exact-d${config.exactDepth}"
    return log.phase("local-aggregate-$variantId", { "${it.entries.size} groups" }) {
        localQuotient(colors, variantId)
    }
}

/** Publishes only the approximate quotient; exact-WL colors are an intermediate. */
internal fun AnalysisGraph.runApproximateLocalVariant(
    config: LocalVariantConfig,
    log: KLogger,
    source: AnalysisGraph,
    inlining: LambdaInliningStats?,
    relaxations: ObjectRelaxations?,
) {
    val collapse = computeApproximateLocalCollapse(config.approximate, log, relaxations)
    writeLocalVariant(
        config,
        source,
        collapse.approximateId,
        collapse.approximate,
        config.approximate.exactDepth,
        inlining,
        collapse.stats,
    )
    log.info {
        "local-approx: ${collapse.stats.exactGroups} exact groups -> " +
            "${collapse.stats.approximateGroups} approximate groups, " +
            "${collapse.stats.candidateComparisons} kernel comparisons, " +
            "${collapse.approximate.edges.size} exact-total edges"
    }
}

/** Builds globally refined WL labels, then compares capped rooted subgraphs of exact-group representatives. */
internal fun AnalysisGraph.computeApproximateLocalCollapse(
    config: LocalApproxConfig,
    log: KLogger,
    relaxations: ObjectRelaxations? = null,
): ApproximateLocalCollapse {
    require(leafShapes.isEmpty()) { "approximate local variants need an unfolded object graph" }
    val approximateId = approximateVariantId(config)
    val refinementStarted = System.nanoTime()
    val initial = initialClassColors()
    val outgoing = log.phase("local-approx-outgoing") { Neighborhood.outgoing(this, relaxations) }
    val maxDepth = maxOf(config.exactDepth, config.iterations)
    val colors = ArrayList<IntArray>(maxDepth + 1)
    val colorCounts = IntArray(maxDepth + 1)
    colors += initial
    colorCounts[0] = classNames.size
    for (depth in 1..maxDepth) {
        val refined = log.phase("local-approx-down-$depth", { "${it.second} colors" }) {
            outgoing.refine(this, colors.last())
        }
        colors += refined.first
        colorCounts[depth] = refined.second
    }
    val refinementMillis = elapsedMillisSince(refinementStarted)
    val exactColors = colors[config.exactDepth]
    val exactColorSpace = colorCounts[config.exactDepth]

    val featuresStarted = System.nanoTime()
    val features = log.phase("local-approx-features", {
        "${it.vectors.count { vector -> vector != null }} vectors, ${it.truncated} truncated"
    }) {
        buildWlFeatureVectors(config, exactColors, exactColorSpace, colors, outgoing)
    }
    val featuresMillis = elapsedMillisSince(featuresStarted)

    val keyDegrees = outgoing.keyDegrees(exactColors)
    val matching = log.phase("local-approx-match", {
        "${it.approximateGroups} groups, ${it.comparisons} comparisons"
    }) {
        matchApproximateGroups(config, exactColors, exactColorSpace, features.vectors, keyDegrees)
    }

    val approximateStarted = System.nanoTime()
    val approximate = log.phase("local-aggregate-$approximateId", { "${it.entries.size} groups" }) {
        localQuotient(matching.approximateColors, approximateId)
    }
    val approximateAggregationMillis = elapsedMillisSince(approximateStarted)

    val stats = ApproximateLocalStats(
        config = config,
        exactGroups = features.exactGroups,
        approximateGroups = matching.approximateGroups,
        candidateComparisons = matching.comparisons,
        candidateCapReached = matching.candidateCapReached,
        truncatedVectors = features.truncated,
        maxVectorNodes = features.maxVectorNodes,
        acceptedDistanceTotal = matching.acceptedDistanceTotal,
        maxAcceptedDistance = matching.maxAcceptedDistance,
        refinementMillis = refinementMillis,
        featuresMillis = featuresMillis,
        matchingMillis = matching.elapsedMillis,
        approximateAggregationMillis = approximateAggregationMillis,
    )
    return ApproximateLocalCollapse(approximateId, approximate, stats)
}

private class WlFeatureVector(
    val keys: LongArray,
    val counts: IntArray,
    val nodeCount: Int,
    val truncated: Boolean,
) {
    val squaredNorm: Double = counts.sumOf { count -> count.toDouble() * count }
}

private class WlFeatureBuild(
    val vectors: Array<WlFeatureVector?>,
    val exactGroups: Int,
    val truncated: Int,
    val maxVectorNodes: Int,
)

/** A sparse WL graph-kernel feature map: label counts at every refinement iteration. */
private fun AnalysisGraph.buildWlFeatureVectors(
    config: LocalApproxConfig,
    exactColors: IntArray,
    exactColorSpace: Int,
    colors: List<IntArray>,
    outgoing: Neighborhood,
): WlFeatureBuild {
    val representatives = IntArray(exactColorSpace) { -1 }
    for (node in 0 until size) {
        val color = exactColors[node]
        if (representatives[color] < 0) representatives[color] = node
    }
    val vectors = arrayOfNulls<WlFeatureVector>(exactColorSpace)
    val seen = IntArray(size)
    val queue = IntArray(config.maxNeighborhoodNodes)
    val depths = IntArray(config.maxNeighborhoodNodes)
    val featureCounts = Long2IntOpenHashMap()
    val uniqueChildColors = IntOpenHashSet()
    var stamp = 0
    var exactGroups = 0
    var truncatedCount = 0
    var maxVectorNodes = 0

    for (rootColor in representatives.indices) {
        val root = representatives[rootColor]
        if (root < 0) continue
        exactGroups++
        stamp++
        if (stamp == Int.MAX_VALUE) {
            Arrays.fill(seen, 0)
            stamp = 1
        }
        featureCounts.clear()
        var head = 0
        var tail = 1
        queue[0] = root
        depths[0] = 0
        seen[root] = stamp
        var truncated = false
        while (head < tail) {
            val node = queue[head]
            val depth = depths[head]
            head++
            for (iteration in 0..config.iterations) {
                val key = featureKey(iteration, colors[iteration][node])
                featureCounts.addTo(key, 1)
            }
            if (truncated || depth == config.radius) continue
            when (outgoing.relaxationOf(node)) {
                StructuralRelaxation.CLASS_ONLY -> Unit
                StructuralRelaxation.EXACT -> {
                    for (edge in outgoing.offsets[node] until outgoing.offsets[node + 1]) {
                        val target = outgoing.targets[edge]
                        if (seen[target] == stamp) continue
                        if (tail == config.maxNeighborhoodNodes) {
                            truncated = true
                            break
                        }
                        seen[target] = stamp
                        queue[tail] = target
                        depths[tail] = depth + 1
                        tail++
                    }
                }
                StructuralRelaxation.SET_CHILDREN -> {
                    // The rooted kernel sees the same child-color set as WL
                    // refinement; exact object/edge totals are aggregated separately.
                    uniqueChildColors.clear()
                    for (edge in outgoing.offsets[node] until outgoing.offsets[node + 1]) {
                        val target = outgoing.targets[edge]
                        if (!uniqueChildColors.add(exactColors[target]) || seen[target] == stamp) continue
                        if (tail == config.maxNeighborhoodNodes) {
                            truncated = true
                            break
                        }
                        seen[target] = stamp
                        queue[tail] = target
                        depths[tail] = depth + 1
                        tail++
                    }
                }
            }
        }

        val keys = LongArray(featureCounts.size)
        var index = 0
        val iterator = featureCounts.long2IntEntrySet().iterator()
        while (iterator.hasNext()) keys[index++] = iterator.next().longKey
        Arrays.sort(keys)
        val counts = IntArray(keys.size) { featureCounts.get(keys[it]) }
        vectors[rootColor] = WlFeatureVector(keys, counts, tail, truncated)
        if (truncated) truncatedCount++
        if (tail > maxVectorNodes) maxVectorNodes = tail
    }
    return WlFeatureBuild(vectors, exactGroups, truncatedCount, maxVectorNodes)
}

private class ApproximateMatching(
    val approximateColors: IntArray,
    val approximateGroups: Int,
    val comparisons: Long,
    val candidateCapReached: Int,
    val acceptedDistanceTotal: Double,
    val maxAcceptedDistance: Double,
    val elapsedMillis: Long,
)

private fun AnalysisGraph.matchApproximateGroups(
    config: LocalApproxConfig,
    exactColors: IntArray,
    exactColorSpace: Int,
    vectors: Array<WlFeatureVector?>,
    keyDegrees: IntArray,
): ApproximateMatching {
    val started = System.nanoTime()
    val representatives = IntArray(exactColorSpace) { -1 }
    for (node in 0 until size) {
        val color = exactColors[node]
        if (representatives[color] < 0) representatives[color] = node
    }
    val orderedColors = IntArray(vectors.count { it != null })
    var fill = 0
    for (color in representatives.indices) {
        if (representatives[color] >= 0) orderedColors[fill++] = color
    }
    val comparator = IntComparator { first, second ->
        val firstNode = representatives[first]
        val secondNode = representatives[second]
        val byClass = classIndex(firstNode).compareTo(classIndex(secondNode))
        if (byClass != 0) return@IntComparator byClass
        val byDegree = keyDegrees[firstNode].compareTo(keyDegrees[secondNode])
        if (byDegree != 0) return@IntComparator byDegree
        first.compareTo(second)
    }
    IntArrays.quickSort(orderedColors, comparator)

    val clusterOfExactColor = IntArray(exactColorSpace) { -1 }
    val indexes = HashMap<Long, CandidateIndex>()
    val candidateBuffer = IntArray(config.maxCandidates)
    var clusterCount = 0
    var comparisons = 0L
    var candidateCapReached = 0
    var acceptedDistanceTotal = 0.0
    var maxAcceptedDistance = 0.0
    for (exactColor in orderedColors) {
        val root = representatives[exactColor]
        val vector = checkNotNull(vectors[exactColor])
        val key = candidateBucket(classIndex(root), vector.truncated)
        val index = indexes[key]
        var bestCenter = -1
        var bestDistance = Double.POSITIVE_INFINITY
        if (index != null) {
            val candidateCount = index.candidates(
                keyDegrees[root],
                config.degreeWindow,
                candidateBuffer,
            )
            if (candidateCount == config.maxCandidates) candidateCapReached++
            for (candidateIndex in 0 until candidateCount) {
                val candidateColor = candidateBuffer[candidateIndex]
                val distance = normalizedWlDistance(vector, checkNotNull(vectors[candidateColor]))
                comparisons++
                if (distance <= config.threshold &&
                    (distance < bestDistance ||
                        (distance == bestDistance && (bestCenter < 0 || candidateColor < bestCenter)))
                ) {
                    bestCenter = candidateColor
                    bestDistance = distance
                }
            }
        }
        if (bestCenter >= 0) {
            clusterOfExactColor[exactColor] = clusterOfExactColor[bestCenter]
            acceptedDistanceTotal += bestDistance
            if (bestDistance > maxAcceptedDistance) maxAcceptedDistance = bestDistance
        } else {
            clusterOfExactColor[exactColor] = clusterCount++
            (indexes[key] ?: CandidateIndex().also { indexes[key] = it }).add(keyDegrees[root], exactColor)
        }
    }

    val approximateColors = IntArray(size) { node ->
        val cluster = clusterOfExactColor[exactColors[node]]
        check(cluster >= 0) { "approximate matching left an uncolored node" }
        cluster
    }
    return ApproximateMatching(
        approximateColors,
        clusterCount,
        comparisons,
        candidateCapReached,
        acceptedDistanceTotal,
        maxAcceptedDistance,
        elapsedMillisSince(started),
    )
}

/** Same-class/truncation buckets and a nearest-degree bounded candidate search avoid quadratic pair matching. */
private class CandidateIndex {
    private val centersByDegree = TreeMap<Int, MutableList<Int>>()

    fun add(degree: Int, exactColor: Int) {
        centersByDegree.getOrPut(degree) { mutableListOf() }.add(exactColor)
    }

    fun candidates(degree: Int, degreeWindow: Int, output: IntArray): Int {
        var count = 0
        centersByDegree[degree]?.let { centers ->
            for (center in centers) {
                output[count++] = center
                if (count == output.size) return count
            }
        }
        var lower = centersByDegree.lowerEntry(degree)
        var upper = centersByDegree.higherEntry(degree)
        while (count < output.size && (lower != null || upper != null)) {
            val lowerDistance = if (lower == null) Long.MAX_VALUE else degree.toLong() - lower.key
            val upperDistance = if (upper == null) Long.MAX_VALUE else upper.key.toLong() - degree
            val useLower = lowerDistance <= upperDistance
            val entry = if (useLower) lower!! else upper!!
            val distance = if (useLower) lowerDistance else upperDistance
            if (distance > degreeWindow) break
            for (center in entry.value) {
                output[count++] = center
                if (count == output.size) return count
            }
            if (useLower) {
                lower = centersByDegree.lowerEntry(entry.key)
            } else {
                upper = centersByDegree.higherEntry(entry.key)
            }
        }
        return count
    }
}

private fun candidateBucket(classIndex: Int, truncated: Boolean): Long =
    (classIndex.toLong() shl 1) or if (truncated) 1L else 0L

/** sqrt(1 - normalizedKernel), a Euclidean distance between unit-normalized WL feature maps. */
private fun normalizedWlDistance(first: WlFeatureVector, second: WlFeatureVector): Double {
    var firstIndex = 0
    var secondIndex = 0
    var intersection = 0.0
    while (firstIndex < first.keys.size && secondIndex < second.keys.size) {
        val firstKey = first.keys[firstIndex]
        val secondKey = second.keys[secondIndex]
        when {
            firstKey < secondKey -> firstIndex++
            firstKey > secondKey -> secondIndex++
            else -> {
                intersection += first.counts[firstIndex].toDouble() * second.counts[secondIndex]
                firstIndex++
                secondIndex++
            }
        }
    }
    if (intersection == 0.0) return 1.0
    val cosine = (intersection / sqrt(first.squaredNorm * second.squaredNorm)).coerceIn(0.0, 1.0)
    return sqrt((1.0 - cosine).coerceAtLeast(0.0))
}

private fun featureKey(iteration: Int, color: Int): Long =
    (iteration.toLong() shl 32) or (color.toLong() and 0xFFFFFFFFL)

private fun approximateVariantId(config: LocalApproxConfig): String = buildString {
    append("approx-e")
    append(config.exactDepth)
    append("-wl")
    append(config.iterations)
    append("-r")
    append(config.radius)
    append("-t")
    append(config.threshold.toString().replace('.', 'p').replace('E', 'e'))
    append("-n")
    append(config.maxNeighborhoodNodes)
    append("-c")
    append(config.maxCandidates)
    append("-g")
    append(config.degreeWindow)
}

private fun elapsedMillisSince(started: Long): Long = (System.nanoTime() - started) / 1_000_000

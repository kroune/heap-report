package shapes.analysis.local

import shapes.graph.AnalysisGraph
import shapes.graph.ObjectGraph

/** Original-heap facts hidden by lambda inlining; displayed edges are derived paths. */
internal class LambdaInliningStats(
    val inlinedObjects: Long,
    val inlinedShallowTotal: ULong,
    val inlinedRoots: Long,
    val inlinedReferences: Long,
    val derivedReferences: Long,
)

internal class LambdaInlinedGraph(
    val graph: ObjectGraph,
    val stats: LambdaInliningStats,
)

/**
 * Removes lambda objects and forwards their referrers to the lambda's captured
 * targets. Cycles and excessively branching lambda DAGs stay as opaque nodes. Nothing is
 * inferred about behavior: this is a presentation transform for allocation
 * shape, with original facts retained in [LambdaInliningStats].
 */
internal fun inlineLambdaGraph(source: AnalysisGraph): LambdaInlinedGraph {
    require(source.leafShapes.isEmpty()) { "lambda inlining needs an unfolded graph" }
    val candidate = BooleanArray(source.size) { objectId ->
        isLambdaClass(source.className(objectId).name)
    }
    val terminalByLambda = arrayOfNulls<IntArray>(source.size)
    val failed = BooleanArray(source.size)
    val resolving = BooleanArray(source.size)
    val frames = InlineFrames(source.size)
    var memoizedTerminals = 0L

    fun resolve(root: Int): IntArray? {
        terminalByLambda[root]?.let { return it }
        if (failed[root]) return null
        frames.reset()
        frames.push(root)
        resolving[root] = true
        while (frames.depth > 0) {
            val frame = frames.depth - 1
            val objectId = frames.objects[frame]
            val referenceCount = source.referenceCount(objectId)
            if (frames.nextReference[frame] < referenceCount) {
                val target = source.referenceAt(objectId, frames.nextReference[frame]++)
                if (!candidate[target]) {
                    if (frames.results(frame).size == MAX_INLINE_TERMINALS_PER_LAMBDA) {
                        frames.clearResolving(resolving)
                        failed[root] = true
                        return null
                    }
                    frames.results(frame).add(target)
                } else if (failed[target]) {
                    frames.clearResolving(resolving)
                    failed[root] = true
                    return null
                } else {
                    val resolved = terminalByLambda[target]
                    when {
                        resolved != null -> {
                            if (frames.results(frame).size + resolved.size > MAX_INLINE_TERMINALS_PER_LAMBDA) {
                                frames.clearResolving(resolving)
                                failed[root] = true
                                return null
                            }
                            frames.results(frame).addAll(resolved.asList())
                        }
                        resolving[target] -> {
                            frames.clearResolving(resolving)
                            failed[root] = true
                            return null
                        }
                        else -> {
                            frames.push(target)
                            resolving[target] = true
                        }
                    }
                }
                continue
            }

            val result = frames.results(frame).toIntArray()
            memoizedTerminals += result.size
            if (memoizedTerminals > MAX_INLINE_TERMINALS_TOTAL) {
                frames.clearResolving(resolving)
                failed[root] = true
                return null
            }
            terminalByLambda[objectId] = result
            resolving[objectId] = false
            frames.depth--
            if (frames.depth > 0) frames.results(frames.depth - 1).addAll(result.asList())
        }
        return terminalByLambda[root]
    }

    for (objectId in 0 until source.size) {
        if (candidate[objectId]) resolve(objectId)
    }

    val removed = BooleanArray(source.size) { candidate[it] && !failed[it] }
    val newIdOf = IntArray(source.size) { -1 }
    var visibleCount = 0
    var inlinedShallow = 0UL
    for (objectId in 0 until source.size) {
        if (removed[objectId]) {
            inlinedShallow += source.shallowSize(objectId)
        } else {
            newIdOf[objectId] = visibleCount++
        }
    }

    var inlinedReferences = 0L
    for (objectId in 0 until source.size) {
        val range = source.referenceRange(objectId)
        for (flat in range.start until range.end) {
            if (removed[objectId] || removed[source.referenceAtFlat(flat)]) inlinedReferences++
        }
    }

    val builder = ObjectGraph.Builder(visibleCount)
    for (className in source.classNames) builder.classIndex(className)
    var derivedReferences = 0L
    for (objectId in 0 until source.size) {
        if (removed[objectId]) continue
        val references = ArrayList<Int>()
        val range = source.referenceRange(objectId)
        for (flat in range.start until range.end) {
            val target = source.referenceAtFlat(flat)
            if (!removed[target]) {
                references += newIdOf[target]
                continue
            }
            val terminals = checkNotNull(terminalByLambda[target]) {
                "unresolved lambda ${source.className(target)}"
            }
            for (terminal in terminals) {
                check(newIdOf[terminal] >= 0) { "inline path escaped the visible graph" }
                references += newIdOf[terminal]
                derivedReferences++
            }
        }
        builder.addObject(source.classIndex(objectId), source.shallowSize(objectId), references.toIntArray())
    }
    val roots = ArrayList<Int>()
    var inlinedRoots = 0L
    for (root in source.roots) {
        if (removed[root]) inlinedRoots++ else roots += newIdOf[root]
    }
    val graph = builder.build(roots.toIntArray())
    val stats = LambdaInliningStats(
        inlinedObjects = (source.size - visibleCount).toLong(),
        inlinedShallowTotal = inlinedShallow,
        inlinedRoots = inlinedRoots,
        inlinedReferences = inlinedReferences,
        derivedReferences = derivedReferences,
    )
    check(graph.totalEdgeCount + inlinedReferences - derivedReferences == source.totalEdgeCount) {
        "lambda inlining reference accounting failed"
    }
    return LambdaInlinedGraph(graph, stats)
}

private fun isLambdaClass(name: String): Boolean =
    "\$\$Lambda+" in name || JVM_LAMBDA.matches(name) || KOTLIN_LAMBDA.matches(name)

// HotSpot hidden classes carry a /0x... suffix in the dump, normalized to .0x... by the reader.
private val JVM_LAMBDA =
    Regex(".*" + Regex.escape("\$\$Lambda\$") + "\\d+(?:[./]0x[0-9a-fA-F]+)?$")
private val KOTLIN_LAMBDA = Regex(".*\\$[^$]+\\$\\d+(?:\\$\\d+)*$")

// Derived paths are a presentation aid, not a reason to exhaust the heap on a branching lambda DAG.
private const val MAX_INLINE_TERMINALS_PER_LAMBDA = 10_000
private const val MAX_INLINE_TERMINALS_TOTAL = 5_000_000

/** Reused iterative DFS state; terminal paths are memoized per completed lambda. */
private class InlineFrames(val capacity: Int) {
    var objects = IntArray(64)
    var nextReference = IntArray(64)
    private var resultRows = arrayOfNulls<MutableList<Int>>(64)
    var depth = 0

    fun reset() {
        depth = 0
    }

    fun push(objectId: Int) {
        if (depth == objects.size) {
            objects = objects.copyOf(depth * 2)
            nextReference = nextReference.copyOf(depth * 2)
            resultRows = resultRows.copyOf(depth * 2)
        }
        objects[depth] = objectId
        nextReference[depth] = 0
        resultRows[depth] = null
        depth++
    }

    fun results(frame: Int): MutableList<Int> =
        resultRows[frame] ?: ArrayList<Int>().also { resultRows[frame] = it }

    fun clearResolving(resolving: BooleanArray) {
        for (index in 0 until depth) resolving[objects[index]] = false
        reset()
    }
}

package shapes.hprof

import it.unimi.dsi.fastutil.ints.IntArrayList
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import shapes.graph.LeafShapeAggregate
import shapes.hprof.ObjectReferences.Companion.EXTRA_FLAG
import shapes.hprof.ObjectReferences.Companion.PROJ_FLAG
import shapes.hprof.ObjectReferences.Companion.TARGET_MASK
import shapes.phase
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray

private val logger = KotlinLogging.logger {}

/** Which objects of the dump become the analysis graph. */
sealed interface Selection {
    /**
     * Every live non-class object. With [foldLeaves], objects without
     * structural references collapse into per-class leaf aggregates instead
     * of becoming nodes.
     */
    class WholeHeap(val foldLeaves: Boolean = true) : Selection

    /**
     * The reachable closure of a class's live instances, which become the
     * analysis roots. Roots may be leaves, so nothing folds.
     */
    class ClassClosure(val className: String) : Selection
}

/**
 * Stage 3 of extraction: GC-root liveness with the class-statics fixpoint,
 * scope marking, leaf folding and compaction to the dense analysis graph.
 * Takes ownership of the receiver.
 */
fun ObjectReferences.select(selection: Selection, log: KLogger = logger): HeapGraph =
    log.phase(
        "select",
        { "${it.nodeCount} nodes, ${it.totalEdgeCount} edges, ${it.leafShapes.size} leaf shapes, ${it.totalObjectCount} objects" },
    ) { ObjectSelector(this, selection, log)() }

internal class ObjectSelector(
    private val references: ObjectReferences,
    selection: Selection,
    private val log: KLogger,
    private val parallelism: Int = 0,
) {
    init {
        require(parallelism >= 0)
    }
    private val objectCount = references.objectCount
    private val classBase = references.classTargetBase
    private val offsets = references.offsets
    private val targets = references.targets
    private val graphClasses = references.graphClasses
    private val foldLeaves = (selection as? Selection.WholeHeap)?.foldLeaves ?: false
    private val scopeClassName = (selection as? Selection.ClassClosure)?.className

    operator fun invoke(): HeapGraph {
        val markScope = scopeClassName == null
        log.phase("live", { "$it objects" }) { markLive(markScope) }
        val scopeRoots = selectScope()
        val leafState = foldLeafStats()
        val graph = compact(leafState, scopeRoots)
        references.metaArena.close()
        return graph
    }

    // ------------------------------------------------------------------ liveness

    internal fun markLive(markScope: Boolean): Long {
        val workers = if (parallelism > 0) parallelism else Runtime.getRuntime().availableProcessors()
        if (workers <= 1 || parallelism == 0 && objectCount < MIN_PARALLEL_OBJECTS) {
            return markLiveSerial(markScope)
        }
        return ParallelLiveness(references, markScope, workers).markLive()
    }

    private fun markLiveSerial(markScope: Boolean): Long {
        val classStore = references.classes
        val classLive = BooleanArray(classStore.size)
        val graphClassFired = BooleanArray(graphClasses.size + 1)
        val storeClassesByGraph = graphClasses.storeClassesByGraphClass
        val staticTargets = references.classStatics

        val queue = IntRingQueue()
        var liveCount = 0L

        fun fireClass(storeIndex: Int) {
            var cursor = storeIndex
            while (cursor >= 0 && !classLive[cursor]) {
                classLive[cursor] = true
                for (target in staticTargets[cursor]) {
                    if (target >= classBase) {
                        fireClass(target - classBase)
                    } else if (references.markLive(target, markScope)) {
                        liveCount++
                        queue.push(target)
                    }
                }
                cursor = classStore[cursor].superIndex
            }
        }

        fun fireGraphClass(graphIndex: Int) {
            if (graphClassFired[graphIndex]) return
            graphClassFired[graphIndex] = true
            for (storeIndex in storeClassesByGraph[graphIndex]) fireClass(storeIndex)
        }

        for (target in references.roots) {
            if (target >= classBase) {
                fireClass(target - classBase)
            } else if (references.markLive(target, markScope)) {
                liveCount++
                queue.push(target)
            }
        }

        while (!queue.isEmpty) {
            val node = queue.pop()
            fireGraphClass(references.classIndexOf(node))
            val rowStart = references.rowStart(node)
            val rowEnd = references.rowEnd(node)
            for (flat in rowStart until rowEnd) {
                val raw = references.targetAt(flat) and TARGET_MASK
                if (raw >= classBase) {
                    fireClass(raw - classBase)
                } else if (references.markLive(raw, markScope)) {
                    liveCount++
                    queue.push(raw)
                }
            }
        }
        return liveCount
    }

    // ------------------------------------------------------------------ scope

    /** Marks the SCOPE flag; returns scope roots (dense ids). */
    internal fun selectScope(): IntArray {
        if (scopeClassName == null) {
            // Whole-heap scope roots: GC-root targets plus class statics —
            // exactly the objects the liveness walk was seeded with. They
            // seed the analyzer's observability cascade and the per-shape
            // root counts.
            val seeds = IntArrayList()
            fun addSeed(denseId: Int) {
                val flags = references.flagsOf(denseId)
                if (flags and ObjectFlags.LIVE == 0 || flags and ObjectFlags.EXCLUDED != 0 ||
                    flags and ObjectFlags.ROOT_SEED != 0
                ) return
                references.setFlag(denseId, ObjectFlags.ROOT_SEED)
                seeds.add(denseId)
            }
            for (target in references.roots) if (target < classBase) addSeed(target)
            for (retained in references.classStatics) {
                for (target in retained) if (target < classBase) addSeed(target)
            }
            return seeds.toIntArray()
        }

        val scopeGraphClass = graphClasses.indexOf(scopeClassName)
        require(scopeGraphClass >= 0) { "class not found in heap: $scopeClassName" }

        val queue = IntRingQueue()
        val roots = IntArrayList()
        for (denseId in 0 until objectCount) {
            if (references.classIndexOf(denseId) != scopeGraphClass) continue
            val flags = references.flagsOf(denseId)
            if (flags and ObjectFlags.LIVE == 0 || flags and ObjectFlags.EXCLUDED != 0) continue
            roots.add(denseId)
            if (flags and ObjectFlags.SCOPE == 0) {
                references.setFlag(denseId, ObjectFlags.SCOPE)
                queue.push(denseId)
            }
        }
        require(roots.isNotEmpty()) { "no live instances of $scopeClassName" }

        while (!queue.isEmpty) {
            val node = queue.pop()
            val rowStart = references.rowStart(node)
            val rowEnd = references.rowEnd(node)
            for (flat in rowStart until rowEnd) {
                val encoded = references.targetAt(flat)
                // Scope follows structural edges plus projection-dropped ones:
                // membership is decided on filtered but unprojected references.
                if (encoded and EXTRA_FLAG != 0 && encoded and PROJ_FLAG == 0) continue
                val raw = encoded and TARGET_MASK
                if (raw >= classBase) continue
                val flags = references.flagsOf(raw)
                if (flags and ObjectFlags.EXCLUDED != 0 || flags and ObjectFlags.SCOPE != 0) continue
                references.setFlag(raw, ObjectFlags.SCOPE)
                queue.push(raw)
            }
        }
        return roots.toIntArray()
    }

    // ------------------------------------------------------------------ leaf folding

    private class LeafFoldState(
        val sortedShallowPairs: LongArray,
        val leafOrdinalByClass: IntArray,
        val leafShapes: ArrayList<LeafShapeStats>,
        var foldedObjects: Long,
        val keptBits: LongArray,
    )

    private fun foldLeafStats(): LeafFoldState {
        val pairs = references.shallowOverrides.toSortedPairs()
        val keptBits = LongArray((objectCount + 63) ushr 6)
        val leafOrdinalByClass = IntArray(graphClasses.size + 1) { -1 }
        val leafShapes = ArrayList<LeafShapeStats>()
        var foldedObjects = 0L
        var pairCursor = 0
        for (denseId in 0 until objectCount) {
            val flags = references.flagsOf(denseId)
            val folded = foldLeaves && flags and ObjectFlags.LEAF != 0
            if (flags and ObjectFlags.SCOPE != 0 && !folded) {
                keptBits[denseId ushr 6] = keptBits[denseId ushr 6] or (1L shl (denseId and 63))
            }
            if (!foldLeaves) continue
            while (pairCursor < pairs.size && (pairs[pairCursor] ushr 32).toInt() < denseId) {
                pairCursor++
            }
            if (flags and ObjectFlags.SCOPE == 0 || flags and ObjectFlags.LEAF == 0) continue
            val graphClass = references.classIndexOf(denseId)
            var ordinal = leafOrdinalByClass[graphClass]
            if (ordinal < 0) {
                ordinal = leafShapes.size
                leafOrdinalByClass[graphClass] = ordinal
                leafShapes.add(LeafShapeStats(graphClass))
            }
            val shallow =
                if (pairCursor < pairs.size && (pairs[pairCursor] ushr 32).toInt() == denseId) {
                    pairs[pairCursor] and 0xFFFFFFFFL
                } else {
                    graphClasses.shallowSizes[graphClass]
                }
            leafShapes[ordinal].add(shallow)
            foldedObjects++
        }
        return LeafFoldState(pairs, leafOrdinalByClass, leafShapes, foldedObjects, keptBits)
    }

    // ------------------------------------------------------------------ compaction

    private class CompactionResult(
        val offsets: MemorySegment,
        val targets: MemorySegment,
        val shallowOverrides: LongArray,
        val shallowOverrideCount: Int,
        val totalEdgeCount: Long,
        val foldedLeafEdges: Long,
        val strippedExcluded: Long,
    )

    private fun compact(leafState: LeafFoldState, scopeRoots: IntArray): HeapGraph {
        // Rank structure over kept objects for target renumbering.
        val keptBits = leafState.keptBits
        val wordCount = keptBits.size
        val rankPrefix = IntArray(wordCount + 1)
        var running = 0
        for (word in 0 until wordCount) {
            rankPrefix[word] = running
            running += java.lang.Long.bitCount(keptBits[word])
        }
        rankPrefix[wordCount] = running
        val nodeCount = running

        val newClassIdx = references.graphArena.allocate(maxOf(nodeCount.toLong(), 1) shl 1)
        val result = compactSerial(leafState, keptBits, rankPrefix, nodeCount, newClassIdx)
        log.info {
            "compact: $nodeCount nodes, ${result.totalEdgeCount} edges " +
                "(${result.foldedLeafEdges} to leaves, ${result.strippedExcluded} stripped)"
        }

        // Leaf-folded root objects are not nodes; they drop out of the root
        // id list (their fold aggregates keep rootCount separately).
        val rootIdList = IntArrayList(scopeRoots.size)
        for (root in scopeRoots) {
            if (keptBits[root ushr 6] and (1L shl (root and 63)) != 0L) {
                rootIdList.add(rankOf(keptBits, rankPrefix, root))
            }
        }

        return HeapGraph(
            arena = references.graphArena,
            nodeCount = nodeCount,
            classNames = graphClasses.names,
            offsets = result.offsets,
            targets = result.targets,
            classIndices = newClassIdx,
            classShallowSizes = graphClasses.shallowSizes,
            instanceShallowOverrides = graphClasses.instanceShallowOverrides,
            shallowOverrides = result.shallowOverrides,
            shallowOverrideCount = result.shallowOverrideCount,
            leafShapes = leafState.leafShapes.map { stats ->
                LeafShapeAggregate(
                    classIndex = stats.classIndex,
                    instanceCount = stats.instanceCount,
                    shallowTotal = stats.shallowTotal.toULong(),
                    shallowMin = stats.shallowMin.toULong(),
                    shallowMax = stats.shallowMax.toULong(),
                    rootCount = stats.rootCount,
                )
            },
            roots = rootIdList.toIntArray(),
            totalObjectCount = nodeCount.toLong() + leafState.foldedObjects,
            totalEdgeCount = result.totalEdgeCount,
            sourceObjectCount = objectCount.toLong(),
        )
    }

    private fun compactSerial(
        leafState: LeafFoldState,
        keptBits: LongArray,
        rankPrefix: IntArray,
        nodeCount: Int,
        newClassIdx: MemorySegment,
    ): CompactionResult {
        val pairs = leafState.sortedShallowPairs
        var pairCursor = 0
        var overrideCount = 0
        var writeCursor = 0L
        var newId = 0
        var strippedExcluded = 0L
        var foldedLeafEdges = 0L

        for (denseId in 0 until objectCount) {
            while (pairCursor < pairs.size && (pairs[pairCursor] ushr 32).toInt() < denseId) {
                pairCursor++
            }
            if (keptBits[denseId ushr 6] and (1L shl (denseId and 63)) == 0L) continue
            val rowStart = references.rowStart(denseId)
            val rowEnd = references.rowEnd(denseId)
            offsets.set(U32, newId.toLong() shl 2, writeCursor.toInt())

            val graphClass = references.classIndexOf(denseId)
            newClassIdx.set(ValueLayout.JAVA_SHORT_UNALIGNED, newId.toLong() shl 1, graphClass.toShort())
            if (pairCursor < pairs.size && (pairs[pairCursor] ushr 32).toInt() == denseId) {
                pairs[overrideCount++] =
                    (newId.toLong() shl 32) or (pairs[pairCursor] and 0xFFFFFFFFL)
            }

            for (flat in rowStart until rowEnd) {
                val encoded = references.targetAt(flat)
                if (encoded and EXTRA_FLAG != 0) continue
                val raw = encoded and TARGET_MASK
                check(raw < classBase) { "main edge to class object escaped extras" }
                val targetFlags = references.flagsOf(raw)
                if (targetFlags and ObjectFlags.EXCLUDED != 0) {
                    strippedExcluded++
                    continue
                }
                check(targetFlags and ObjectFlags.SCOPE != 0) {
                    "edge from kept $denseId to out-of-scope $raw"
                }
                val value = if (foldLeaves && targetFlags and ObjectFlags.LEAF != 0) {
                    foldedLeafEdges++
                    HeapGraph.leafTarget(leafState.leafOrdinalByClass[references.classIndexOf(raw)])
                } else {
                    rankOf(keptBits, rankPrefix, raw)
                }
                targets.set(U32, writeCursor shl 2, value)
                writeCursor++
            }
            newId++
        }
        offsets.set(U32, newId.toLong() shl 2, writeCursor.toInt())
        check(newId == nodeCount)
        return CompactionResult(
            offsets = offsets,
            targets = targets,
            shallowOverrides = pairs,
            shallowOverrideCount = overrideCount,
            totalEdgeCount = writeCursor,
            foldedLeafEdges = foldedLeafEdges,
            strippedExcluded = strippedExcluded,
        )
    }

    private fun rankOf(keptBits: LongArray, rankPrefix: IntArray, denseId: Int): Int {
        val word = denseId ushr 6
        val mask = (1L shl (denseId and 63)) - 1
        return rankPrefix[word] + java.lang.Long.bitCount(keptBits[word] and mask)
    }

    private companion object {
        private val U32 = ValueLayout.JAVA_INT_UNALIGNED
        private const val MIN_PARALLEL_OBJECTS = 16 * 1024
    }
}

private class ParallelLiveness(
    private val references: ObjectReferences,
    private val markScope: Boolean,
    workerCount: Int,
) {
    private val classBase = references.classTargetBase
    private val classStore = references.classes
    private val graphClasses = references.graphClasses
    private val staticTargets = references.classStatics
    private val liveBits = AtomicLongArray((references.objectCount + 63) ushr 6)
    private val classLive = AtomicIntegerArray(classStore.size)
    private val graphClassFired = AtomicIntegerArray(graphClasses.size + 1)
    private val blockPool = FrontierBlockPool()
    private val workers = Array(workerCount) { Worker() }

    fun markLive(): Long {
        for (target in references.roots) workers[0].fireReference(target)

        var frontier = drainFrontier()
        val executor = Executors.newFixedThreadPool(workers.size)
        try {
            while (frontier.size > 0) {
                for (worker in workers) worker.frontier = frontier
                val results = executor.invokeAll(workers.asList())
                for (result in results) result.get()

                val completed = frontier
                frontier = drainFrontier()
                blockPool.recycle(completed.blocks)
            }
        } finally {
            executor.shutdownNow()
        }
        return workers.sumOf { it.liveCount }
    }

    private fun drainFrontier(): ParallelFrontier {
        val blocks = ArrayList<IntArray>()
        val ends = IntArrayList()
        var total = 0
        for (worker in workers) total = worker.output.drainTo(blocks, ends, total)
        return ParallelFrontier(blocks.toTypedArray(), ends.toIntArray())
    }

    private fun claimLive(denseId: Int): Boolean {
        val wordIndex = denseId ushr 6
        val mask = 1L shl (denseId and 63)
        var current = liveBits.get(wordIndex)
        while (current and mask == 0L) {
            if (liveBits.compareAndSet(wordIndex, current, current or mask)) return true
            current = liveBits.get(wordIndex)
        }
        return false
    }

    private inner class Worker : Callable<Unit> {
        val output = IntBlockBuilder(blockPool)
        var liveCount = 0L
        lateinit var frontier: ParallelFrontier

        override fun call() {
            while (true) {
                val start = frontier.nextBatch.getAndAdd(BATCH_SIZE)
                if (start >= frontier.size) return
                processRange(start, minOf(start + BATCH_SIZE, frontier.size))
            }
        }

        private fun processRange(start: Int, end: Int) {
            var flat = start
            var blockIndex = frontier.blockIndex(flat)
            while (flat < end) {
                val blockStart = if (blockIndex == 0) 0 else frontier.ends[blockIndex - 1]
                val block = frontier.blocks[blockIndex]
                val count = minOf(end - flat, frontier.ends[blockIndex] - flat)
                val offset = flat - blockStart
                for (index in offset until offset + count) processNode(block[index])
                flat += count
                blockIndex++
            }
        }

        private fun processNode(node: Int) {
            fireGraphClass(references.classIndexOf(node))
            val rowStart = references.rowStart(node)
            val rowEnd = references.rowEnd(node)
            for (flat in rowStart until rowEnd) {
                fireReference(references.targetAt(flat) and TARGET_MASK)
            }
        }

        fun fireReference(target: Int) {
            if (target >= classBase) {
                fireClass(target - classBase)
            } else if (claimLive(target)) {
                references.markClaimedLive(target, markScope)
                output.push(target)
                liveCount++
            }
        }

        private fun fireGraphClass(graphIndex: Int) {
            if (graphClassFired.get(graphIndex) != 0) return
            if (!graphClassFired.compareAndSet(graphIndex, 0, 1)) return
            for (storeIndex in graphClasses.storeClassesByGraphClass[graphIndex]) fireClass(storeIndex)
        }

        private fun fireClass(storeIndex: Int) {
            var cursor = storeIndex
            while (cursor >= 0) {
                if (classLive.get(cursor) != 0) return
                if (!classLive.compareAndSet(cursor, 0, 1)) return
                for (target in staticTargets[cursor]) fireReference(target)
                cursor = classStore[cursor].superIndex
            }
        }
    }

    private companion object {
        private const val BATCH_SIZE = 1024
    }
}

private class ParallelFrontier(
    val blocks: Array<IntArray>,
    val ends: IntArray,
) {
    val size = ends.lastOrNull() ?: 0
    val nextBatch = AtomicInteger()

    fun blockIndex(flat: Int): Int {
        var low = 0
        var high = ends.lastIndex
        while (low < high) {
            val middle = (low + high) ushr 1
            if (flat < ends[middle]) high = middle else low = middle + 1
        }
        return low
    }
}

private class IntBlockBuilder(private val pool: FrontierBlockPool) {
    private val blocks = ArrayList<IntArray>()
    private val sizes = IntArrayList()

    fun push(value: Int) {
        if (blocks.isEmpty() || sizes.getInt(sizes.lastIndex) == FRONTIER_BLOCK_SIZE) {
            blocks.add(pool.acquire())
            sizes.add(0)
        }
        val blockIndex = blocks.lastIndex
        val offset = sizes.getInt(blockIndex)
        blocks[blockIndex][offset] = value
        sizes[blockIndex] = offset + 1
    }

    fun drainTo(destination: ArrayList<IntArray>, ends: IntArrayList, totalStart: Int): Int {
        var total = totalStart
        for (index in blocks.indices) {
            destination.add(blocks[index])
            total += sizes.getInt(index)
            ends.add(total)
        }
        blocks.clear()
        sizes.clear()
        return total
    }
}

private class FrontierBlockPool {
    private val freeBlocks = ArrayDeque<IntArray>()

    fun acquire(): IntArray = synchronized(freeBlocks) {
        freeBlocks.removeFirstOrNull()
    } ?: IntArray(FRONTIER_BLOCK_SIZE)

    fun recycle(blocks: Array<IntArray>) {
        synchronized(freeBlocks) {
            for (block in blocks) freeBlocks.addLast(block)
        }
    }
}

private const val FRONTIER_BLOCK_SIZE = 16 * 1024

/** Unbounded int FIFO over recycled 1 Mi-entry blocks. */
internal class IntRingQueue {
    private val blocks = ArrayDeque<IntArray>()
    private val freeBlocks = ArrayDeque<IntArray>()
    private var headIndex = 0
    private var tailIndex = BLOCK_SIZE
    private var size = 0L

    val isEmpty: Boolean
        get() = size == 0L

    fun push(value: Int) {
        if (blocks.isEmpty() || tailIndex == BLOCK_SIZE) {
            blocks.addLast(freeBlocks.removeFirstOrNull() ?: IntArray(BLOCK_SIZE))
            tailIndex = 0
        }
        blocks.last()[tailIndex++] = value
        size++
    }

    fun pop(): Int {
        val block = blocks.first()
        val value = block[headIndex++]
        size--
        if (headIndex == BLOCK_SIZE) {
            blocks.removeFirst()
            freeBlocks.addLast(block)
            headIndex = 0
            if (blocks.isEmpty()) tailIndex = BLOCK_SIZE
        } else if (size == 0L && blocks.size == 1) {
            // keep the single block; reset cursors so capacity is reused
            headIndex = 0
            tailIndex = 0
        }
        return value
    }

    private companion object {
        const val BLOCK_SIZE = 1 shl 20
    }
}

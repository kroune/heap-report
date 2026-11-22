package shapes.graph

import shapes.graph.storage.CompactULongArray
import shapes.graph.storage.ReferencesList
import shapes.graph.storage.ReferencesRange
import java.util.BitSet
import java.util.Collections

/**
 * Compact in-memory object graph with dense, zero-based object ids and
 * outbound references; used by tests and synthetic demos (real dumps go
 * through [shapes.hprof.HeapGraph]).
 *
 * Parallel references are meaningful and preserved. Flat row access is exposed
 * through [AnalysisGraph.referenceRange] while the packed storage stays encapsulated.
 */
class ObjectGraph internal constructor(
    override val classNames: List<ClassName>,
    @PublishedApi internal val classIndices: CharArray,
    @PublishedApi internal val shallowSizes: CompactULongArray,
    @PublishedApi internal val references: ReferencesList,
    override val roots: IntArray = IntArray(0),
) : AnalysisGraph {
    override val size: Int
        get() = shallowSizes.size

    val referenceCount: Int
        get() = references.referenceCount

    override val totalObjectCount: Long
        get() = size.toLong()

    override val totalEdgeCount: Long
        get() = references.referenceCount.toLong()

    override val sourceObjectCount: Long
        get() = size.toLong()

    override val leafShapes: List<LeafShapeAggregate>
        get() = emptyList()

    init {
        require(classNames.size <= MAX_CLASS_COUNT) {
            "class table exceeds $MAX_CLASS_COUNT entries"
        }
        require(classIndices.size == size) {
            "class index count does not match object count"
        }
    }

    override fun className(objectId: Int): ClassName = classNames[classIndices[objectId].code]

    override fun classIndex(objectId: Int): Int = classIndices[objectId].code

    override fun shallowSize(objectId: Int): ULong = shallowSizes[objectId]

    override fun referenceRange(objectId: Int): ReferencesRange = references[objectId]

    override fun referenceAtFlat(flatReferenceIndex: Int): Int =
        references.getReferenceAtFlat(flatReferenceIndex)

    override fun referenceCount(objectId: Int): Int = references[objectId].size

    override fun referenceAt(objectId: Int, referenceIndex: Int): Int =
        references.getReference(references[objectId], referenceIndex)

    /**
     * The reachable closure of [roots] as a graph of its own: objects keep
     * their relative order and class indices, references are renumbered, and
     * [roots] become the analysis roots (duplicates count twice, as given).
     */
    fun select(roots: IntArray): ObjectGraph {
        val reachable = BitSet(size)
        val pending = IntArray(size)
        var head = 0
        var tail = 0
        for (rootId in roots) {
            if (!reachable.get(rootId)) {
                reachable.set(rootId)
                pending[tail++] = rootId
            }
        }
        while (head < tail) {
            val sourceId = pending[head++]
            for (referenceIndex in 0 until referenceCount(sourceId)) {
                val targetId = referenceAt(sourceId, referenceIndex)
                if (targetId >= 0 && !reachable.get(targetId)) {
                    reachable.set(targetId)
                    pending[tail++] = targetId
                }
            }
        }

        val newIdOf = IntArray(size) { -1 }
        var nextId = 0
        for (objectId in 0 until size) {
            if (reachable.get(objectId)) newIdOf[objectId] = nextId++
        }
        val builder = Builder(expectedObjectCount = nextId)
        for (className in classNames) builder.classIndex(className)
        for (objectId in 0 until size) {
            if (newIdOf[objectId] < 0) continue
            val renumbered = IntArray(referenceCount(objectId)) { referenceIndex ->
                newIdOf[referenceAt(objectId, referenceIndex)]
            }
            builder.addObject(classIndex(objectId), shallowSize(objectId), renumbered)
        }
        return builder.build(roots = IntArray(roots.size) { newIdOf[roots[it]] })
    }

    class Builder(expectedObjectCount: Int = 0) {
        init {
            require(expectedObjectCount >= 0) { "negative expected object count" }
        }

        private val classNames = ArrayList<ClassName>()
        private val classIndicesByName = HashMap<ClassName, Int>()
        private var objectClasses = CharArray(expectedObjectCount)
        private var objectCount = 0
        private val shallowSizes = CompactULongArray(expectedObjectCount)
        private val references = ReferencesList(expectedObjectCount, 0)

        /** Registers a class once and returns its stable class-table index. */
        fun classIndex(className: ClassName): Int = classIndicesByName.getOrPut(className) {
            check(classNames.size < MAX_CLASS_COUNT) {
                "class table exceeds $MAX_CLASS_COUNT entries"
            }
            classNames.add(className)
            classNames.size - 1
        }

        fun addObject(
            className: ClassName,
            shallowSize: ULong,
            references: IntArray = IntArray(0),
        ): Int = addObject(classIndex(className), shallowSize, references)

        /** Hot-path insertion for inputs that already resolved the class-table index. */
        fun addObject(
            classIndex: Int,
            shallowSize: ULong,
            references: IntArray = IntArray(0),
        ): Int {
            require(classIndex in classNames.indices) { "unregistered class index $classIndex" }
            ensureObjectCapacity()

            objectClasses[objectCount] = classIndex.toChar()
            shallowSizes.add(shallowSize)
            this.references.add(references)
            return objectCount++
        }

        private fun ensureObjectCapacity() {
            if (objectCount < objectClasses.size) return
            val grownCapacity = (objectClasses.size * 2).coerceAtLeast(objectCount + 1)
            objectClasses = objectClasses.copyOf(grownCapacity)
        }

        fun build(roots: IntArray = IntArray(0)): ObjectGraph {
            references.markImmutable()
            shallowSizes.markImmutable()
            return ObjectGraph(
                classNames = Collections.unmodifiableList(classNames.toList()),
                classIndices = if (objectClasses.size == objectCount) {
                    objectClasses
                } else {
                    objectClasses.copyOf(objectCount)
                },
                shallowSizes = shallowSizes,
                references = references,
                roots = roots,
            )
        }
    }

    companion object {
        private const val MAX_CLASS_COUNT = 65_535

        /** Direct construction from per-object arrays for tests and small synthetic inputs. */
        fun of(
            classes: Array<ClassName>,
            shallow: ULongArray,
            refs: Array<IntArray>,
            roots: IntArray = IntArray(0),
        ): ObjectGraph {
            val builder = Builder(expectedObjectCount = classes.size)
            for (objectId in classes.indices) {
                builder.addObject(classes[objectId], shallow[objectId], refs[objectId])
            }
            return builder.build(roots)
        }
    }
}

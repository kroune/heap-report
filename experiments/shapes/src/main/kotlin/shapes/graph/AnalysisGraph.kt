package shapes.graph

import shapes.graph.storage.ReferencesRange

/** Aggregates of one folded leaf class, pre-collapsed during extraction. */
class LeafShapeAggregate(
    val classIndex: Int,
    val instanceCount: Long,
    val shallowTotal: ULong,
    val shallowMin: ULong,
    val shallowMax: ULong,
    val rootCount: Long,
)

/**
 * Graph contract consumed by shape analysis. Every node is in scope: a graph
 * is already narrowed to the objects to analyze before analysis starts (see
 * `ObjectReferences.select` for dumps and `ObjectGraph.select` in memory).
 * Node ids are dense `[0, size)`.
 * A negative reference target `-(ordinal + 1)` denotes a folded leaf class
 * described by the [leafShapes] entry at that ordinal; graphs without folding never produce
 * negative targets and expose an empty [leafShapes] list.
 */
interface AnalysisGraph {
    val size: Int

    /** Analysis roots: object ids counted per shape as `rootCount` and in the roots histogram. */
    val roots: IntArray

    /** Object count of the originating heap (diagnostics only). */
    val sourceObjectCount: Long

    /** All selected objects: nodes plus folded leaf instances. */
    val totalObjectCount: Long

    val totalEdgeCount: Long

    val classNames: List<ClassName>

    val leafShapes: List<LeafShapeAggregate>

    fun classIndex(objectId: Int): Int

    fun className(objectId: Int): ClassName

    fun shallowSize(objectId: Int): ULong

    fun referenceCount(objectId: Int): Int

    fun referenceAt(objectId: Int, referenceIndex: Int): Int

    /** Flat bounds of an object's outbound row; an empty row has `start == end`. */
    fun referenceRange(objectId: Int): ReferencesRange

    /** Target at a flat index in [referenceRange], including negative folded-leaf targets. */
    fun referenceAtFlat(flatReferenceIndex: Int): Int
}

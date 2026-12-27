package shapes.analysis

import shapes.graph.ClassName

enum class ShapeKind {
    LEAF,
    NODE,
    SCC,
}

data class SccMemberConnection(
    val targetMemberIndex: Int,
    val multiplicity: Int,
)

/**
 * One rendered SCC member group: [memberCount] structurally indistinguishable
 * members (same class, same connections). [internalConnections] target other
 * group indices and hold per-member multiplicities.
 */
data class SccMemberEntry(
    val className: ClassName,
    val memberCount: Int,
    val internalConnections: List<SccMemberConnection>,
)

class ShapeEntry(
    val id: Int,
    val digest: ShapeDigest,
    val kind: ShapeKind,
    val label: String,
    val instanceCount: Long,
    val shallowTotal: ULong,
    val shallowMin: ULong,
    val shallowMax: ULong,
    val rootCount: Long,
    val sccInstanceSize: Int,
    val internalEdgesPerInstance: Int,
    val edgesPerMember: Boolean,
    val members: List<SccMemberEntry>?,
    val membersComplete: Boolean,
    /** Summary rows: absolute raw totals, or derived path totals when lambdaInlining is present. */
    val edgesTotal: Boolean = false,
)

data class ShapeEdge(
    val shapeId: Int,
    val childShapeId: Int,
    val multiplicity: Long,
)

/** One ordinary node in the flattened quotient graph used by cyclic layouts. */
data class FlattenedShapeNode(
    val shapeId: Int,
    /** SCC member-group index, or -1 for a non-SCC shape. */
    val memberIndex: Int,
    val instanceCount: Long,
    val shallowTotal: ULong,
    val shallowMin: ULong,
    val shallowMax: ULong,
    val rootCount: Long,
)

/** Absolute totals between flattened node ids; no per-instance expansion is needed. */
data class FlattenedShapeEdge(
    val sourceNodeId: Int,
    val targetNodeId: Int,
    val multiplicity: Long,
)

class ShapeAnalysisResult(
    val reachableObjectCount: Long,
    val entries: List<ShapeEntry>,
    val edges: List<ShapeEdge>,
    val rootsHistogram: Map<Int, Long>,
    val flattenedNodes: List<FlattenedShapeNode> = entries.map { entry ->
        FlattenedShapeNode(
            entry.id,
            -1,
            entry.instanceCount,
            entry.shallowTotal,
            entry.shallowMin,
            entry.shallowMax,
            entry.rootCount,
        )
    },
    val flattenedEdges: List<FlattenedShapeEdge> = edges.map { edge ->
        FlattenedShapeEdge(edge.shapeId, edge.childShapeId, edge.multiplicity)
    },
) {
    fun edgesOf(shapeId: Int): List<ShapeEdge> = edges.filter { it.shapeId == shapeId }
}

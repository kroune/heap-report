package shapes.analysis.internal

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import shapes.analysis.FlattenedShapeEdge
import shapes.analysis.FlattenedShapeNode
import shapes.analysis.ShapeAnalysisResult
import shapes.analysis.ShapeEdge
import shapes.analysis.ShapeEntry
import shapes.analysis.SccMemberEntry
import shapes.graph.AnalysisGraph
import shapes.relaxation.StructuralRelaxation
import java.util.BitSet

/** Computes per-shape aggregates and assigns deterministic public shape ids. */
internal class ShapeAggregator(
    private val graph: AnalysisGraph,
    private val components: StronglyConnectedComponents,
    private val collapse: CanonicalShapes,
    private val relaxations: ObjectRelaxations,
) {
    operator fun invoke(): ShapeAnalysisResult {
        val rootIds = graph.roots
        val shapes = collapse.shapes
        val shapeCount = shapes.size
        val instanceCounts = LongArray(shapeCount)
        val shallowTotals = ULongArray(shapeCount)
        val shallowMinimums = ULongArray(shapeCount) { ULong.MAX_VALUE }
        val shallowMaximums = ULongArray(shapeCount)
        val rootCounts = LongArray(shapeCount)
        val rootMembership = BitSet(graph.size)
        val rootShapeIds = IntArray(rootIds.size)

        for ((leafOrdinal, aggregate) in graph.leafShapes.withIndex()) {
            val internalId = collapse.leafShapeInternalIds[leafOrdinal]
            instanceCounts[internalId] += aggregate.instanceCount
            shallowTotals[internalId] += aggregate.shallowTotal
            if (aggregate.shallowMin < shallowMinimums[internalId]) {
                shallowMinimums[internalId] = aggregate.shallowMin
            }
            if (aggregate.shallowMax > shallowMaximums[internalId]) {
                shallowMaximums[internalId] = aggregate.shallowMax
            }
            rootCounts[internalId] += aggregate.rootCount
        }

        for (rootIndex in rootIds.indices) {
            val rootId = rootIds[rootIndex]
            val componentId = components.assignment.componentOf(rootId)
            val shapeId = collapse.shapeOfComponent[componentId]
            rootShapeIds[rootIndex] = shapeId
            if (!rootMembership.get(rootId)) {
                rootMembership.set(rootId)
                rootCounts[shapeId]++
            }
        }

        for (componentId in 0 until components.members.count) {
            val shapeId = collapse.shapeOfComponent[componentId]
            val shape = shapes[shapeId]
            val quotientSize = if (shape is CyclicShape && shape.quotient) {
                shape.memberCount
            } else {
                0
            }
            if (quotientSize > 0) instanceCounts[shapeId] += quotientSize

            components.members.forEachMember(componentId) { objectId ->
                if (quotientSize == 0) instanceCounts[shapeId]++
                val shallowSize = graph.shallowSize(objectId)
                shallowTotals[shapeId] += shallowSize
                if (shallowSize < shallowMinimums[shapeId]) shallowMinimums[shapeId] = shallowSize
                if (shallowSize > shallowMaximums[shapeId]) shallowMaximums[shapeId] = shallowSize
            }
        }

        val orderedShapes = shapes.sortedBy { it.digest }
        val publicIdByInternalId = IntArray(shapeCount)
        orderedShapes.forEachIndexed { publicId, shape ->
            publicIdByInternalId[shape.internalId] = publicId
        }
        val entries = orderedShapes.mapIndexed { publicId, shape ->
            createEntry(
                publicId,
                shape,
                instanceCounts[shape.internalId],
                shallowTotals[shape.internalId],
                shallowMinimums[shape.internalId],
                shallowMaximums[shape.internalId],
                rootCounts[shape.internalId],
            )
        }
        val edges = createEdges(shapes, publicIdByInternalId)
        val rootsHistogram = createRootsHistogram(rootShapeIds, publicIdByInternalId)
        val flattened = createFlattenedGraph(
            shapes,
            orderedShapes,
            entries,
            publicIdByInternalId,
            rootMembership,
        )
        val accountedEdges = entries.sumOf { entry ->
            entry.internalEdgesPerInstance * (entry.instanceCount / entry.sccInstanceSize)
        } + edges.sumOf { edge ->
            val source = entries[edge.shapeId]
            edge.multiplicity * when {
                source.edgesTotal -> 1
                source.edgesPerMember -> source.instanceCount
                else -> source.instanceCount / source.sccInstanceSize
            }
        }
        check(flattened.edges.sumOf { it.multiplicity } == accountedEdges) {
            "flattened quotient edge totals do not match shape-level accounting"
        }
        return ShapeAnalysisResult(
            graph.totalObjectCount,
            entries,
            edges,
            rootsHistogram,
            flattened.nodes,
            flattened.edges,
        )
    }

    private class FlattenedGraph(
        val nodes: List<FlattenedShapeNode>,
        val edges: List<FlattenedShapeEdge>,
    )

    /**
     * Ordinary cyclic-layout nodes are non-SCC shapes plus every SCC quotient
     * group. Unlike the shape-level table, these edges are absolute totals
     * across all merged component instances and name both endpoint groups.
     */
    private fun createFlattenedGraph(
        shapes: List<CanonicalShape>,
        orderedShapes: List<CanonicalShape>,
        entries: List<ShapeEntry>,
        publicIdByInternalId: IntArray,
        rootMembership: BitSet,
    ): FlattenedGraph {
        val flatShapeIds = ArrayList<Int>()
        val flatMemberIndices = ArrayList<Int>()
        val flatOffsets = IntArray(orderedShapes.size)
        for ((publicId, shape) in orderedShapes.withIndex()) {
            flatOffsets[publicId] = flatShapeIds.size
            if (shape is CyclicShape) {
                for (memberIndex in shape.members.indices) {
                    flatShapeIds += publicId
                    flatMemberIndices += memberIndex
                }
            } else {
                flatShapeIds += publicId
                flatMemberIndices += -1
            }
        }

        val nodeCount = flatShapeIds.size
        val counts = LongArray(nodeCount)
        val shallowTotals = ULongArray(nodeCount)
        val shallowMinimums = ULongArray(nodeCount) { ULong.MAX_VALUE }
        val shallowMaximums = ULongArray(nodeCount)
        val rootCounts = LongArray(nodeCount)
        for (flatId in 0 until nodeCount) {
            if (flatMemberIndices[flatId] >= 0) continue
            val entry = entries[flatShapeIds[flatId]]
            counts[flatId] = entry.instanceCount
            shallowTotals[flatId] = entry.shallowTotal
            shallowMinimums[flatId] = entry.shallowMin
            shallowMaximums[flatId] = entry.shallowMax
            rootCounts[flatId] = entry.rootCount
        }

        val edgeTotals = Long2LongOpenHashMap()
        for (componentId in 0 until components.members.count) {
            val internalShapeId = collapse.shapeOfComponent[componentId]
            val shape = shapes[internalShapeId]
            val publicShapeId = publicIdByInternalId[internalShapeId]
            val cyclic = shape as? CyclicShape
            val quotient = cyclic?.quotient == true
            val representatives = if (quotient) {
                IntArray(cyclic.members.size) { -1 }
            } else {
                null
            }
            if (representatives != null) {
                components.members.forEachMember(componentId) { objectId ->
                    val group = memberGroupIndex(objectId)
                    if (representatives[group] < 0) representatives[group] = objectId
                }
            }

            components.members.forEachMember(componentId) { objectId ->
                val memberIndex = if (cyclic != null) memberGroupIndex(objectId) else -1
                val sourceFlatId = flatOffsets[publicShapeId] + maxOf(memberIndex, 0)
                val representative = representatives == null || representatives[memberIndex] == objectId
                if (cyclic != null) {
                    if (representative) counts[sourceFlatId]++
                    val shallow = graph.shallowSize(objectId)
                    shallowTotals[sourceFlatId] += shallow
                    if (shallow < shallowMinimums[sourceFlatId]) shallowMinimums[sourceFlatId] = shallow
                    if (shallow > shallowMaximums[sourceFlatId]) shallowMaximums[sourceFlatId] = shallow
                    if (rootMembership.get(objectId)) rootCounts[sourceFlatId]++
                }
                if (representative) {
                    addFlattenedEdges(
                        objectId,
                        componentId,
                        quotient,
                        sourceFlatId,
                        shapes,
                        flatOffsets,
                        publicIdByInternalId,
                        edgeTotals,
                    )
                }
            }
        }

        val nodes = List(nodeCount) { flatId ->
            FlattenedShapeNode(
                flatShapeIds[flatId],
                flatMemberIndices[flatId],
                counts[flatId],
                shallowTotals[flatId],
                shallowMinimums[flatId],
                shallowMaximums[flatId],
                rootCounts[flatId],
            )
        }
        val edges = ArrayList<FlattenedShapeEdge>(edgeTotals.size)
        val iterator = edgeTotals.long2LongEntrySet().iterator()
        while (iterator.hasNext()) {
            val edge = iterator.next()
            edges += FlattenedShapeEdge(
                (edge.longKey ushr Int.SIZE_BITS).toInt(),
                edge.longKey.toInt(),
                edge.longValue,
            )
        }
        edges.sortWith(compareBy(FlattenedShapeEdge::sourceNodeId, FlattenedShapeEdge::targetNodeId))
        return FlattenedGraph(nodes, edges)
    }

    private fun memberGroupIndex(objectId: Int): Int {
        val encoded = collapse.memberGroupByObject[objectId]
        check(encoded > 0) { "missing SCC quotient group for object $objectId" }
        return encoded - 1
    }

    private fun addFlattenedEdges(
        objectId: Int,
        componentId: Int,
        quotient: Boolean,
        sourceFlatId: Int,
        shapes: List<CanonicalShape>,
        flatOffsets: IntArray,
        publicIdByInternalId: IntArray,
        edgeTotals: Long2LongOpenHashMap,
    ) {
        val relaxation = relaxations.relaxationOf(objectId, componentId)
        val classOnly = relaxation == StructuralRelaxation.CLASS_ONLY
        val setChildren = quotient || relaxation == StructuralRelaxation.SET_CHILDREN
        val seenExternalShapes = if (setChildren) HashSet<Int>() else null
        val seenInternalGroups = if (quotient) HashSet<Int>() else null
        val referenceRange = graph.referenceRange(objectId)
        for (flatReferenceIndex in referenceRange.start until referenceRange.end) {
            val targetId = graph.referenceAtFlat(flatReferenceIndex)
            val targetComponent = if (targetId < 0) -1 else components.assignment.componentOf(targetId)
            val internal = targetComponent == componentId
            if (!internal && classOnly) continue

            val targetInternalShapeId = if (targetId < 0) {
                collapse.leafShapeInternalIds[-targetId - 1]
            } else {
                collapse.shapeOfComponent[targetComponent]
            }
            val targetPublicShapeId = publicIdByInternalId[targetInternalShapeId]
            if (seenExternalShapes != null && !internal && !seenExternalShapes.add(targetPublicShapeId)) {
                continue
            }
            val targetShape = shapes[targetInternalShapeId]
            val targetMemberIndex = if (targetShape is CyclicShape) memberGroupIndex(targetId) else -1
            val targetFlatId = flatOffsets[targetPublicShapeId] + maxOf(targetMemberIndex, 0)
            if (seenInternalGroups != null && internal && !seenInternalGroups.add(targetFlatId)) continue
            val key = (sourceFlatId.toLong() shl Int.SIZE_BITS) or
                (targetFlatId.toLong() and 0xFFFFFFFFL)
            edgeTotals.addTo(key, 1L)
        }
    }

    private fun createEntry(
        publicId: Int,
        shape: CanonicalShape,
        instanceCount: Long,
        shallowTotal: ULong,
        shallowMin: ULong,
        shallowMax: ULong,
        rootCount: Long,
    ): ShapeEntry {
        if (shape is AcyclicShape) {
            return ShapeEntry(
                publicId,
                shape.digest,
                shape.kind,
                shape.className.name,
                instanceCount,
                shallowTotal,
                shallowMin,
                shallowMax,
                rootCount,
                sccInstanceSize = 1,
                internalEdgesPerInstance = 0,
                edgesPerMember = shape.packedChildEdges.isNotEmpty(),
                members = null,
                membersComplete = false,
            )
        }

        if (shape is LazySccShape) {
            val topClasses = shape.members.take(3).joinToString(",") { it.className.name }
            return ShapeEntry(
                publicId,
                shape.digest,
                shape.kind,
                "scc[${shape.memberCount} members/${shape.distinctClassCount} classes: $topClasses,...]",
                instanceCount,
                shallowTotal,
                shallowMin,
                shallowMax,
                rootCount,
                sccInstanceSize = shape.memberCount,
                internalEdgesPerInstance = shape.totalInternalEdges,
                edgesPerMember = false,
                members = shape.members.map { member ->
                    SccMemberEntry(member.className, member.memberCount, member.internalConnections)
                },
                membersComplete = isCompleteQuotient(shape, shape.totalInternalEdges.toLong()),
            )
        }

        shape as CyclicShape
        val label = "scc[${shape.members.joinToString(",") { member ->
            if (member.memberCount > 1) "${member.className.name}×${member.memberCount}"
            else member.className.name
        }}]"
        return ShapeEntry(
            publicId,
            shape.digest,
            shape.kind,
            label,
            instanceCount,
            shallowTotal,
            shallowMin,
            shallowMax,
            rootCount,
            sccInstanceSize = shape.memberCount,
            internalEdgesPerInstance = shape.members.sumOf {
                it.memberCount * it.internalReferenceCount
            },
            edgesPerMember = shape.packedChildEdges.isNotEmpty(),
            members = shape.members.map { member ->
                SccMemberEntry(member.className, member.memberCount, member.internalConnections)
            },
            membersComplete = true,
        )
    }

    /**
     * A payload is a complete quotient when its groups cover every member and
     * the expanded connection multiplicities cover every internal edge; set
     * relaxation inside a lazy component makes it fail (deliberately — the
     * viewer must not render a partial graph as exact).
     */
    private fun isCompleteQuotient(shape: CyclicShape, totalInternalEdges: Long): Boolean {
        val coveredMembers = shape.members.sumOf { it.memberCount.toLong() }
        if (coveredMembers != shape.memberCount.toLong()) return false
        val coveredEdges = shape.members.sumOf { member ->
            member.memberCount.toLong() *
                member.internalConnections.sumOf { it.multiplicity.toLong() }
        }
        return coveredEdges == totalInternalEdges
    }

    private fun createEdges(
        shapes: List<CanonicalShape>,
        publicIdByInternalId: IntArray,
    ): List<ShapeEdge> {
        val result = ArrayList<ShapeEdge>()
        for (shape in shapes) {
            when (shape) {
                is AcyclicShape -> addPackedEdges(shape, shape.packedChildEdges, publicIdByInternalId, result)
                is CyclicShape -> if (shape.packedChildEdges.isEmpty()) {
                    addTotalEdges(shape, publicIdByInternalId, result)
                } else {
                    addPackedEdges(shape, shape.packedChildEdges, publicIdByInternalId, result)
                }
            }
        }
        return result
    }

    private fun addPackedEdges(
        shape: CanonicalShape,
        packedEdges: LongArray,
        publicIdByInternalId: IntArray,
        destination: MutableList<ShapeEdge>,
    ) {
        for (packedEdge in packedEdges) {
            val edge = ChildShapeEdge(packedEdge)
            destination += ShapeEdge(
                publicIdByInternalId[shape.internalId],
                publicIdByInternalId[edge.childShapeId],
                edge.multiplicity.toLong(),
            )
        }
    }

    private fun addTotalEdges(
        shape: CyclicShape,
        publicIdByInternalId: IntArray,
        destination: MutableList<ShapeEdge>,
    ) {
        for (edge in shape.totalExternalEdges) {
            destination += ShapeEdge(
                publicIdByInternalId[shape.internalId],
                publicIdByInternalId[edge.child.internalId],
                edge.multiplicity.toLong(),
            )
        }
    }

    private fun createRootsHistogram(
        rootShapeIds: IntArray,
        publicIdByInternalId: IntArray,
    ): Map<Int, Long> {
        val histogram = HashMap<Int, Long>()
        for (internalShapeId in rootShapeIds) {
            histogram.merge(publicIdByInternalId[internalShapeId], 1L, Long::plus)
        }
        return histogram
    }
}

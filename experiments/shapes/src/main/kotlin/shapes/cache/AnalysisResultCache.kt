package shapes.cache

import shapes.analysis.SccMemberConnection
import shapes.analysis.SccMemberEntry
import shapes.analysis.ShapeAnalysisResult
import shapes.analysis.ShapeDigest
import shapes.analysis.ShapeEdge
import shapes.analysis.ShapeEntry
import shapes.analysis.ShapeKind
import shapes.graph.ClassName
import shapes.relaxation.ShapeRelaxationStats

internal class CachedAnalysis(
    val result: ShapeAnalysisResult,
    val relaxationStats: ShapeRelaxationStats,
)

internal fun writeCachedAnalysis(analysis: CachedAnalysis, writer: CachePayloadWriter) {
    val result = analysis.result
    writer.output.writeString(ANALYSIS_CACHE_MAGIC)
    writer.output.writeLong(result.reachableObjectCount)
    writer.output.writeInt(result.entries.size)
    for (entry in result.entries) {
        writer.output.writeInt(entry.id)
        writer.output.writeLong(entry.digest.mostSignificantBits)
        writer.output.writeLong(entry.digest.leastSignificantBits)
        writer.output.writeInt(entry.kind.ordinal)
        writer.output.writeString(entry.label)
        writer.output.writeLong(entry.instanceCount)
        writer.output.writeLong(entry.shallowTotal.toLong())
        writer.output.writeLong(entry.shallowMin.toLong())
        writer.output.writeLong(entry.shallowMax.toLong())
        writer.output.writeLong(entry.rootCount)
        writer.output.writeInt(entry.sccInstanceSize)
        writer.output.writeInt(entry.internalEdgesPerInstance)
        writer.output.writeBoolean(entry.edgesPerMember)
        writer.output.writeBoolean(entry.members != null)
        writer.output.writeBoolean(entry.membersComplete)
        if (entry.members != null) writer.output.writeInt(entry.members.size)
        for (member in entry.members.orEmpty()) {
            writer.output.writeString(member.className.name)
            writer.output.writeInt(member.memberCount)
            writer.output.writeInt(member.internalConnections.size)
            for (connection in member.internalConnections) {
                writer.output.writeInt(connection.targetMemberIndex)
                writer.output.writeInt(connection.multiplicity)
            }
        }
    }

    writer.output.writeInt(result.edges.size)
    for (edge in result.edges) {
        writer.output.writeInt(edge.shapeId)
        writer.output.writeInt(edge.childShapeId)
        writer.output.writeLong(edge.multiplicity)
    }
    writer.output.writeInt(result.rootsHistogram.size)
    for ((shapeId, count) in result.rootsHistogram) {
        writer.output.writeInt(shapeId)
        writer.output.writeLong(count)
    }

    val stats = analysis.relaxationStats
    writer.output.writeLong(stats.classOnlyHiddenEdges)
    writer.output.writeLong(stats.setChildrenHiddenEdges)
    writer.output.writeLong(stats.relaxedObjects)
    writer.output.writeLong(stats.setChildrenConcealedObjects)
}

internal fun readCachedAnalysis(reader: CachePayloadReader): CachedAnalysis {
    require(reader.input.readString() == ANALYSIS_CACHE_MAGIC) { "unsupported analysis snapshot" }
    val reachableObjectCount = reader.input.readNonNegativeLong()
    val entryCount = reader.input.readCount()
    val entries = List(entryCount) { expectedId ->
        val id = reader.input.readCount()
        require(id == expectedId) { "non-canonical public shape ids" }
        val digest = ShapeDigest(reader.input.readLong(), reader.input.readLong())
        val kindOrdinal = reader.input.readCount()
        val kind = ShapeKind.entries.getOrNull(kindOrdinal)
        requireNotNull(kind) { "invalid shape kind $kindOrdinal" }
        val label = reader.input.readString()
        val instanceCount = reader.input.readNonNegativeLong()
        val shallowTotal = reader.input.readLong().toULong()
        val shallowMin = reader.input.readLong().toULong()
        val shallowMax = reader.input.readLong().toULong()
        val rootCount = reader.input.readNonNegativeLong()
        val sccInstanceSize = reader.input.readCount()
        val internalEdgesPerInstance = reader.input.readCount()
        val edgesPerMember = reader.input.readBoolean()
        val hasMembers = reader.input.readBoolean()
        val membersComplete = reader.input.readBoolean()
        val members = if (hasMembers) {
            val memberCount = reader.input.readCount()
            List(memberCount) {
                val className = ClassName(reader.input.readString())
                val memberInstances = reader.input.readCount()
                val connectionCount = reader.input.readCount()
                val connections = List(connectionCount) {
                    SccMemberConnection(
                        targetMemberIndex = reader.input.readCount(memberCount - 1),
                        multiplicity = reader.input.readCount(),
                    )
                }
                SccMemberEntry(className, memberInstances, connections)
            }
        } else {
            null
        }
        ShapeEntry(
            id,
            digest,
            kind,
            label,
            instanceCount,
            shallowTotal,
            shallowMin,
            shallowMax,
            rootCount,
            sccInstanceSize,
            internalEdgesPerInstance,
            edgesPerMember,
            members,
            membersComplete,
        )
    }

    val edgeCount = reader.input.readCount()
    val edges = List(edgeCount) {
        ShapeEdge(
            shapeId = reader.input.readCount(entryCount - 1),
            childShapeId = reader.input.readCount(entryCount - 1),
            multiplicity = reader.input.readNonNegativeLong(),
        )
    }
    val rootsSize = reader.input.readCount(entryCount)
    val rootsHistogram = LinkedHashMap<Int, Long>(rootsSize)
    repeat(rootsSize) {
        val shapeId = reader.input.readCount(entryCount - 1)
        val count = reader.input.readNonNegativeLong()
        require(rootsHistogram.put(shapeId, count) == null) { "duplicate root histogram entry" }
    }
    val stats = ShapeRelaxationStats().apply {
        classOnlyHiddenEdges = reader.input.readNonNegativeLong()
        setChildrenHiddenEdges = reader.input.readNonNegativeLong()
        relaxedObjects = reader.input.readNonNegativeLong()
        setChildrenConcealedObjects = reader.input.readNonNegativeLong()
    }
    return CachedAnalysis(
        ShapeAnalysisResult(reachableObjectCount, entries, edges, rootsHistogram),
        stats,
    )
}

private fun java.io.DataInputStream.readCount(maximum: Int = Int.MAX_VALUE): Int {
    val value = readInt()
    require(value >= 0 && value <= maximum) { "invalid cached count $value (maximum $maximum)" }
    return value
}

private fun java.io.DataInputStream.readNonNegativeLong(): Long {
    val value = readLong()
    require(value >= 0) { "negative cached count $value" }
    return value
}

private const val ANALYSIS_CACHE_MAGIC = "SHPA1"

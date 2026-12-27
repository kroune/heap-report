package shapes.artifact

import shapes.analysis.ShapeAnalysisResult
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Writes the SHP1 artifact to [path]. */
fun ShapeAnalysisResult.writeArtifact(path: Path) = Shp1ArtifactWriter(path).write(this)

/**
 * Writes SHP1 with SCC3 member graphs and an FQG1 flattened quotient graph.
 * Unsigned shallow-size values are written as their raw 64 bits.
 *
 * SCC3 member rows are complete WL quotient groups with internal connections.
 * FQG1 nodes add exact per-group aggregates; FQG1 edges connect ordinary flat
 * node ids with absolute multiplicities, including both SCC endpoint groups.
 * Shape edge mode is 0=per collapsed instance, 1=per object, 2=absolute total.
 */
class Shp1ArtifactWriter(private val path: Path) {
    fun write(result: ShapeAnalysisResult) {
        val labels = buildList {
            addAll(result.entries.map { it.label })
            addAll(result.entries.flatMap { entry ->
                entry.members.orEmpty().map { it.className.name }
            })
        }.distinct()
        val labelIndices = labels.withIndex().associate { (index, label) -> label to index }

        Files.newOutputStream(path).use { rawStream ->
            val output = DataOutputStream(rawStream.buffered())
            output.writeBytes(SHP1_MAGIC)
            writeLabels(output, labels)
            writeShapes(output, result, labelIndices)
            writeEdges(output, result)
            writeRootsHistogram(output, result)
            writeSccMembers(output, result, labelIndices)
            writeFlattenedGraph(output, result)
            output.flush()
        }
    }

    private fun writeLabels(output: DataOutputStream, labels: List<String>) {
        output.writeInt(labels.size)
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            output.writeInt(bytes.size)
            output.write(bytes)
        }
    }

    private fun writeShapes(
        output: DataOutputStream,
        result: ShapeAnalysisResult,
        labelIndices: Map<String, Int>,
    ) {
        output.writeInt(result.entries.size)
        for (entry in result.entries) {
            output.writeLong(entry.digest.mostSignificantBits)
            output.writeLong(entry.digest.leastSignificantBits)
            output.writeByte(entry.kind.ordinal)
            output.writeInt(labelIndices.getValue(entry.label))
            output.writeLong(entry.instanceCount)
            output.writeLong(entry.shallowTotal.toLong())
            output.writeLong(entry.shallowMin.toLong())
            output.writeLong(entry.shallowMax.toLong())
            output.writeLong(entry.rootCount)
            output.writeInt(entry.sccInstanceSize)
            output.writeInt(entry.internalEdgesPerInstance)
            output.writeByte(
                when {
                    entry.edgesTotal -> 2
                    entry.edgesPerMember -> 1
                    else -> 0
                },
            )
        }
    }

    private fun writeEdges(output: DataOutputStream, result: ShapeAnalysisResult) {
        output.writeInt(result.edges.size)
        for (edge in result.edges) {
            output.writeInt(edge.shapeId)
            output.writeInt(edge.childShapeId)
            output.writeLong(edge.multiplicity)
        }
    }

    private fun writeRootsHistogram(output: DataOutputStream, result: ShapeAnalysisResult) {
        output.writeInt(result.rootsHistogram.size)
        for ((shapeId, count) in result.rootsHistogram) {
            output.writeInt(shapeId)
            output.writeLong(count)
        }
    }

    private fun writeSccMembers(
        output: DataOutputStream,
        result: ShapeAnalysisResult,
        labelIndices: Map<String, Int>,
    ) {
        output.writeBytes(SCC3_MAGIC)
        val describedShapes = result.entries.filter { it.members != null }
        output.writeInt(describedShapes.size)
        for (shape in describedShapes) {
            val members = shape.members.orEmpty()
            output.writeInt(shape.id)
            output.writeInt(members.size)
            output.writeByte(if (shape.membersComplete) 1 else 0)
            for (member in members) {
                output.writeInt(labelIndices.getValue(member.className.name))
                output.writeInt(member.memberCount)
                output.writeInt(member.internalConnections.size)
                for (connection in member.internalConnections) {
                    output.writeInt(connection.targetMemberIndex)
                    output.writeInt(connection.multiplicity)
                }
            }
        }
    }

    private fun writeFlattenedGraph(output: DataOutputStream, result: ShapeAnalysisResult) {
        output.writeBytes(FQG1_MAGIC)
        output.writeInt(result.flattenedNodes.size)
        for (node in result.flattenedNodes) {
            output.writeInt(node.shapeId)
            output.writeInt(node.memberIndex)
            output.writeLong(node.instanceCount)
            output.writeLong(node.shallowTotal.toLong())
            output.writeLong(node.shallowMin.toLong())
            output.writeLong(node.shallowMax.toLong())
            output.writeLong(node.rootCount)
        }
        output.writeInt(result.flattenedEdges.size)
        for (edge in result.flattenedEdges) {
            output.writeInt(edge.sourceNodeId)
            output.writeInt(edge.targetNodeId)
            output.writeLong(edge.multiplicity)
        }
    }

    private companion object {
        const val SHP1_MAGIC = "SHP1"
        const val SCC3_MAGIC = "SCC3"
        const val FQG1_MAGIC = "FQG1"
    }
}

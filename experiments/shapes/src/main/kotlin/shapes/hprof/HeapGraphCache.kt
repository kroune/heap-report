package shapes.hprof

import shapes.cache.CachePayloadReader
import shapes.cache.CachePayloadWriter
import shapes.cache.readString
import shapes.cache.writeString
import shapes.graph.ClassName
import shapes.graph.LeafShapeAggregate
import java.lang.foreign.Arena
import java.nio.ByteOrder

/** A selected graph and the extraction counters needed by its independent report sinks. */
internal class SelectedHeapGraph(
    val graph: HeapGraph,
    val counters: ExtractionCounters,
)

internal fun writeCachedGraph(snapshot: SelectedHeapGraph, writer: CachePayloadWriter) {
    val graph = snapshot.graph
    writer.output.writeString(GRAPH_CACHE_MAGIC)
    writer.output.writeString(ByteOrder.nativeOrder().toString())
    writer.output.writeInt(graph.nodeCount)
    writer.output.writeLong(graph.totalObjectCount)
    writer.output.writeLong(graph.totalEdgeCount)
    writer.output.writeLong(graph.sourceObjectCount)

    writer.output.writeInt(graph.classNames.size)
    graph.classNames.forEach { writer.output.writeString(it.name) }
    writer.writeLongs(graph.classShallowSizes)
    graph.instanceShallowOverrides.forEach(writer.output::writeBoolean)

    writer.output.writeInt(graph.shallowOverrideCount)
    writer.writeLongs(graph.shallowOverrides.copyOf(graph.shallowOverrideCount))
    writer.output.writeInt(graph.roots.size)
    writer.writeInts(graph.roots)

    writer.output.writeInt(graph.leafShapes.size)
    for (leaf in graph.leafShapes) {
        writer.output.writeInt(leaf.classIndex)
        writer.output.writeLong(leaf.instanceCount)
        writer.output.writeLong(leaf.shallowTotal.toLong())
        writer.output.writeLong(leaf.shallowMin.toLong())
        writer.output.writeLong(leaf.shallowMax.toLong())
        writer.output.writeLong(leaf.rootCount)
    }
    writeCounters(snapshot.counters, writer)

    writer.writeSegment(graph.offsets, (graph.nodeCount.toLong() + 1) * Int.SIZE_BYTES)
    writer.writeSegment(graph.targets, graph.totalEdgeCount * Int.SIZE_BYTES)
    writer.writeSegment(graph.classIndices, graph.nodeCount.toLong() * Short.SIZE_BYTES)
}

internal fun readCachedGraph(reader: CachePayloadReader): SelectedHeapGraph {
    require(reader.input.readString() == GRAPH_CACHE_MAGIC) { "unsupported graph snapshot" }
    require(reader.input.readString() == ByteOrder.nativeOrder().toString()) {
        "graph snapshot uses a different native byte order"
    }
    val nodeCount = reader.input.readCount()
    val totalObjectCount = reader.input.readNonNegativeLong()
    val totalEdgeCount = reader.input.readNonNegativeLong()
    val sourceObjectCount = reader.input.readNonNegativeLong()
    require(totalEdgeCount <= Int.MAX_VALUE) { "graph edge array exceeds supported size" }
    require(totalObjectCount >= nodeCount) { "invalid selected object count" }

    val classCount = reader.input.readCount(MAX_CLASS_COUNT)
    val classNames = List(classCount) { ClassName(reader.input.readString()) }
    val classShallowSizes = reader.readLongs(classCount)
    val instanceShallowOverrides = BooleanArray(classCount) { reader.input.readBoolean() }

    val shallowOverrideCount = reader.input.readCount(nodeCount)
    val shallowOverrides = reader.readLongs(shallowOverrideCount)
    val rootCount = reader.input.readCount(nodeCount)
    val roots = reader.readInts(rootCount)

    val leafCount = reader.input.readCount(classCount)
    val leafShapes = List(leafCount) {
        LeafShapeAggregate(
            classIndex = reader.input.readCount(classCount - 1),
            instanceCount = reader.input.readNonNegativeLong(),
            shallowTotal = reader.input.readLong().toULong(),
            shallowMin = reader.input.readLong().toULong(),
            shallowMax = reader.input.readLong().toULong(),
            rootCount = reader.input.readNonNegativeLong(),
        )
    }
    val counters = readCounters(reader)

    val arena = Arena.ofShared()
    try {
        val offsets = reader.map(arena, (nodeCount.toLong() + 1) * Int.SIZE_BYTES)
        val targets = reader.map(arena, totalEdgeCount * Int.SIZE_BYTES)
        val classIndices = reader.map(arena, nodeCount.toLong() * Short.SIZE_BYTES)
        return SelectedHeapGraph(
            HeapGraph(
                arena = arena,
                nodeCount = nodeCount,
                classNames = classNames,
                offsets = offsets,
                targets = targets,
                classIndices = classIndices,
                classShallowSizes = classShallowSizes,
                instanceShallowOverrides = instanceShallowOverrides,
                shallowOverrides = shallowOverrides,
                shallowOverrideCount = shallowOverrideCount,
                leafShapes = leafShapes,
                roots = roots,
                totalObjectCount = totalObjectCount,
                totalEdgeCount = totalEdgeCount,
                sourceObjectCount = sourceObjectCount,
            ),
            counters,
        )
    } catch (failure: Throwable) {
        arena.close()
        throw failure
    }
}

private fun writeCounters(counters: ExtractionCounters, writer: CachePayloadWriter) {
    writer.output.writeLong(counters.rawNonNullRefs)
    writer.output.writeLong(counters.classTargetRefs)
    writer.output.writeLong(counters.danglingRefs)
    writer.output.writeLong(counters.mechanicsDropped)
    writer.output.writeLong(counters.concealedDropped)
    writer.output.writeLong(counters.projectionDropped)
    writer.output.writeLong(counters.dedupDropped)
    writer.output.writeLong(counters.mainEmitted)
    writer.output.writeLong(counters.excludedInstanceRefs)
    writer.output.writeLong(counters.truncatedShallow)
    writer.output.writeLong(counters.layoutMismatches)
}

private fun readCounters(reader: CachePayloadReader): ExtractionCounters = ExtractionCounters().apply {
    rawNonNullRefs = reader.input.readNonNegativeLong()
    classTargetRefs = reader.input.readNonNegativeLong()
    danglingRefs = reader.input.readNonNegativeLong()
    mechanicsDropped = reader.input.readNonNegativeLong()
    concealedDropped = reader.input.readNonNegativeLong()
    projectionDropped = reader.input.readNonNegativeLong()
    dedupDropped = reader.input.readNonNegativeLong()
    mainEmitted = reader.input.readNonNegativeLong()
    excludedInstanceRefs = reader.input.readNonNegativeLong()
    truncatedShallow = reader.input.readNonNegativeLong()
    layoutMismatches = reader.input.readNonNegativeLong()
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

private const val GRAPH_CACHE_MAGIC = "SHPG1"
private const val MAX_CLASS_COUNT = 65_535

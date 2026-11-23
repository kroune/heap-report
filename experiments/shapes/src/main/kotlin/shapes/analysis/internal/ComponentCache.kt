package shapes.analysis.internal

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import shapes.cache.CachePayloadReader
import shapes.cache.CachePayloadWriter
import shapes.cache.readString
import shapes.cache.writeString
import java.lang.foreign.Arena
import java.nio.ByteOrder
import java.util.BitSet

internal fun writeCachedComponents(
    components: StronglyConnectedComponents,
    writer: CachePayloadWriter,
) {
    val members = components.members
    writer.output.writeString(COMPONENT_CACHE_MAGIC)
    writer.output.writeString(ByteOrder.nativeOrder().toString())
    writer.output.writeInt(members.scopeSize)
    writer.output.writeInt(members.count)
    writer.writeSegment(
        components.assignment.encodedComponentIds,
        members.scopeSize.toLong() * Int.SIZE_BYTES,
    )
    writer.writeSegment(members.descriptors.values, members.count.toLong() * Int.SIZE_BYTES)
    writer.output.writeInt(members.multiMemberOffsets.size)
    writer.writeInts(members.multiMemberOffsets)
    writer.output.writeInt(members.multiMemberIds.size)
    writer.writeInts(members.multiMemberIds)

    writer.output.writeInt(members.scannedSizes.size)
    for ((componentId, size) in members.scannedSizes.int2IntEntrySet().sortedBy { it.intKey }) {
        writer.output.writeInt(componentId)
        writer.output.writeInt(size)
    }
    val selfLoops = members.singletonSelfLoops.toByteArray()
    writer.output.writeInt(selfLoops.size)
    writer.output.write(selfLoops)
}

internal fun readCachedComponents(reader: CachePayloadReader, graphSize: Int): StronglyConnectedComponents {
    require(reader.input.readString() == COMPONENT_CACHE_MAGIC) { "unsupported SCC snapshot" }
    require(reader.input.readString() == ByteOrder.nativeOrder().toString()) {
        "SCC snapshot uses a different native byte order"
    }
    val scopeSize = reader.input.readCount(graphSize)
    require(scopeSize == graphSize) { "SCC snapshot belongs to a different graph size" }
    val componentCount = reader.input.readCount(graphSize)

    val assignment = ComponentAssignment(
        reader.readSegment(Arena.ofAuto(), scopeSize.toLong() * Int.SIZE_BYTES),
    )
    val descriptors = ComponentIntArray(componentCount)
    reader.readInto(descriptors.values, componentCount.toLong() * Int.SIZE_BYTES)

    val offsetCount = reader.input.readCount(componentCount + 1)
    require(offsetCount >= 1) { "missing SCC member offsets" }
    val multiMemberOffsets = reader.readInts(offsetCount)
    val memberIdCount = reader.input.readCount(graphSize)
    val multiMemberIds = reader.readInts(memberIdCount)

    val scannedCount = reader.input.readCount(componentCount)
    val scannedSizes = Int2IntOpenHashMap(scannedCount)
    repeat(scannedCount) {
        val componentId = reader.input.readCount(componentCount - 1)
        val size = reader.input.readCount(graphSize)
        require(size > 1 && scannedSizes.put(componentId, size) == 0) { "invalid scanned SCC entry" }
    }
    val selfLoopBytes = reader.input.readCount((componentCount + 7) / 8)
    val singletonSelfLoops = BitSet.valueOf(reader.readBytes(selfLoopBytes))

    val members = ComponentMembers(
        componentCount,
        descriptors,
        scannedSizes,
        multiMemberOffsets,
        multiMemberIds,
        assignment,
        scopeSize,
        singletonSelfLoops,
    )
    return StronglyConnectedComponents(assignment, members)
}

private fun java.io.DataInputStream.readCount(maximum: Int): Int {
    val value = readInt()
    require(value >= 0 && value <= maximum) { "invalid cached count $value (maximum $maximum)" }
    return value
}

private const val COMPONENT_CACHE_MAGIC = "SHPC1"

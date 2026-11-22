package shapes.hprof

import io.github.oshai.kotlinlogging.KotlinLogging
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class ObjectSelectorParallelTest {
    @Test
    fun `parallel statics fixpoint preserves merged classes supers loaders and class targets`() {
        val dump = HprofTestDump()
        dump.clazz(100, "java/lang/Object")
        dump.clazz(101, "demo/Base", 100, staticRefs = listOf(2001))
        dump.clazz(102, "demo/Trigger", 101, staticRefs = listOf(2002, 104), loaderId = 2003)
        dump.clazz(103, "demo/Trigger", 101, staticRefs = listOf(2004))
        dump.clazz(104, "demo/StaticTarget", 100, staticRefs = listOf(2005))
        dump.clazz(105, "demo/Dormant", 100, staticRefs = listOf(2006))
        dump.clazz(106, "demo/Payload", 100)
        dump.clazz(107, "demo/Loader", 100)
        dump.instance(1000, 102)
        dump.instance(1001, 105)
        dump.instance(1002, 103)
        for (address in listOf(2001L, 2002L, 2004L, 2005L, 2006L)) dump.instance(address, 106)
        dump.instance(2003, 107)
        dump.root(1000)
        dump.root(1000)
        dump.root(1002)

        val ids = (1000L..1002L) + (2001L..2006L)
        val serial = mark(dump, Selection.WholeHeap(false), parallelism = 1)
        val parallel = mark(dump, Selection.WholeHeap(false), parallelism = 4)
        assertEquivalent(serial, parallel)
        assertEquals(7L, parallel.liveCount)
        assertLiveAndScope(parallel, ids, live = listOf(1000, 1002, 2001, 2002, 2003, 2004, 2005))
        assertDead(parallel, ids, listOf(1001, 2006))
    }

    @Test
    fun `parallel duplicate CSR edges cycles and repeated roots claim once`() {
        val ids = (1000L..1003L).toList()
        val dump = HprofTestDump()
        dump.clazz(100, "java/lang/Object")
        dump.clazz(
            101,
            "demo/Node",
            100,
            fields = listOf("a" to HprofType.OBJECT, "b" to HprofType.OBJECT, "c" to HprofType.OBJECT),
        )
        for (address in ids) {
            val targets = ids.filter { it != address }
            dump.instance(address, 101, targets[0], targets[1], targets[2])
        }
        repeat(3) { dump.root(1000) }

        val rewrite: (ObjectReferences) -> Unit = { references ->
            val denseIds = ids.sorted()
            fun rewriteRow(address: Long, vararg targets: Long) {
                val node = denseIds.indexOf(address)
                val start = references.rowStart(node)
                assertEquals(targets.size.toLong(), references.rowEnd(node) - start)
                targets.forEachIndexed { index, target ->
                    references.targets.set(
                        ValueLayout.JAVA_INT_UNALIGNED,
                        (start + index) shl 2,
                        denseIds.indexOf(target),
                    )
                }
            }
            rewriteRow(1000, 1001, 1001, 1000)
            rewriteRow(1001, 1002, 1000, 1002)
            rewriteRow(1002, 1002, 1001, 1000)
            rewriteRow(1003, 1003, 1003, 1003)
        }
        val serial = mark(dump, Selection.WholeHeap(false), 1, rewrite)
        val parallel = mark(dump, Selection.WholeHeap(false), 4, rewrite)
        assertEquivalent(serial, parallel)
        assertEquals(3L, parallel.liveCount)
        assertLiveAndScope(parallel, ids, live = listOf(1000, 1001, 1002))
        assertDead(parallel, ids, listOf(1003))
    }

    @Test
    fun `parallel class closure keeps exact live and scope flags`() {
        val dump = HprofTestDump()
        dump.clazz(100, "java/lang/Object")
        dump.clazz(101, "demo/Scope", 100, fields = listOf("child" to HprofType.OBJECT))
        dump.clazz(102, "demo/Child", 100)
        dump.instance(1000, 101, 2000)
        dump.instance(2000, 102)
        dump.instance(3000, 102)
        dump.root(1000)
        dump.root(3000)

        val ids = listOf(1000L, 2000L, 3000L)
        val selection = Selection.ClassClosure("demo.Scope")
        val serial = mark(dump, selection, parallelism = 1)
        val parallel = mark(dump, selection, parallelism = 4)
        assertEquivalent(serial, parallel)
        assertEquals(3L, parallel.liveCount)
        assertLive(parallel, ids, listOf(1000, 2000, 3000))
        assertEquals(ObjectFlags.LIVE or ObjectFlags.SCOPE, parallel.flag(ids, 1000) and LIVE_SCOPE)
        assertEquals(ObjectFlags.LIVE or ObjectFlags.SCOPE, parallel.flag(ids, 2000) and LIVE_SCOPE)
        assertEquals(ObjectFlags.LIVE, parallel.flag(ids, 3000) and LIVE_SCOPE)
    }

    @Test
    fun `parallel excluded objects are live but not scoped`() {
        val dump = HprofTestDump()
        dump.clazz(100, "java/lang/Object")
        dump.clazz(101, "java/lang/Class", 100, fields = listOf("name" to HprofType.OBJECT))
        dump.clazz(102, "demo/Holder", 100, fields = listOf("type" to HprofType.OBJECT))
        dump.instance(1000, 102, 2000)
        dump.instance(2000, 101, 3000)
        dump.instance(3000, 100)
        dump.root(1000)

        val ids = listOf(1000L, 2000L, 3000L)
        val serial = mark(dump, Selection.WholeHeap(false), parallelism = 1)
        val parallel = mark(dump, Selection.WholeHeap(false), parallelism = 4)
        assertEquivalent(serial, parallel)
        assertEquals(3L, parallel.liveCount)
        assertLiveAndScope(parallel, ids, live = listOf(1000, 3000))
        assertEquals(ObjectFlags.LIVE, parallel.flag(ids, 2000) and LIVE_SCOPE)
    }

    @Test
    fun `wide parallel walk matches serial flags roots and selected graph`() {
        val dump = HprofTestDump()
        dump.clazz(100, "java/lang/Object")
        dump.clazz(
            101,
            "demo/Wide",
            100,
            fields = listOf("left" to HprofType.OBJECT, "right" to HprofType.OBJECT),
        )
        val objectCount = 3000
        for (index in 0 until objectCount) {
            dump.instance(
                1000L + index,
                101,
                1000L + (index * 37 + 11) % objectCount,
                1000L + (index * 97 + 3) % objectCount,
            )
        }
        for (index in 0 until 2500) {
            dump.root(1000L + index)
            if (index % 7 == 0) dump.root(1000L + index)
        }

        val serial = mark(dump, Selection.WholeHeap(false), parallelism = 1)
        val parallel = mark(dump, Selection.WholeHeap(false), parallelism = 4)
        assertEquivalent(serial, parallel)
        assertEquals(serial.liveCount, parallel.liveCount)
        assertEquals(selectGraph(dump, parallelism = 1), selectGraph(dump, parallelism = 4))
    }

    private class MarkResult(
        val liveCount: Long,
        val flags: IntArray,
        val roots: IntArray,
    ) {
        fun flag(ids: List<Long>, address: Long): Int = flags[ids.sorted().indexOf(address)]
    }

    private fun assertEquivalent(expected: MarkResult, actual: MarkResult) {
        assertEquals(expected.liveCount, actual.liveCount)
        assertContentEquals(expected.flags, actual.flags)
        assertContentEquals(expected.roots, actual.roots)
    }

    private fun assertLiveAndScope(result: MarkResult, ids: List<Long>, live: List<Long>) {
        for (address in live) assertEquals(LIVE_SCOPE, result.flag(ids, address) and LIVE_SCOPE, "object $address")
    }

    private fun assertLive(result: MarkResult, ids: List<Long>, live: List<Long>) {
        for (address in live) assertEquals(ObjectFlags.LIVE, result.flag(ids, address) and ObjectFlags.LIVE)
    }

    private fun assertDead(result: MarkResult, ids: List<Long>, dead: List<Long>) {
        for (address in dead) assertEquals(0, result.flag(ids, address) and LIVE_SCOPE, "object $address")
    }

    private fun mark(
        dump: HprofTestDump,
        selection: Selection,
        parallelism: Int,
        beforeMark: (ObjectReferences) -> Unit = {},
    ): MarkResult = withReferences(dump) { references ->
        beforeMark(references)
        val selector = ObjectSelector(references, selection, testLogger, parallelism)
        val liveCount = selector.markLive(selection is Selection.WholeHeap)
        val roots = selector.selectScope()
        MarkResult(
            liveCount,
            IntArray(references.objectCount) { references.flagsOf(it) },
            roots,
        )
    }

    private fun <T> withReferences(dump: HprofTestDump, block: (ObjectReferences) -> T): T {
        val path = dump.write()
        try {
            indexHprof(path, testLogger).use { indexed ->
                val references = indexed.extractReferences(ProjectionRules(), testLogger)
                return try {
                    block(references)
                } finally {
                    references.shallowOverrides.toSortedPairs()
                    references.metaArena.close()
                    references.graphArena.close()
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private data class GraphSnapshot(
        val nodes: List<NodeSnapshot>,
        val leaves: List<LeafSnapshot>,
        val roots: List<Int>,
        val totalObjectCount: Long,
        val totalEdgeCount: Long,
        val sourceObjectCount: Long,
    )

    private data class NodeSnapshot(val className: String, val shallowSize: Long, val targets: List<Int>)

    private data class LeafSnapshot(
        val classIndex: Int,
        val instanceCount: Long,
        val shallowTotal: ULong,
        val shallowMin: ULong,
        val shallowMax: ULong,
        val rootCount: Long,
    )

    private fun selectGraph(dump: HprofTestDump, parallelism: Int): GraphSnapshot {
        val path = dump.write()
        try {
            indexHprof(path, testLogger).use { indexed ->
                val references = indexed.extractReferences(ProjectionRules(), testLogger)
                val graph = ObjectSelector(references, Selection.WholeHeap(false), testLogger, parallelism)()
                graph.use {
                    return GraphSnapshot(
                        nodes = (0 until graph.nodeCount).map { node ->
                            val targets = ArrayList<Int>()
                            graph.forEachTarget(node) { targets.add(it) }
                            NodeSnapshot(graph.classNameOf(node).name, graph.shallowSizeOf(node), targets)
                        },
                        leaves = graph.leafShapes.map { leaf ->
                            LeafSnapshot(
                                leaf.classIndex,
                                leaf.instanceCount,
                                leaf.shallowTotal,
                                leaf.shallowMin,
                                leaf.shallowMax,
                                leaf.rootCount,
                            )
                        },
                        roots = graph.roots.toList(),
                        totalObjectCount = graph.totalObjectCount,
                        totalEdgeCount = graph.totalEdgeCount,
                        sourceObjectCount = graph.sourceObjectCount,
                    )
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private companion object {
        private val testLogger = KotlinLogging.logger {}
        private const val LIVE_SCOPE = ObjectFlags.LIVE or ObjectFlags.SCOPE
    }
}

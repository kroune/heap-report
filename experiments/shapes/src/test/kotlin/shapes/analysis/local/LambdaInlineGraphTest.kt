package shapes.analysis.local

import shapes.graph.ClassName
import shapes.graph.ObjectGraph
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LambdaInlineGraphTest {
    @Test
    fun `capturing lambda becomes a derived path with exact raw accounting`() {
        val source = graph(
            "A", "A", "owner\$work\$1", "C",
            refs = arrayOf(intArrayOf(2), intArrayOf(2), intArrayOf(3), intArrayOf()),
        )
        val inlined = inlineLambdaGraph(source)

        assertEquals(3, inlined.graph.size)
        assertEquals(1, inlined.stats.inlinedObjects)
        assertEquals(16UL, inlined.stats.inlinedShallowTotal)
        assertEquals(3, inlined.stats.inlinedReferences)
        assertEquals(2, inlined.stats.derivedReferences)
        assertEquals(2, inlined.graph.totalEdgeCount)
        assertEquals(listOf(2), inlined.graph.referenceRange(0).let { range ->
            (range.start until range.end).map(inlined.graph::referenceAtFlat)
        })
    }

    @Test
    fun `stateless lambda disappears without inventing an edge`() {
        val source = graph(
            "A", "A", "owner\$work\$1",
            refs = arrayOf(intArrayOf(2), intArrayOf(2), intArrayOf()),
        )
        val inlined = inlineLambdaGraph(source)

        assertEquals(2, inlined.graph.size)
        assertEquals(0, inlined.graph.totalEdgeCount)
        assertEquals(2, inlined.stats.inlinedReferences)
        assertEquals(0, inlined.stats.derivedReferences)
        assertEquals(1, inlined.stats.inlinedObjects)
    }

    @Test
    fun `nested lambda is forwarded transitively and inlined root is counted`() {
        val source = graph(
            "A", "owner\$first\$1", "owner\$second\$1", "C",
            refs = arrayOf(intArrayOf(1), intArrayOf(2), intArrayOf(3), intArrayOf()),
            roots = intArrayOf(1),
        )
        val inlined = inlineLambdaGraph(source)

        assertEquals(2, inlined.graph.size)
        assertEquals(1, inlined.graph.totalEdgeCount)
        assertEquals(2, inlined.stats.inlinedObjects)
        assertEquals(1, inlined.stats.inlinedRoots)
        assertEquals(3, inlined.stats.inlinedReferences)
        assertEquals(1, inlined.stats.derivedReferences)
    }

    @Test
    fun `lambda cycles remain opaque rather than recursing forever`() {
        val source = graph(
            "A", "owner\$first\$1", "owner\$second\$1",
            refs = arrayOf(intArrayOf(1), intArrayOf(2), intArrayOf(1)),
        )
        val inlined = inlineLambdaGraph(source)

        assertEquals(3, inlined.graph.size)
        assertEquals(3, inlined.graph.totalEdgeCount)
        assertEquals(0, inlined.stats.inlinedObjects)
        assertEquals(0, inlined.stats.derivedReferences)
        assertTrue(inlined.stats.inlinedReferences == 0L)
    }

    @Test
    fun `excessive derived paths keep the lambda opaque instead of exhausting memory`() {
        val terminalCount = 10_001
        val classes = Array(terminalCount + 2) { index ->
            when (index) {
                0 -> "A"
                1 -> "owner\$work\$1"
                else -> "C$index"
            }
        }
        val refs = arrayOf(
            intArrayOf(1),
            IntArray(terminalCount) { it + 2 },
        ) + Array(terminalCount) { intArrayOf() }
        val inlined = inlineLambdaGraph(graph(*classes, refs = refs))

        assertEquals(classes.size, inlined.graph.size)
        assertEquals(0, inlined.stats.inlinedObjects)
        assertEquals(0, inlined.stats.derivedReferences)
    }

    @Test
    fun `hotspot hidden lambda names are inlined with raw and normalized suffixes`() {
        for (lambdaName in listOf(
            "owner\$\$Lambda\$12/0x0000000000000042",
            "owner\$\$Lambda\$12.0x0000000000000042",
        )) {
            val source = graph(
                "A", lambdaName, "C",
                refs = arrayOf(intArrayOf(1), intArrayOf(2), intArrayOf()),
            )
            val inlined = inlineLambdaGraph(source)

            assertEquals(2, inlined.graph.size, lambdaName)
            assertEquals(1, inlined.stats.inlinedObjects, lambdaName)
            assertEquals(1, inlined.stats.derivedReferences, lambdaName)
            assertEquals(1, inlined.graph.totalEdgeCount, lambdaName)
        }
    }

    private fun graph(
        vararg classes: String,
        refs: Array<IntArray>,
        roots: IntArray = IntArray(0),
    ): ObjectGraph = ObjectGraph.of(
        classes = classes.map(::ClassName).toTypedArray(),
        shallow = ULongArray(classes.size) { 16UL },
        refs = refs,
        roots = roots,
    )
}

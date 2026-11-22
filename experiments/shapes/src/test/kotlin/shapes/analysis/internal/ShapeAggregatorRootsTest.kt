package shapes.analysis.internal

import shapes.analysis.analyzeShapes
import shapes.graph.AnalysisGraph
import shapes.graph.ClassName
import shapes.graph.LeafShapeAggregate
import shapes.graph.ObjectGraph
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShapeAggregatorRootsTest {
    @Test
    fun `root counts distinct objects while histogram counts duplicate entries`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("Repeated"), ClassName("Other")),
            shallow = ulongArrayOf(8U, 8U),
            refs = arrayOf(intArrayOf(), intArrayOf()),
            roots = intArrayOf(0, 1, 0, 0),
        )

        val result = graph.analyzeShapes().result
        val repeated = result.entries.single { it.label == "Repeated" }
        val other = result.entries.single { it.label == "Other" }

        assertEquals(1L, repeated.rootCount)
        assertEquals(1L, other.rootCount)
        assertEquals(mapOf(repeated.id to 3L, other.id to 1L), result.rootsHistogram)
    }

    @Test
    fun `folded leaf roots stay in entries and out of the histogram`() {
        val objects = ObjectGraph.Builder().apply {
            classIndex(ClassName("Leaf"))
        }.build()
        val graph = object : AnalysisGraph by objects {
            override val totalObjectCount = 2L
            override val leafShapes = listOf(
                LeafShapeAggregate(
                    classIndex = 0,
                    instanceCount = 2,
                    shallowTotal = 24UL,
                    shallowMin = 12UL,
                    shallowMax = 12UL,
                    rootCount = 2,
                ),
            )
        }

        val result = graph.analyzeShapes().result

        assertEquals(2, result.entries.single().rootCount)
        assertTrue(result.rootsHistogram.isEmpty())
    }
}

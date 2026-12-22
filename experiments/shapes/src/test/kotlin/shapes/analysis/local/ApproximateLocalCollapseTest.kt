package shapes.analysis.local

import io.github.oshai.kotlinlogging.KotlinLogging
import shapes.LocalApproxConfig
import shapes.graph.ClassName
import shapes.graph.ObjectGraph
import shapes.verification.ShapeInvariantVerifier
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ApproximateLocalCollapseTest {
    private val log = KotlinLogging.logger {}

    @Test
    fun `exact WL mode produces only the exact quotient`() {
        val graph = graph(
            "A", "A", "B", "C",
            refs = arrayOf(intArrayOf(2), intArrayOf(3), intArrayOf(), intArrayOf()),
        )
        val result = graph.computeExactLocalCollapse(LocalApproxConfig(exactDepth = 1), log)

        assertEquals(4, result.entries.size)
        assertEquals(2, result.entries.filter { it.label.startsWith("A") }.sumOf { it.instanceCount })
        assertEquals(emptyList(), ShapeInvariantVerifier.verify(graph, result))
    }

    @Test
    fun `kernel threshold merges near neighborhoods and retains all residual edges`() {
        val graph = graph(
            "A", "A", "B", "C",
            refs = arrayOf(intArrayOf(2), intArrayOf(3), intArrayOf(), intArrayOf()),
        )
        val collapse = graph.computeApproximateLocalCollapse(
            LocalApproxConfig(
                exactDepth = 1,
                iterations = 0,
                radius = 1,
                threshold = 0.71,
                degreeWindow = 0,
            ),
            log,
        )

        assertEquals(3, collapse.approximate.entries.size)
        assertEquals(sqrt(0.5), collapse.stats.maxAcceptedDistance, 1e-12)
        val a = collapse.approximate.entries.single { it.label == "A" }
        val b = collapse.approximate.entries.single { it.label == "B" }
        val c = collapse.approximate.entries.single { it.label == "C" }
        assertEquals(2, a.instanceCount)
        assertEquals(1, collapse.approximate.edges.single { it.shapeId == a.id && it.childShapeId == b.id }.multiplicity)
        assertEquals(1, collapse.approximate.edges.single { it.shapeId == a.id && it.childShapeId == c.id }.multiplicity)
        assertEquals(emptyList(), ShapeInvariantVerifier.verify(graph, collapse.approximate))
    }

    @Test
    fun `distance below the threshold remains exact`() {
        val graph = graph(
            "A", "A", "B", "C",
            refs = arrayOf(intArrayOf(2), intArrayOf(3), intArrayOf(), intArrayOf()),
        )
        val collapse = graph.computeApproximateLocalCollapse(
            LocalApproxConfig(
                exactDepth = 1,
                iterations = 0,
                radius = 1,
                threshold = 0.70,
                degreeWindow = 0,
            ),
            log,
        )

        assertEquals(4, collapse.approximate.entries.size)
        assertEquals(1, collapse.stats.candidateComparisons)
    }

    @Test
    fun `exact duplicate chunks collapse before kernel matching`() {
        val graph = graph(
            "A", "A", "B",
            refs = arrayOf(intArrayOf(2), intArrayOf(2), intArrayOf()),
        )
        val collapse = graph.computeApproximateLocalCollapse(
            LocalApproxConfig(exactDepth = 1, threshold = 1.0),
            log,
        )

        assertEquals(2, collapse.stats.exactGroups)
        assertEquals(2, collapse.stats.approximateGroups)
        assertEquals(0, collapse.stats.candidateComparisons)
        assertEquals(2, collapse.approximate.entries.single { it.label == "A" }.instanceCount)
    }

    @Test
    fun `candidate filtering never merges different classes`() {
        val graph = graph(
            "A", "C", "B",
            refs = arrayOf(intArrayOf(2), intArrayOf(2), intArrayOf()),
        )
        val collapse = graph.computeApproximateLocalCollapse(
            LocalApproxConfig(exactDepth = 0, iterations = 0, radius = 1, threshold = 1.0),
            log,
        )

        assertEquals(3, collapse.stats.exactGroups)
        assertEquals(3, collapse.stats.approximateGroups)
        assertEquals(emptyList(), ShapeInvariantVerifier.verify(graph, collapse.approximate))
    }

    @Test
    fun `candidate limit bounds kernel comparisons`() {
        val classes = Array(10) { index -> if (index < 5) "A" else "L${index - 5}" }
        val refs = Array(10) { index -> if (index < 5) intArrayOf(index + 5) else intArrayOf() }
        val collapse = graph(*classes, refs = refs).computeApproximateLocalCollapse(
            LocalApproxConfig(
                exactDepth = 1,
                iterations = 0,
                radius = 1,
                threshold = 0.0,
                maxCandidates = 2,
                degreeWindow = 0,
            ),
            log,
        )

        assertEquals(collapse.stats.exactGroups, collapse.stats.approximateGroups)
        assertTrue(collapse.stats.candidateComparisons <= 5 * 2)
        assertTrue(collapse.stats.candidateCapReached > 0)
    }

    @Test
    fun `rooted feature maps honor the neighborhood cap`() {
        val graph = graph(
            "A", "B", "C", "D",
            refs = arrayOf(intArrayOf(1), intArrayOf(2), intArrayOf(3), intArrayOf()),
        )
        val collapse = graph.computeApproximateLocalCollapse(
            LocalApproxConfig(
                exactDepth = 0,
                iterations = 0,
                radius = 8,
                maxNeighborhoodNodes = 2,
            ),
            log,
        )

        assertEquals(2, collapse.stats.maxVectorNodes)
        assertEquals(2, collapse.stats.truncatedVectors)
    }

    @Test
    fun `approximate configuration rejects invalid bounds`() {
        assertFailsWith<IllegalArgumentException> { LocalApproxConfig(threshold = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { LocalApproxConfig(threshold = 1.1) }
        assertFailsWith<IllegalArgumentException> { LocalApproxConfig(maxCandidates = 0) }
        assertFailsWith<IllegalArgumentException> { LocalApproxConfig(maxNeighborhoodNodes = 0) }
    }

    private fun graph(vararg classes: String, refs: Array<IntArray>): ObjectGraph = ObjectGraph.of(
        classes = classes.map(::ClassName).toTypedArray(),
        shallow = ULongArray(classes.size) { 16UL },
        refs = refs,
    )
}

package shapes.analysis.local

import io.github.oshai.kotlinlogging.KotlinLogging
import shapes.LocalApproxConfig
import shapes.LocalVariantConfig
import shapes.LocalVariantMode
import shapes.analysis.findComponents
import shapes.analysis.relax
import shapes.graph.ClassName
import shapes.graph.ObjectGraph
import shapes.relaxation.ShapeRelaxationRules
import shapes.relaxation.StructuralRelaxation
import shapes.verification.ShapeInvariantVerifier
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalVariantsTest {
    private val log = KotlinLogging.logger {}

    @Test
    fun `down colors refine one level at a time`() {
        val graph = graph(
            "A", "A", "A", "B", "B", "B", "C", "D",
            refs = arrayOf(
                intArrayOf(3), intArrayOf(4), intArrayOf(5),
                intArrayOf(6), intArrayOf(6), intArrayOf(7),
                intArrayOf(), intArrayOf(),
            ),
        )
        val initial = graph.initialClassColors()
        val outgoing = Neighborhood.outgoing(graph)
        val down1 = outgoing.refine(graph, initial)
        val down2 = outgoing.refine(graph, down1.first)

        assertEquals(4, initial.distinct().size)
        assertEquals(5, down1.second, "B splits by its child class")
        assertEquals(6, down2.second, "A then splits by the two B roles")
        assertEquals(down1.first[0], down1.first[1])
        assertEquals(down1.first[3], down1.first[4])
        assertTrue(down1.first[3] != down1.first[5])
        assertEquals(down2.first[0], down2.first[1])
        assertTrue(down2.first[0] != down2.first[2])
    }

    @Test
    fun `class quotient retains every object and residual edge`() {
        val graph = graph(
            "A", "A", "B", "C",
            refs = arrayOf(intArrayOf(2, 3), intArrayOf(2), intArrayOf(), intArrayOf()),
        )
        val result = graph.localQuotient(graph.initialClassColors(), "class")
        val a = result.entries.single { it.label == "A" }
        val b = result.entries.single { it.label == "B" }
        val c = result.entries.single { it.label == "C" }

        assertEquals(2, a.instanceCount)
        assertEquals(2, result.edges.single { it.shapeId == a.id && it.childShapeId == b.id }.multiplicity)
        assertEquals(1, result.edges.single { it.shapeId == a.id && it.childShapeId == c.id }.multiplicity)
        assertTrue(a.edgesTotal)
        assertEquals(emptyList(), ShapeInvariantVerifier.verify(graph, result))
    }

    @Test
    fun `class-only hides children from WL keys but retains exact edge totals`() {
        val graph = graph(
            "A", "A", "B", "C",
            refs = arrayOf(intArrayOf(2), intArrayOf(3), intArrayOf(), intArrayOf()),
        )
        val relaxations = graph.relax(
            graph.findComponents(log),
            ShapeRelaxationRules(
                byClass = mapOf(ClassName("A") to StructuralRelaxation.CLASS_ONLY),
            ),
            log,
        )
        val result = graph.computeExactLocalCollapse(
            LocalApproxConfig(exactDepth = 1), log, relaxations,
        )

        val a = result.entries.single { it.label == "A" }
        val b = result.entries.single { it.label == "B" }
        val c = result.entries.single { it.label == "C" }
        assertEquals(2, a.instanceCount)
        assertEquals(1, result.edges.single { it.shapeId == a.id && it.childShapeId == b.id }.multiplicity)
        assertEquals(1, result.edges.single { it.shapeId == a.id && it.childShapeId == c.id }.multiplicity)
        assertEquals(emptyList(), ShapeInvariantVerifier.verify(graph, result))
    }

    @Test
    fun `set-children deduplicates child colors but retains exact multiplicities`() {
        val graph = graph(
            "A", "A", "B", "B", "B",
            refs = arrayOf(intArrayOf(2, 3), intArrayOf(4), intArrayOf(), intArrayOf(), intArrayOf()),
        )
        val relaxations = graph.relax(
            graph.findComponents(log),
            ShapeRelaxationRules(
                byClass = mapOf(ClassName("A") to StructuralRelaxation.SET_CHILDREN),
            ),
            log,
        )
        val result = graph.computeExactLocalCollapse(
            LocalApproxConfig(exactDepth = 1), log, relaxations,
        )

        val a = result.entries.single { it.label == "A" }
        val b = result.entries.single { it.label == "B" }
        assertEquals(2, a.instanceCount)
        assertEquals(3, b.instanceCount)
        assertEquals(3, result.edges.single { it.shapeId == a.id && it.childShapeId == b.id }.multiplicity)
        assertEquals(emptyList(), ShapeInvariantVerifier.verify(graph, result))
    }

    @Test
    fun `runner writes exactly one artifact for the selected mode`() {
        val graph = graph(
            "A", "A", "B", "C",
            refs = arrayOf(intArrayOf(2), intArrayOf(3), intArrayOf(), intArrayOf()),
        )
        for (mode in LocalVariantMode.entries) {
            val output = Files.createTempDirectory("shapes-$mode")
            try {
                graph.runLocalVariants(
                    LocalVariantConfig(
                        outputDirectory = output,
                        mode = mode,
                        inlineLambdas = false,
                        approximate = LocalApproxConfig(
                            exactDepth = 1, iterations = 0, radius = 1, threshold = 0.7,
                        ),
                    ),
                    log,
                    ShapeRelaxationRules(
                        byClass = mapOf(ClassName("A") to StructuralRelaxation.CLASS_ONLY),
                    ),
                )
                val artifacts = Files.newDirectoryStream(output).use { paths ->
                    paths.map { it.fileName.toString() }.filter { it.endsWith(".shp1") }
                }
                assertEquals(1, artifacts.size, "$mode emitted $artifacts")
                val expectedPrefix = when (mode) {
                    LocalVariantMode.CLASS -> "class"
                    LocalVariantMode.WL_EXACT -> "exact-d1"
                    LocalVariantMode.WL_APPROXIMATE -> "approx-"
                }
                assertTrue(artifacts.single().startsWith(expectedPrefix))
                val index = Files.readString(output.resolve("index.json"))
                assertTrue("\"shapes\":3" in index, "$mode did not apply class-only: $index")
            } finally {
                output.toFile().deleteRecursively()
            }
        }
    }

    private fun graph(vararg classes: String, refs: Array<IntArray>): ObjectGraph = ObjectGraph.of(
        classes = classes.map(::ClassName).toTypedArray(),
        shallow = ULongArray(classes.size) { 16UL },
        refs = refs,
    )
}

package shapes.graph

import shapes.analysis.findComponents
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ObjectGraphTest {
    @Test
    fun `class table cannot be mutated after graph construction`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("A"), ClassName("B")),
            shallow = ulongArrayOf(10U, 20U),
            refs = arrayOf(intArrayOf(), intArrayOf()),
        )

        @Suppress("UNCHECKED_CAST")
        val mutableClassNames = graph.classNames as MutableList<ClassName>
        assertFailsWith<UnsupportedOperationException> {
            mutableClassNames[0] = ClassName("Changed")
        }
        assertEquals(ClassName("A"), graph.className(0))
    }

    @Test
    fun `flat reference traversal preserves tarjan order with empty rows and folded leaves`() {
        val refs = arrayOf(
            intArrayOf(-1, 1, -2),
            intArrayOf(),
            intArrayOf(-2, 3, 1),
            intArrayOf(2, 4),
            intArrayOf(-1, 5),
            intArrayOf(),
            intArrayOf(0),
        )
        val objects = ObjectGraph.of(
            classes = Array(refs.size) { ClassName("N$it") },
            shallow = ULongArray(refs.size) { 5U },
            refs = refs,
        )
        val graph = object : AnalysisGraph by objects {
            override val leafShapes: List<LeafShapeAggregate> = List(2) { leafOrdinal ->
                LeafShapeAggregate(
                    classIndex = leafOrdinal,
                    instanceCount = 1,
                    shallowTotal = 0UL,
                    shallowMin = 0UL,
                    shallowMax = 0UL,
                    rootCount = 0,
                )
            }
        }

        var expectedStart = 0
        for (objectId in refs.indices) {
            val range = graph.referenceRange(objectId)
            assertEquals(expectedStart, range.start)
            assertEquals(expectedStart + refs[objectId].size, range.end)
            assertContentEquals(
                refs[objectId],
                IntArray(range.size) { graph.referenceAtFlat(range.start + it) },
            )
            expectedStart = range.end
        }

        val components = graph.findComponents()
        assertEquals(6, components.members.count)
        assertContentEquals(
            intArrayOf(1, 0, 4, 4, 3, 2, 5),
            IntArray(graph.size) { components.assignment.componentOf(it) },
        )
        val expectedMembers = arrayOf(
            intArrayOf(1),
            intArrayOf(0),
            intArrayOf(5),
            intArrayOf(4),
            intArrayOf(2, 3),
            intArrayOf(6),
        )
        for (componentId in expectedMembers.indices) {
            val actualMembers = IntArray(expectedMembers[componentId].size)
            var index = 0
            components.members.forEachMember(componentId) { actualMembers[index++] = it }
            assertContentEquals(expectedMembers[componentId], actualMembers, "component $componentId")
        }
    }
}

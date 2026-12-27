package shapes.analysis

import shapes.graph.AnalysisGraph
import shapes.graph.ClassName
import shapes.graph.LeafShapeAggregate
import shapes.graph.ObjectGraph
import shapes.relaxation.ShapeRelaxationRules
import shapes.relaxation.StructuralRelaxation
import shapes.synthetic.SyntheticObjectGraphs
import shapes.verification.ShapeInvariantVerifier
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShapeAnalysisTest {
    private fun analyze(graph: ObjectGraph, roots: IntArray): ShapeAnalysisResult =
        analyzePreselected(graph.select(roots))

    private fun analyzePreselected(graph: AnalysisGraph): ShapeAnalysisResult {
        val result = graph.analyzeShapes().result
        val violations = ShapeInvariantVerifier.verify(graph, result)
        assertTrue(violations.isEmpty(), "invariant violations:\n" + violations.joinToString("\n"))
        return result
    }

    private fun ShapeAnalysisResult.entry(label: String): ShapeEntry =
        entries.single { it.label == label }

    private fun ShapeAnalysisResult.hasEdge(
        fromLabel: String,
        toLabel: String,
        multiplicity: Long,
    ): Boolean {
        val source = entry(fromLabel)
        val target = entry(toLabel)
        return edges.any {
            it.shapeId == source.id && it.childShapeId == target.id && it.multiplicity == multiplicity
        }
    }

    @Test
    fun `identical subgraphs collapse to one shape`() {
        val builder = ObjectGraph.Builder()
        val firstLeaf = builder.addObject(ClassName("L"), 10U)
        val secondLeaf = builder.addObject(ClassName("L"), 10U)
        val firstParent = builder.addObject(ClassName("M"), 20U, intArrayOf(firstLeaf))
        val secondParent = builder.addObject(ClassName("M"), 20U, intArrayOf(secondLeaf))
        val result = analyze(builder.build(), intArrayOf(firstParent, secondParent))

        assertEquals(2, result.entries.size)
        assertEquals(2, result.entry("M").instanceCount)
        assertEquals(2, result.entry("L").instanceCount)
        assertEquals(mapOf(result.entry("M").id to 2L), result.rootsHistogram)
        assertTrue(result.hasEdge("M", "L", 1))
    }

    @Test
    fun `diamond keeps both edges to shared child`() {
        val builder = ObjectGraph.Builder()
        val shared = builder.addObject(ClassName("D"), 5U)
        val left = builder.addObject(ClassName("B"), 5U, intArrayOf(shared))
        val right = builder.addObject(ClassName("C"), 5U, intArrayOf(shared))
        val root = builder.addObject(ClassName("A"), 5U, intArrayOf(left, right))
        val result = analyze(builder.build(), intArrayOf(root))

        assertEquals(1, result.entry("D").instanceCount)
        assertTrue(result.hasEdge("B", "D", 1))
        assertTrue(result.hasEdge("C", "D", 1))
    }

    @Test
    fun `multi-edges are preserved`() {
        val builder = ObjectGraph.Builder()
        val firstX = builder.addObject(ClassName("X"), 5U)
        val secondX = builder.addObject(ClassName("X"), 5U)
        val y = builder.addObject(ClassName("Y"), 5U)
        val repeatedX = builder.addObject(ClassName("A"), 5U, intArrayOf(firstX, secondX))
        val differentChildren = builder.addObject(ClassName("A"), 5U, intArrayOf(firstX, y))
        val result = analyze(builder.build(), intArrayOf(repeatedX, differentChildren))

        val parentShapes = result.entries.filter { it.label == "A" }
        assertEquals(2, parentShapes.size)
        val repeatedShape = parentShapes.single { shape ->
            result.edges.any { it.shapeId == shape.id && it.multiplicity == 2L }
        }
        assertTrue(
            result.edges.any {
                it.shapeId == repeatedShape.id &&
                    it.childShapeId == result.entry("X").id &&
                    it.multiplicity == 2L
            }
        )
        assertTrue(
            result.edges.none {
                it.shapeId == repeatedShape.id && it.childShapeId == result.entry("Y").id
            }
        )
    }

    @Test
    fun `singleton keeps all children when scratch grows`() {
        val builder = ObjectGraph.Builder()
        val leaves = (0 until 65).map { index ->
            builder.addObject(ClassName("L$index"), 5U)
        }
        val root = builder.addObject(ClassName("R"), 5U, leaves.toIntArray())
        val result = analyze(builder.build(), intArrayOf(root))

        val source = result.entry("R")
        val childLabels = result.edges
            .filter { it.shapeId == source.id }
            .map { edge ->
                result.entries.single { it.id == edge.childShapeId }.label to edge.multiplicity
            }
            .sortedBy { it.first }
        assertEquals((0 until 65).map { "L$it" to 1L }.sortedBy { it.first }, childLabels)
    }

    @Test
    fun `shallow size is not part of the key`() {
        val builder = ObjectGraph.Builder()
        val small = builder.addObject(ClassName("byte[]"), 16U)
        val large = builder.addObject(ClassName("byte[]"), 1_000_000U)
        val result = analyze(builder.build(), intArrayOf(small, large))

        val entry = result.entry("byte[]")
        assertEquals(2, entry.instanceCount)
        assertEquals(16U, entry.shallowMin)
        assertEquals(1_000_000U, entry.shallowMax)
        assertEquals(1_000_016U, entry.shallowTotal)
    }

    @Test
    fun `back-pointer scc collapses when classes discretize members`() {
        val graph = ObjectGraph.of(
            classes = listOf("Child", "Parent", "Child", "Parent")
                .map(::ClassName)
                .toTypedArray(),
            shallow = ulongArrayOf(5U, 5U, 5U, 5U),
            refs = arrayOf(intArrayOf(1), intArrayOf(0), intArrayOf(3), intArrayOf(2)),
        )
        val result = analyze(graph, intArrayOf(1, 3))

        val cyclicShape = result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(4, cyclicShape.instanceCount)
        assertEquals(2, cyclicShape.sccInstanceSize)
        assertEquals(2, cyclicShape.rootCount)
        assertEquals(2, cyclicShape.internalEdgesPerInstance)
        assertEquals("scc[Child,Parent]", cyclicShape.label)
        assertTrue(cyclicShape.membersComplete)
        assertEquals(
            listOf(
                SccMemberEntry(ClassName("Child"), 1, listOf(SccMemberConnection(1, 1))),
                SccMemberEntry(ClassName("Parent"), 1, listOf(SccMemberConnection(0, 1))),
            ),
            cyclicShape.members,
        )
    }

    @Test
    fun `flattened graph preserves targets inside an SCC across merged source objects`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("A"), ClassName("B"), ClassName("C"), ClassName("C")),
            shallow = ulongArrayOf(5U, 5U, 5U, 5U),
            refs = arrayOf(intArrayOf(1), intArrayOf(0), intArrayOf(0), intArrayOf(1)),
        )
        val result = analyze(graph, intArrayOf(2, 3))
        val source = result.entry("C")
        val target = result.entry("scc[A,B]")
        val sourceFlat = result.flattenedNodes.indexOfFirst {
            it.shapeId == source.id && it.memberIndex == -1
        }
        val outgoing = result.flattenedEdges.filter { it.sourceNodeId == sourceFlat }
        val targets = outgoing.associate { edge ->
            val node = result.flattenedNodes[edge.targetNodeId]
            target.members!![node.memberIndex].className.name to edge.multiplicity
        }

        assertEquals(mapOf("A" to 1L, "B" to 1L), targets)
        val flatSource = result.flattenedNodes[sourceFlat]
        assertEquals(2, flatSource.instanceCount)
        assertEquals(10U, flatSource.shallowTotal)
        assertEquals(2, flatSource.rootCount)
    }

    @Test
    fun `flattened graph connects member groups between SCCs`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("A"), ClassName("B"), ClassName("X"), ClassName("Y")),
            shallow = ULongArray(4) { 5U },
            refs = arrayOf(
                intArrayOf(1),
                intArrayOf(0),
                intArrayOf(3, 0),
                intArrayOf(2, 1),
            ),
        )
        val result = analyze(graph, intArrayOf(2))
        val source = result.entry("scc[X,Y]")
        val target = result.entry("scc[A,B]")

        fun flatId(shape: ShapeEntry, className: String): Int {
            val memberIndex = shape.members!!.indexOfFirst { it.className.name == className }
            return result.flattenedNodes.indexOfFirst {
                it.shapeId == shape.id && it.memberIndex == memberIndex
            }
        }
        val x = flatId(source, "X")
        val y = flatId(source, "Y")
        val a = flatId(target, "A")
        val b = flatId(target, "B")
        assertTrue(result.flattenedEdges.any { it.sourceNodeId == x && it.targetNodeId == a })
        assertTrue(result.flattenedEdges.any { it.sourceNodeId == y && it.targetNodeId == b })
    }

    @Test
    fun `self-loop objects merge via scc path`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("N"), ClassName("N")),
            shallow = ulongArrayOf(7U, 7U),
            refs = arrayOf(intArrayOf(0), intArrayOf(1)),
        )
        val result = analyze(graph, intArrayOf(0, 1))

        val shape = result.entries.single()
        assertEquals(ShapeKind.SCC, shape.kind)
        assertEquals(2, shape.instanceCount)
        assertEquals(1, shape.internalEdgesPerInstance)
        assertEquals(
            listOf(SccMemberEntry(ClassName("N"), 1, listOf(SccMemberConnection(0, 1)))),
            shape.members,
        )
    }

    @Test
    fun `component numbering and member iteration follow tarjan completion order`() {
        val graph = ObjectGraph.of(
            classes = listOf("Root", "A", "B", "Self", "C", "D", "Leaf")
                .map(::ClassName)
                .toTypedArray(),
            shallow = ULongArray(7) { 5U },
            refs = arrayOf(
                intArrayOf(1, 2),
                intArrayOf(2),
                intArrayOf(1),
                intArrayOf(3),
                intArrayOf(5),
                intArrayOf(4),
                intArrayOf(),
            ),
        )

        val components = graph.findComponents()
        assertEquals(5, components.members.count)
        assertContentEquals(
            intArrayOf(1, 0, 0, 2, 3, 3, 4),
            IntArray(graph.size) { components.assignment.componentOf(it) },
        )
        val expectedMembers = arrayOf(
            intArrayOf(1, 2),
            intArrayOf(0),
            intArrayOf(3),
            intArrayOf(4, 5),
            intArrayOf(6),
        )
        for (componentId in expectedMembers.indices) {
            assertEquals(expectedMembers[componentId].size, components.members.size(componentId))
            val actualMembers = IntArray(expectedMembers[componentId].size)
            var index = 0
            components.members.forEachMember(componentId) { actualMembers[index++] = it }
            assertContentEquals(expectedMembers[componentId], actualMembers, "component $componentId")
        }
    }

    @Test
    fun `scc member graph folds only parallel refs not distinct connections`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("A"), ClassName("B")),
            shallow = ulongArrayOf(5U, 5U),
            refs = arrayOf(intArrayOf(1, 1), intArrayOf(0)),
        )
        val result = analyze(graph, intArrayOf(0))

        val shape = result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(3, shape.internalEdgesPerInstance)
        assertEquals(
            listOf(
                SccMemberEntry(ClassName("A"), 1, listOf(SccMemberConnection(1, 2))),
                SccMemberEntry(ClassName("B"), 1, listOf(SccMemberConnection(0, 1))),
            ),
            shape.members,
        )
    }

    @Test
    fun `symmetric same-class cycles merge via fixpoint signature`() {
        val graph = ObjectGraph.of(
            classes = Array(6) { ClassName("N") },
            shallow = ULongArray(6) { 5U },
            refs = arrayOf(
                intArrayOf(1), intArrayOf(2), intArrayOf(0),
                intArrayOf(4), intArrayOf(5), intArrayOf(3),
            ),
        )
        val result = analyze(graph, intArrayOf(0, 3))

        val shape = result.entries.single()
        assertEquals(6, shape.instanceCount)
        assertEquals(3, shape.sccInstanceSize)
        assertEquals(3, shape.internalEdgesPerInstance)
        // The three indistinguishable members collapse into one ×3 group.
        assertEquals("scc[N×3]", shape.label)
        assertEquals(
            listOf(SccMemberEntry(ClassName("N"), 3, listOf(SccMemberConnection(0, 1)))),
            shape.members,
        )
        assertTrue(shape.membersComplete)
    }

    @Test
    fun `synthetic modules collapse and share one leaf`() {
        val (graph, roots) = SyntheticObjectGraphs.modules(500)
        val result = analyze(graph, roots)

        assertEquals(graph.size.toLong(), result.reachableObjectCount)
        assertEquals(6, result.entries.size)
        assertEquals(mapOf(result.entry("synth.Module").id to 500L), result.rootsHistogram)
        assertEquals(1, result.entry("synth.SharedProps").instanceCount)
        assertEquals(500, result.entry("synth.Module").instanceCount)
        assertTrue(result.hasEdge("synth.Config", "synth.SharedProps", 1))
    }

    @Test
    fun `two runs produce identical digests and edges`() {
        val (graph, roots) = SyntheticObjectGraphs.modules(100)
        val first = graph.select(roots).analyzeShapes().result
        val second = graph.select(roots).analyzeShapes().result

        assertEquals(first.entries.map { it.digest }, second.entries.map { it.digest })
        assertEquals(first.edges, second.edges)
        assertEquals(first.rootsHistogram, second.rootsHistogram)
    }

    @Test
    fun `preselected scope keeps disconnected objects without making them roots`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("Root"), ClassName("Detached")),
            shallow = ulongArrayOf(8U, 24U),
            refs = arrayOf(intArrayOf(), intArrayOf()),
            roots = intArrayOf(0),
        )
        val result = graph.analyzeShapes().result

        assertEquals(2, result.reachableObjectCount)
        assertEquals(32U, result.entries.sumOf { it.shallowTotal })
        assertEquals(1, result.entries.sumOf { it.rootCount })
        assertEquals(0, result.entry("Detached").rootCount)
    }

    @Test
    fun `heap-wide analysis needs no class roots`() {
        val graph = ObjectGraph.of(
            classes = arrayOf(ClassName("A"), ClassName("B")),
            shallow = ulongArrayOf(8U, 24U),
            refs = arrayOf(intArrayOf(1), intArrayOf()),
        )
        val result = graph.analyzeShapes().result

        assertEquals(2, result.reachableObjectCount)
        assertEquals(32U, result.entries.sumOf { it.shallowTotal })
        assertEquals(0, result.entries.sumOf { it.rootCount })
        assertTrue(result.rootsHistogram.isEmpty())
    }

    @Test
    fun `unreachable objects are out of scope`() {
        val builder = ObjectGraph.Builder()
        builder.addObject(ClassName("Stray"), 1000U)
        val leaf = builder.addObject(ClassName("L"), 10U)
        val root = builder.addObject(ClassName("M"), 20U, intArrayOf(leaf))
        val result = analyze(builder.build(), intArrayOf(root))

        assertEquals(2, result.reachableObjectCount)
        assertTrue(result.entries.none { it.label == "Stray" })
    }

    private class FoldedLeafGraph(
        private val delegate: ObjectGraph,
        override val leafShapes: List<LeafShapeAggregate>,
    ) : AnalysisGraph by delegate {
        private val foldedObjectCount = leafShapes.sumOf { it.instanceCount }
        override val totalObjectCount = delegate.totalObjectCount + foldedObjectCount
        override val sourceObjectCount = delegate.sourceObjectCount + foldedObjectCount
    }

    /** [ringCount] rings of [size] objects each; [classOf] picks the class per position. */
    private fun ringGraph(
        ringCount: Int,
        size: Int,
        classOf: (ring: Int, position: Int) -> ClassName,
    ): ObjectGraph {
        val total = ringCount * size
        val classes = Array(total) { classOf(it / size, it % size) }
        val shallow = ULongArray(total) { 16U }
        val refs = Array(total) { index ->
            val base = (index / size) * size
            intArrayOf(base + (index % size + 1) % size)
        }
        return ObjectGraph.of(classes, shallow, refs)
    }

    @Test
    fun `isomorphic large sccs merge on the lazy path`() {
        // Two identical 2048-member alternating X/Y rings: above the lazy-WL
        // threshold, same invariant signature and stored ordered structure.
        // The exact duplicate fast path must merge them without WL.
        val x = ClassName("X")
        val y = ClassName("Y")
        val graph = ringGraph(ringCount = 2, size = 2048) { _, position ->
            if (position % 2 == 0) x else y
        }
        val result = analyze(graph, intArrayOf(0, 2048))

        val sccEntries = result.entries.filter { it.sccInstanceSize > 1 }
        assertEquals(1, sccEntries.size)
        val entry = sccEntries.single()
        assertEquals(4096, entry.instanceCount)
        assertEquals(2048, entry.sccInstanceSize)
        assertEquals(2, entry.rootCount)
        // Lazy-path payload is the WL quotient: X×1024 and Y×1024 groups.
        assertTrue(entry.membersComplete)
        assertEquals(listOf(1024, 1024), entry.members?.map { it.memberCount })
        assertEquals(2048, entry.internalEdgesPerInstance)
    }

    @Test
    fun `ordered large duplicates preserve parallel internal and external edges`() {
        val memberCount = 2048
        val nodeClass = ClassName("N")
        val leafClass = ClassName("L")
        val leafId = memberCount * 2
        val graph = ObjectGraph.of(
            classes = Array(leafId + 1) { if (it < leafId) nodeClass else leafClass },
            shallow = ULongArray(leafId + 1) { 5U },
            refs = Array(leafId + 1) { objectId ->
                if (objectId == leafId) {
                    intArrayOf()
                } else {
                    val ringBase = objectId / memberCount * memberCount
                    val next = ringBase + (objectId % memberCount + 1) % memberCount
                    intArrayOf(next, next, leafId, leafId)
                }
            },
        )
        val result = analyze(graph, intArrayOf(0, memberCount))

        val scc = result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(2L * memberCount, scc.instanceCount)
        assertEquals(memberCount, scc.sccInstanceSize)
        assertEquals(2 * memberCount, scc.internalEdgesPerInstance)
        assertTrue(scc.membersComplete)
        val outgoing = result.edges.single { it.shapeId == scc.id }
        assertEquals(result.entry("L").id, outgoing.childShapeId)
        assertEquals(2L * memberCount, outgoing.multiplicity)
    }

    @Test
    fun `member-order mismatches still merge through WL`() {
        val memberCount = 2048
        val x = ClassName("X")
        val y = ClassName("Y")
        val graph = ringGraph(ringCount = 2, size = memberCount) { ring, position ->
            // The second ring's class blocks are rotated by one member. An
            // identity-order comparison therefore fails despite isomorphism.
            val rotatedPosition = (position - ring + memberCount) % memberCount
            if (rotatedPosition < memberCount / 2) x else y
        }
        val result = analyze(graph, intArrayOf(0, memberCount))

        val scc = result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(2L * memberCount, scc.instanceCount)
        assertEquals(memberCount, scc.sccInstanceSize)
        assertEquals(2, scc.rootCount)
    }

    @Test
    fun `reference-order mismatches merge through exact reordered adjudication`() {
        val memberCount = 2048
        val nodeClass = ClassName("N")
        val leftClass = ClassName("Left")
        val rightClass = ClassName("Right")
        val leftId = memberCount * 2
        val rightId = leftId + 1
        val graph = ObjectGraph.of(
            classes = Array(rightId + 1) {
                when (it) {
                    leftId -> leftClass
                    rightId -> rightClass
                    else -> nodeClass
                }
            },
            shallow = ULongArray(rightId + 1) { 5U },
            refs = Array(rightId + 1) { objectId ->
                if (objectId >= leftId) {
                    intArrayOf()
                } else {
                    val ring = objectId / memberCount
                    val ringBase = ring * memberCount
                    val next = ringBase + (objectId % memberCount + 1) % memberCount
                    val firstLeaf = if (ring == 0) leftId else rightId
                    val secondLeaf = if (ring == 0) rightId else leftId
                    intArrayOf(next, firstLeaf, secondLeaf)
                }
            },
        )
        val result = analyze(graph, intArrayOf(0, memberCount))

        val scc = result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(2L * memberCount, scc.instanceCount)
        assertEquals(memberCount, scc.sccInstanceSize)
        for (leafLabel in listOf("Left", "Right")) {
            val leafIdInResult = result.entry(leafLabel).id
            assertTrue(
                result.edges.any {
                    it.shapeId == scc.id &&
                        it.childShapeId == leafIdInResult &&
                        it.multiplicity == memberCount.toLong()
                }
            )
        }
    }

    @Test
    fun `parallel canonicalization drains candidates before an early match`() {
        val memberCount = 4096
        val ringCount = 4
        val leafBase = memberCount * ringCount
        val nodeClass = ClassName("N")
        val graph = ObjectGraph.of(
            classes = Array(leafBase + memberCount) { objectId ->
                if (objectId < leafBase) nodeClass else ClassName("Leaf${objectId - leafBase}")
            },
            shallow = ULongArray(leafBase + memberCount) { 5U },
            refs = Array(leafBase + memberCount) { objectId ->
                if (objectId >= leafBase) {
                    intArrayOf()
                } else {
                    val ring = objectId / memberCount
                    val ringBase = ring * memberCount
                    val position = objectId % memberCount
                    val next = ringBase + (position + 1) % memberCount
                    val second = when (ring) {
                        1 -> ringBase + (position + 2) % memberCount
                        2 -> ringBase + (position + memberCount - 1) % memberCount
                        else -> next
                    }
                    val leafPosition = if (ring == ringCount - 1) {
                        (position + 17) % memberCount
                    } else {
                        position
                    }
                    intArrayOf(next, second, leafBase + leafPosition)
                }
            },
        )
        val result = analyze(graph, IntArray(ringCount) { it * memberCount })

        val sccs = result.entries.filter { it.kind == ShapeKind.SCC }
        assertEquals(3, sccs.size)
        val merged = sccs.single { it.instanceCount == 2L * memberCount }
        assertTrue(sccs.all { it.sccInstanceSize == memberCount })
        assertTrue(sccs.all { it.internalEdgesPerInstance == 2 * memberCount })
        assertTrue(merged.membersComplete)
        assertEquals(memberCount, result.edges.count { it.shapeId == merged.id })
    }

    @Test
    fun `ordered large duplicates resolve folded leaf targets by shape id`() {
        val memberCount = 2048
        val nodeClass = ClassName("N")
        val leafClass = ClassName("L")
        val builder = ObjectGraph.Builder(expectedObjectCount = memberCount * 2)
        val nodeClassIndex = builder.classIndex(nodeClass)
        val leafClassIndex = builder.classIndex(leafClass)
        for (objectId in 0 until memberCount * 2) {
            val ringBase = objectId / memberCount * memberCount
            val next = ringBase + (objectId % memberCount + 1) % memberCount
            builder.addObject(nodeClassIndex, 5U, intArrayOf(next, -1))
        }
        val delegate = builder.build(roots = intArrayOf(0, memberCount))
        val graph = FoldedLeafGraph(
            delegate,
            listOf(
                LeafShapeAggregate(
                    classIndex = leafClassIndex,
                    instanceCount = 1,
                    shallowTotal = 5UL,
                    shallowMin = 5UL,
                    shallowMax = 5UL,
                    rootCount = 0,
                ),
            ),
        )
        val result = analyzePreselected(graph)

        val scc = result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(2L * memberCount, scc.instanceCount)
        assertEquals(memberCount, scc.sccInstanceSize)
        val outgoing = result.edges.single { it.shapeId == scc.id }
        assertEquals(result.entry("L").id, outgoing.childShapeId)
        assertEquals(memberCount.toLong(), outgoing.multiplicity)
        assertEquals(1, result.entry("L").instanceCount)
    }

    @Test
    fun `large set-children scc deduplicates each member exactly once`() {
        val memberCount = 2048
        val nodeClass = ClassName("N")
        val leafClass = ClassName("L")
        val graph = ObjectGraph.of(
            classes = Array(memberCount + 1) { if (it < memberCount) nodeClass else leafClass },
            shallow = ULongArray(memberCount + 1) { 5U },
            refs = Array(memberCount + 1) { objectId ->
                if (objectId == memberCount) {
                    intArrayOf()
                } else {
                    intArrayOf((objectId + 1) % memberCount, memberCount, memberCount)
                }
            },
        )
        val analysis = graph.select(intArrayOf(0)).analyzeShapes(
            ShapeRelaxationRules(mapOf(nodeClass to StructuralRelaxation.SET_CHILDREN)),
        )

        val scc = analysis.result.entries.single { it.kind == ShapeKind.SCC }
        val leaf = analysis.result.entry("L")
        val outgoing = analysis.result.edges.single { it.shapeId == scc.id }
        assertEquals(leaf.id, outgoing.childShapeId)
        assertEquals(memberCount.toLong(), outgoing.multiplicity)
        assertEquals(memberCount.toLong(), analysis.shapes.relaxationStats.relaxedObjects)
        assertEquals(memberCount.toLong(), analysis.shapes.relaxationStats.setChildrenHiddenEdges)
        assertEquals(0, analysis.shapes.relaxationStats.classOnlyHiddenEdges)
        assertEquals(0, analysis.shapes.relaxationStats.setChildrenConcealedObjects)
    }

    @Test
    fun `ordered set-children comparison normalizes duplicate external references`() {
        val memberCount = 2048
        val nodeClass = ClassName("N")
        val leafClass = ClassName("L")
        val leafId = memberCount * 2
        val graph = ObjectGraph.of(
            classes = Array(leafId + 1) { if (it < leafId) nodeClass else leafClass },
            shallow = ULongArray(leafId + 1) { 5U },
            refs = Array(leafId + 1) { objectId ->
                if (objectId == leafId) {
                    intArrayOf()
                } else {
                    val ring = objectId / memberCount
                    val ringBase = ring * memberCount
                    val next = ringBase + (objectId % memberCount + 1) % memberCount
                    if (ring == 0) intArrayOf(next, leafId, leafId) else intArrayOf(next, leafId)
                }
            },
        )
        val selected = graph.select(intArrayOf(0, memberCount))
        val analysis = selected.analyzeShapes(
            ShapeRelaxationRules(mapOf(nodeClass to StructuralRelaxation.SET_CHILDREN)),
        )

        val scc = analysis.result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(2L * memberCount, scc.instanceCount)
        assertEquals(memberCount, scc.sccInstanceSize)
        val outgoing = analysis.result.edges.single { it.shapeId == scc.id }
        assertEquals(analysis.result.entry("L").id, outgoing.childShapeId)
        assertEquals(memberCount.toLong(), outgoing.multiplicity)
        assertEquals(2L * memberCount, analysis.shapes.relaxationStats.relaxedObjects)
        assertEquals(memberCount.toLong(), analysis.shapes.relaxationStats.setChildrenHiddenEdges)
        assertEquals(0, analysis.shapes.relaxationStats.classOnlyHiddenEdges)
    }

    @Test
    fun `ordered class-only comparison ignores concealed external references`() {
        val memberCount = 2048
        val nodeClass = ClassName("N")
        val leafClass = ClassName("L")
        val leafId = memberCount * 2
        val graph = ObjectGraph.of(
            classes = Array(leafId + 1) { if (it < leafId) nodeClass else leafClass },
            shallow = ULongArray(leafId + 1) { 5U },
            refs = Array(leafId + 1) { objectId ->
                if (objectId == leafId) {
                    intArrayOf()
                } else {
                    val ring = objectId / memberCount
                    val ringBase = ring * memberCount
                    val next = ringBase + (objectId % memberCount + 1) % memberCount
                    if (ring == 0) intArrayOf(next, leafId) else intArrayOf(next, leafId, leafId)
                }
            },
        )
        val selected = graph.select(intArrayOf(0, memberCount))
        val analysis = selected.analyzeShapes(
            ShapeRelaxationRules(mapOf(nodeClass to StructuralRelaxation.CLASS_ONLY)),
        )

        val scc = analysis.result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(2L * memberCount, scc.instanceCount)
        assertEquals(memberCount, scc.sccInstanceSize)
        assertEquals(memberCount, scc.internalEdgesPerInstance)
        assertTrue(analysis.result.edges.none { it.shapeId == scc.id })
        assertEquals(3L * memberCount, analysis.shapes.relaxationStats.classOnlyHiddenEdges)
    }

    @Test
    fun `same-signature non-isomorphic large sccs stay distinct`() {
        // Both rings have 1024 X + 1024 Y members and 2048 internal edges, so
        // the lazy signatures collide; the wiring differs (alternating XYXY vs
        // two blocks XX..YY), so WL adjudication must keep them distinct.
        val x = ClassName("X")
        val y = ClassName("Y")
        val graph = ringGraph(ringCount = 2, size = 2048) { ring, position ->
            val isX = if (ring == 0) position % 2 == 0 else position < 1024
            if (isX) x else y
        }
        val result = analyze(graph, intArrayOf(0, 2048))

        val sccEntries = result.entries.filter { it.sccInstanceSize > 1 }
        assertEquals(2, sccEntries.size)
        assertTrue(sccEntries.all { it.instanceCount == 2048L && it.sccInstanceSize == 2048 })
        assertTrue(sccEntries[0].digest != sccEntries[1].digest)
    }
}

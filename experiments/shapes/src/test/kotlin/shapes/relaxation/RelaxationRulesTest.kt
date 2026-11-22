package shapes.relaxation

import shapes.analysis.ShapeKind
import shapes.analysis.analyzeShapes
import shapes.graph.ClassName
import shapes.graph.ObjectGraph
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RelaxationRulesTest {
    @Test
    fun `parse requires a reason`() {
        assertFailsWith<IllegalArgumentException> {
            RelaxationRulesTsvParser.parse("com.example.Foo\tclass-only")
        }
        assertFailsWith<IllegalArgumentException> {
            RelaxationRulesTsvParser.parse("com.example.Foo\tclass-only\t")
        }
        assertFailsWith<IllegalStateException> {
            RelaxationRulesTsvParser.parse("com.example.Foo\tunknown\treason")
        }
    }

    @Test
    fun `parse reads both structural levels`() {
        val rules = RelaxationRulesTsvParser.parse(
            "# comment\n\ncom.example.Foo\tclass-only\thides state below Foo\n" +
                "com.example.Bar\tset-children\tmultiplicity is noise below Bar\n"
        )
        assertEquals(
            mapOf(
                ClassName("com.example.Foo") to StructuralRelaxation.CLASS_ONLY,
                ClassName("com.example.Bar") to StructuralRelaxation.SET_CHILDREN,
            ),
            rules.shapeRules.byClass,
        )
    }

    @Test
    fun `parse reads regex rules`() {
        val rules = RelaxationRulesTsvParser.parse(
            "regex:jdk\\.jfr\\..*\tclass-only\trecorder infrastructure\n" +
                "com.example.Foo\tset-children\texact rule\n"
        )
        assertEquals(1, rules.shapeRules.byPattern.size)
        assertEquals(StructuralRelaxation.CLASS_ONLY, rules.shapeRules.byPattern.single().relaxation)
        assertTrue(rules.shapeRules.byPattern.single().pattern.matches("jdk.jfr.EventType"))

        assertFailsWith<IllegalStateException> {
            RelaxationRulesTsvParser.parse("regex:a[\tclass-only\tbroken pattern")
        }
        // conceal-field accepts regex classes (codegen field families).
        val concealByPattern = RelaxationRulesTsvParser.parse(
            "regex:.*_Generated\tconceal-field:_svc_\tcodegen service field\n" +
                "regex:.*_Generated\tconceal-field:_owner_\tcodegen owner field"
        ).fieldConcealmentRules.fieldsByPattern.single()
        assertTrue(concealByPattern.pattern.matches("com.example.Foo_Generated"))
        assertEquals(setOf("_owner_", "_svc_"), concealByPattern.fields)
        assertFailsWith<IllegalArgumentException> {
            RelaxationRulesTsvParser.parse(
                "regex:a.*\tconceal-field:x\tone\nregex:a.*\tconceal-field:x\tduplicate"
            )
        }
        assertFailsWith<IllegalArgumentException> {
            RelaxationRulesTsvParser.parse(
                "regex:a.*\tclass-only\tone\nregex:a.*\tset-children\tconflict"
            )
        }
        // conceal-field:* means every reference field.
        val concealAll = RelaxationRulesTsvParser.parse(
            "regex:com\\.example\\.internal\\..*\tconceal-field:*\tservice package"
        ).fieldConcealmentRules.fieldsByPattern.single()
        assertTrue(concealAll.pattern.matches("com.example.internal.X"))
        assertEquals(setOf(FieldConcealmentRules.ALL_FIELDS), concealAll.fields)
    }

    @Test
    fun `regex rules resolve after exact rules in file order and report zero matches`() {
        val rules = RelaxationRulesTsvParser.parse(
            "com.example.special.Node\tset-children\texact beats regex\n" +
                "regex:com\\.example\\.special\\..*\tclass-only\tfirst matching regex wins\n" +
                "regex:com\\.example\\..*\tset-children\tbroader fallback\n" +
                "regex:com\\.absent\\..*\tclass-only\tmatches nothing here\n"
        )
        val classNames = listOf(
            ClassName("com.example.special.Node"),
            ClassName("com.example.special.Leaf"),
            ClassName("com.example.Other"),
            ClassName("org.unrelated.Thing"),
        )
        val unmatched = mutableListOf<String>()
        val policy = ShapeRelaxationPolicy(rules.shapeRules, classNames) { unmatched.add(it.name) }

        assertEquals(StructuralRelaxation.SET_CHILDREN, policy.relaxationOf(0))
        assertEquals(StructuralRelaxation.CLASS_ONLY, policy.relaxationOf(1))
        assertEquals(StructuralRelaxation.SET_CHILDREN, policy.relaxationOf(2))
        assertEquals(StructuralRelaxation.EXACT, policy.relaxationOf(3))
        assertEquals(listOf("regex:com\\.absent\\..*"), unmatched)
    }

    @Test
    fun `parse reads conceal-field rules`() {
        val rules = RelaxationRulesTsvParser.parse(
            "com.example.Foo\tconceal-field:lazyCache\tlazy field\n" +
                "com.example.Foo\tconceal-field:otherLazy\tsecond lazy field\n" +
                "com.example.Bar\tclass-only\tclass rule\n"
        )
        assertEquals(
            mapOf(ClassName("com.example.Foo") to setOf("lazyCache", "otherLazy")),
            rules.fieldConcealmentRules.fieldsByClass,
        )
        assertEquals(
            mapOf(ClassName("com.example.Bar") to StructuralRelaxation.CLASS_ONLY),
            rules.shapeRules.byClass,
        )
        assertFailsWith<IllegalArgumentException> {
            RelaxationRulesTsvParser.parse("com.example.Foo\tconceal-field:\treason")
        }
    }

    @Test
    fun `cascade folds unobservable rows below concealed edges to class rows`() {
        val builder = ObjectGraph.Builder()
        val x = builder.addObject(ClassName("X"), 8U)
        val y = builder.addObject(ClassName("Y"), 8U)
        // two maps with different contents, reachable only through class-only caches
        val ghostMap1 = builder.addObject(ClassName("Map"), 16U, intArrayOf(x))
        val ghostMap2 = builder.addObject(ClassName("Map"), 16U, intArrayOf(y, y))
        val cache1 = builder.addObject(ClassName("Cache"), 16U, intArrayOf(ghostMap1))
        val cache2 = builder.addObject(ClassName("Cache"), 16U, intArrayOf(ghostMap2))
        // a third map observed through an exact owner keeps exact identity
        val observedMap = builder.addObject(ClassName("Map"), 16U, intArrayOf(x, x, x))
        val root = builder.addObject(
            ClassName("Root"),
            24U,
            intArrayOf(cache1, cache2, observedMap),
        )
        val analysis = builder.build().select(intArrayOf(root)).analyzeShapes(
            rules(ClassName("Cache") to StructuralRelaxation.CLASS_ONLY),
        )

        val result = analysis.result

        val mapRows = result.entries.filter { it.label == "Map" }
        assertEquals(2, mapRows.size)
        // the two ghost maps merged into one class row despite different contents
        assertEquals(2, mapRows.single { it.kind == ShapeKind.LEAF }.instanceCount)
        assertEquals(1, mapRows.single { it.kind != ShapeKind.LEAF }.instanceCount)
    }

    @Test
    fun `class-only merges state differences below the relaxed object`() {
        val builder = ObjectGraph.Builder()
        val firstState = builder.addObject(ClassName("State"), 10U)
        val secondState = builder.addObject(ClassName("State"), 10U)
        val firstRelaxed = builder.addObject(ClassName("Relaxed"), 20U, intArrayOf(firstState))
        val secondRelaxed = builder.addObject(ClassName("Relaxed"), 20U, intArrayOf(secondState))
        val firstRoot = builder.addObject(ClassName("Root"), 30U, intArrayOf(firstRelaxed))
        val secondRoot = builder.addObject(ClassName("Root"), 30U, intArrayOf(secondRelaxed))
        val analysis = builder.build().select(intArrayOf(firstRoot, secondRoot)).analyzeShapes(
            rules(ClassName("Relaxed") to StructuralRelaxation.CLASS_ONLY),
        )

        val result = analysis.result
        val stats = analysis.shapes.relaxationStats

        assertEquals(1, result.entries.count { it.label == "Relaxed" })
        assertEquals(1, result.entries.count { it.label == "Root" })
        assertEquals(2, result.entries.single { it.label == "Relaxed" }.instanceCount)
        assertEquals(2, result.entries.single { it.label == "State" }.instanceCount)
        assertEquals(2, stats.classOnlyHiddenEdges)
        assertEquals(0, stats.setChildrenHiddenEdges)
        // 2 rule-relaxed Relaxed objects + 2 States cascade-relaxed below them
        assertEquals(4, stats.relaxedObjects)
        assertTrue(result.edges.none { result.entries[it.shapeId].label == "Relaxed" })
    }

    @Test
    fun `class-only does not merge different classes`() {
        val builder = ObjectGraph.Builder()
        val state = builder.addObject(ClassName("State"), 10U)
        val first = builder.addObject(ClassName("RelaxedA"), 20U, intArrayOf(state))
        val second = builder.addObject(ClassName("RelaxedB"), 20U)
        val root = builder.addObject(ClassName("Root"), 30U, intArrayOf(first, second))
        val result = builder.build().select(intArrayOf(root)).analyzeShapes(
            ShapeRelaxationRules(
                mapOf(
                    ClassName("RelaxedA") to StructuralRelaxation.CLASS_ONLY,
                    ClassName("RelaxedB") to StructuralRelaxation.CLASS_ONLY,
                )
            ),
        ).result
        assertEquals(2, result.entries.count { it.label.startsWith("Relaxed") })
    }

    @Test
    fun `set-children collapses multiplicities only`() {
        val builder = ObjectGraph.Builder()
        val x = builder.addObject(ClassName("X"), 5U)
        val first = builder.addObject(ClassName("M"), 10U, intArrayOf(x, x))
        val second = builder.addObject(ClassName("M"), 10U, intArrayOf(x))
        val root = builder.addObject(ClassName("R"), 10U, intArrayOf(first, second))
        val graph = builder.build().select(intArrayOf(root))

        val exact = graph.analyzeShapes().result
        assertEquals(2, exact.entries.count { it.label == "M" })

        val relaxedAnalysis = graph.analyzeShapes(
            rules(ClassName("M") to StructuralRelaxation.SET_CHILDREN),
        )
        val relaxed = relaxedAnalysis.result
        assertEquals(1, relaxed.entries.count { it.label == "M" })
        assertEquals(2, relaxed.entries.single { it.label == "M" }.instanceCount)
        assertEquals(1, relaxedAnalysis.shapes.relaxationStats.setChildrenHiddenEdges)

        val otherBuilder = ObjectGraph.Builder()
        val otherX = otherBuilder.addObject(ClassName("X"), 5U)
        val y = otherBuilder.addObject(ClassName("Y"), 5U)
        val xParent = otherBuilder.addObject(ClassName("M"), 10U, intArrayOf(otherX, otherX))
        val yParent = otherBuilder.addObject(ClassName("M"), 10U, intArrayOf(y))
        val otherRoot = otherBuilder.addObject(ClassName("R"), 10U, intArrayOf(xParent, yParent))
        val differentChildren = otherBuilder.build().select(intArrayOf(otherRoot)).analyzeShapes(
            rules(ClassName("M") to StructuralRelaxation.SET_CHILDREN),
        ).result
        assertEquals(2, differentChildren.entries.count { it.label == "M" })
    }

    @Test
    fun `set-children quotients the whole SCC`() {
        val graph = ObjectGraph.of(
            classes = listOf("C", "C", "S", "S", "C", "C", "S", "S", "S")
                .map(::ClassName)
                .toTypedArray(),
            shallow = ULongArray(9) { 5U },
            refs = arrayOf(
                intArrayOf(1),
                intArrayOf(0, 2, 3),
                intArrayOf(1),
                intArrayOf(1),
                intArrayOf(5),
                intArrayOf(4, 6, 7, 8),
                intArrayOf(5),
                intArrayOf(5),
                intArrayOf(5),
            ),
        ).select(intArrayOf(0, 4))
        val exact = graph.analyzeShapes().result
        assertEquals(2, exact.entries.count { it.kind == ShapeKind.SCC })

        val analysis = graph.analyzeShapes(
            rules(ClassName("C") to StructuralRelaxation.SET_CHILDREN),
        )
        val relaxed = analysis.result
        val scc = relaxed.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(3, scc.sccInstanceSize)
        assertEquals(2, scc.instanceCount / scc.sccInstanceSize)
        assertEquals(3, scc.members?.size)
        assertEquals(4, scc.members.orEmpty().sumOf { member ->
            member.internalConnections.sumOf { it.multiplicity }
        })
        assertTrue(analysis.shapes.relaxationStats.setChildrenHiddenEdges > 0)
    }

    @Test
    fun `relaxation applies inside scc members`() {
        val graph = ObjectGraph.of(
            classes = listOf("A", "B", "S", "X", "A", "B", "S")
                .map(::ClassName)
                .toTypedArray(),
            shallow = ULongArray(7) { 5U },
            refs = arrayOf(
                intArrayOf(1, 2),
                intArrayOf(0),
                intArrayOf(3),
                intArrayOf(),
                intArrayOf(5, 6),
                intArrayOf(4),
                intArrayOf(),
            ),
        ).select(intArrayOf(0, 4))
        val exact = graph.analyzeShapes().result
        assertEquals(2, exact.entries.count { it.kind == ShapeKind.SCC })

        val analysis = graph.analyzeShapes(
            rules(ClassName("A") to StructuralRelaxation.CLASS_ONLY),
        )
        val relaxed = analysis.result
        val scc = relaxed.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(4, scc.instanceCount)
        assertEquals(2, scc.internalEdgesPerInstance)
        assertEquals(2, scc.members.orEmpty().sumOf { member ->
            member.internalConnections.sumOf { it.multiplicity }
        })
        // A's two concealed S edges + the cascade-relaxed S's edge to X
        assertEquals(3, analysis.shapes.relaxationStats.classOnlyHiddenEdges)
        // 2 rule-relaxed A members + S, S, X cascade-relaxed below them
        assertEquals(5, analysis.shapes.relaxationStats.relaxedObjects)
    }

    @Test
    fun `class-only singleton without self-loop interns as leaf with exact hidden-edge counters`() {
        val analysis = analyzeClassOnlySingleton(withSelfLoop = false)

        val relaxed = analysis.result.entries.single { it.label == "Relaxed" }
        assertEquals(ShapeKind.LEAF, relaxed.kind)
        assertEquals(2, analysis.shapes.relaxationStats.classOnlyHiddenEdges)
        assertEquals(2, analysis.shapes.relaxationStats.relaxedObjects)
        assertEquals(0, analysis.shapes.relaxationStats.setChildrenHiddenEdges)
        assertTrue(analysis.result.edges.none { it.shapeId == relaxed.id })
    }

    @Test
    fun `class-only singleton self-loop keeps cyclic payload and excludes internal hidden edges`() {
        val analysis = analyzeClassOnlySingleton(withSelfLoop = true)

        val relaxed = analysis.result.entries.single { it.kind == ShapeKind.SCC }
        assertEquals(1, relaxed.internalEdgesPerInstance)
        assertEquals(1, relaxed.members.orEmpty().single().internalConnections.single().multiplicity)
        assertEquals(2, analysis.shapes.relaxationStats.classOnlyHiddenEdges)
        assertEquals(2, analysis.shapes.relaxationStats.relaxedObjects)
        assertEquals(0, analysis.shapes.relaxationStats.setChildrenHiddenEdges)
        assertTrue(analysis.result.edges.none { it.shapeId == relaxed.id })
    }

    private fun analyzeClassOnlySingleton(withSelfLoop: Boolean) = ObjectGraph.of(
        classes = arrayOf(ClassName("State"), ClassName("Relaxed"), ClassName("Root")),
        shallow = ulongArrayOf(5U, 10U, 20U),
        refs = arrayOf(
            intArrayOf(),
            if (withSelfLoop) intArrayOf(1, 0, 0) else intArrayOf(0, 0),
            intArrayOf(1),
        ),
        roots = intArrayOf(2),
    ).analyzeShapes(
        rules(ClassName("Relaxed") to StructuralRelaxation.CLASS_ONLY),
    )

    private fun rules(
        vararg rules: Pair<ClassName, StructuralRelaxation>,
    ) = ShapeRelaxationRules(mapOf(*rules))
}

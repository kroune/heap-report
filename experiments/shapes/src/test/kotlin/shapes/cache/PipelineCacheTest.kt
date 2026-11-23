package shapes.cache

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import shapes.HprofAnalyzeConfig
import shapes.HprofCacheConfig
import shapes.HprofCacheStage
import shapes.graph.ClassName
import shapes.hprof.HprofTestDump
import shapes.hprof.HprofType
import shapes.hprof.ProjectionRules
import shapes.hprof.Selection
import shapes.relaxation.FieldConcealmentRules
import shapes.relaxation.ShapeRelaxationRules
import shapes.relaxation.StructuralRelaxation
import shapes.runHprofAnalyze
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PipelineCacheTest {
    @Test
    fun `unchanged run reuses graph and final analysis with identical outputs`() = withWorkspace { workspace ->
        val dumpPath = sampleDump().write()
        val cold = analyze(workspace, dumpPath, "cold")
        assertCache(cold, "graph", "miss")
        assertCache(cold, "scc", "miss")
        assertCache(cold, "analysis", "miss")
        assertCache(cold, "graph", "saved")
        assertCache(cold, "scc", "saved")
        assertCache(cold, "analysis", "saved")

        val warm = analyze(workspace, dumpPath, "warm")
        assertCache(warm, "graph", "hit")
        assertCache(warm, "analysis", "hit")
        assertFalse(warm.messages.any { it.startsWith("scc:") })
        assertOutputsEqual(cold, warm)

        for (stage in HprofCacheStage.entries) {
            assertEquals(1, cacheFiles(workspace.cache, stage).size)
        }
    }

    @Test
    fun `rule dump and projection changes invalidate exactly their descendants`() = withWorkspace { workspace ->
        val dumpPath = sampleDump().write()
        val baseline = analyze(workspace, dumpPath, "baseline")
        val relaxed = analyze(workspace, dumpPath, "relaxed", rules = holderClassOnly())
        assertCache(relaxed, "graph", "hit")
        assertCache(relaxed, "scc", "hit")
        assertCache(relaxed, "analysis", "miss")
        assertFalse(Files.readAllBytes(baseline.artifact).contentEquals(Files.readAllBytes(relaxed.artifact)))

        val concealed = analyze(
            workspace,
            dumpPath,
            "concealed",
            concealment = FieldConcealmentRules(
                fieldsByClass = mapOf(ClassName("demo.Node") to setOf("payload")),
            ),
        )
        assertCache(concealed, "graph", "miss")
        assertCache(concealed, "scc", "miss")
        assertCache(concealed, "analysis", "miss")

        val relaxedAgain = analyze(workspace, dumpPath, "relaxed-again", rules = holderClassOnly())
        assertCache(relaxedAgain, "graph", "hit")
        assertCache(relaxedAgain, "analysis", "hit")
        assertFalse(relaxedAgain.messages.any { it.startsWith("scc:") })
        assertOutputsEqual(relaxed, relaxedAgain)

        val sameContent = workspace.root.resolve("copy.hprof")
        Files.copy(dumpPath, sameContent)
        val copied = analyze(workspace, sameContent, "copied")
        assertCache(copied, "graph", "hit")
        assertOutputsEqual(baseline, copied)

        val changedDump = HprofTestDump()
        sampleDumpInto(changedDump)
        changedDump.instance(9_001, 103)
        val changed = analyze(workspace, changedDump.write(), "changed")
        assertCache(changed, "graph", "miss")
    }

    @Test
    fun `refresh stages and no-cache preserve canonical outputs`() = withWorkspace { workspace ->
        val dumpPath = sampleDump().write()
        val baseline = analyze(workspace, dumpPath, "baseline")

        val refreshedAnalysis = analyze(
            workspace,
            dumpPath,
            "refresh-analysis",
            refresh = setOf(HprofCacheStage.ANALYSIS),
        )
        assertCache(refreshedAnalysis, "graph", "hit")
        assertCache(refreshedAnalysis, "scc", "hit")
        assertCache(refreshedAnalysis, "analysis", "refresh requested")
        assertOutputsEqual(baseline, refreshedAnalysis)

        val refreshedScc = analyze(
            workspace,
            dumpPath,
            "refresh-scc",
            refresh = setOf(HprofCacheStage.SCC),
        )
        assertCache(refreshedScc, "graph", "hit")
        assertCache(refreshedScc, "scc", "refresh requested")
        assertCache(refreshedScc, "analysis", "refresh requested")
        assertOutputsEqual(baseline, refreshedScc)

        val refreshedGraph = analyze(
            workspace,
            dumpPath,
            "refresh-graph",
            refresh = setOf(HprofCacheStage.GRAPH),
        )
        assertCache(refreshedGraph, "graph", "refresh requested")
        assertCache(refreshedGraph, "scc", "refresh requested")
        assertCache(refreshedGraph, "analysis", "refresh requested")
        assertOutputsEqual(baseline, refreshedGraph)

        val before = HprofCacheStage.entries.flatMap { cacheFiles(workspace.cache, it) }
        val uncached = analyze(workspace, dumpPath, "uncached", cacheEnabled = false)
        assertFalse(uncached.messages.any { it.startsWith("cache:") })
        assertFalse(uncached.messages.any { it.startsWith("fingerprint:") })
        assertOutputsEqual(baseline, uncached)
        val after = HprofCacheStage.entries.flatMap { cacheFiles(workspace.cache, it) }
        assertEquals(before.sorted(), after.sorted())
    }

    @Test
    fun `corrupt graph cache is rejected and replaced`() = withWorkspace { workspace ->
        val dumpPath = sampleDump().write()
        val baseline = analyze(workspace, dumpPath, "baseline")
        val graphEntry = cacheFiles(workspace.cache, HprofCacheStage.GRAPH).single()
        val corrupted = Files.readAllBytes(graphEntry)
        corrupted[corrupted.size / 2] = (corrupted[corrupted.size / 2].toInt() xor 0x5a).toByte()
        Files.write(graphEntry, corrupted)

        val recovered = analyze(workspace, dumpPath, "recovered")
        assertTrue(recovered.messages.any { "invalid graph cache entry" in it })
        assertOutputsEqual(baseline, recovered)

        val warm = analyze(workspace, dumpPath, "warm")
        assertCache(warm, "graph", "hit")
        assertOutputsEqual(baseline, warm)
    }

    @Test
    fun `edge verification recomputes facts instead of trusting final analysis`() = withWorkspace { workspace ->
        val dumpPath = sampleDump().write()
        val cold = analyze(workspace, dumpPath, "verify-cold", verifyEdges = true)
        val warm = analyze(workspace, dumpPath, "verify-warm", verifyEdges = true)
        assertCache(warm, "graph", "hit")
        assertCache(warm, "scc", "hit")
        assertTrue(warm.messages.any { it.startsWith("cons:") })
        assertTrue(warm.messages.any { it.startsWith("aggregate:") })
        assertTrue(warm.messages.any { "verify-edges: edge accounting exact" in it })
        assertOutputsEqual(cold, warm)
    }

    private class Workspace(val root: Path) {
        val cache = root.resolve("cache")
        val outputs = root.resolve("outputs")
    }

    private class Run(
        val messages: List<String>,
        val artifact: Path,
        val extractionStats: Path,
        val relaxationStats: Path,
        val histogram: Path,
    )

    private fun withWorkspace(test: (Workspace) -> Unit) {
        val root = Files.createTempDirectory("shapes-cache-test")
        try {
            test(Workspace(root))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun analyze(
        workspace: Workspace,
        hprof: Path,
        name: String,
        rules: ShapeRelaxationRules = ShapeRelaxationRules(),
        concealment: FieldConcealmentRules = FieldConcealmentRules(),
        refresh: Set<HprofCacheStage> = emptySet(),
        cacheEnabled: Boolean = true,
        verifyEdges: Boolean = false,
    ): Run {
        Files.createDirectories(workspace.outputs)
        val logger = RecordingLogger(KotlinLogging.logger {})
        val run = Run(
            logger.messages,
            workspace.outputs.resolve("$name.shp1"),
            workspace.outputs.resolve("$name-extraction.json"),
            workspace.outputs.resolve("$name-relaxation.json"),
            workspace.outputs.resolve("$name-edges.tsv"),
        )
        runHprofAnalyze(
            HprofAnalyzeConfig(
                hprof = hprof,
                projection = ProjectionRules(concealment = concealment),
                selection = Selection.WholeHeap(foldLeaves = true),
                shapeRules = rules,
                artifact = run.artifact,
                extractionStats = run.extractionStats,
                relaxationStats = run.relaxationStats,
                edgeHistogram = run.histogram,
                verifyInvariants = rules.isEmpty(),
                verifyEdges = verifyEdges,
                cache = HprofCacheConfig(
                    directory = if (cacheEnabled) workspace.cache else null,
                    refresh = refresh,
                ),
            ),
            logger,
        )
        return run
    }

    private fun assertOutputsEqual(expected: Run, actual: Run) {
        for (pair in listOf(
            expected.artifact to actual.artifact,
            expected.extractionStats to actual.extractionStats,
            expected.relaxationStats to actual.relaxationStats,
            expected.histogram to actual.histogram,
        )) {
            assertContentEquals(Files.readAllBytes(pair.first), Files.readAllBytes(pair.second))
        }
    }

    private fun assertCache(run: Run, stage: String, outcome: String) {
        assertTrue(
            run.messages.any { it.startsWith("cache: $stage $outcome") },
            "missing cache:$stage/$outcome in ${run.messages}",
        )
    }

    private fun cacheFiles(cache: Path, stage: HprofCacheStage): List<Path> {
        val directory = cache.resolve(stage.cacheName)
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".bin") }.toList()
        }
    }

    private fun holderClassOnly() = ShapeRelaxationRules(
        byClass = mapOf(ClassName("demo.Holder") to StructuralRelaxation.CLASS_ONLY),
    )

    private fun sampleDump(): HprofTestDump = HprofTestDump().also(::sampleDumpInto)

    private fun sampleDumpInto(dump: HprofTestDump) {
        dump.clazz(100, "java/lang/Object")
        dump.clazz(
            101,
            "demo/Holder",
            100,
            fields = listOf(
                "first" to HprofType.OBJECT,
                "second" to HprofType.OBJECT,
                "value" to HprofType.OBJECT,
            ),
        )
        dump.clazz(
            102,
            "demo/Node",
            100,
            fields = listOf("next" to HprofType.OBJECT, "payload" to HprofType.OBJECT),
        )
        dump.clazz(103, "demo/Value", 100)
        dump.clazz(104, "[B", 100)
        dump.instance(1000, 101, 2000, 2001, 3002)
        dump.instance(2000, 102, 2001, 3000)
        dump.instance(2001, 102, 2000, 3001)
        dump.instance(3000, 103)
        dump.instance(3001, 103)
        dump.instance(3002, 103)
        dump.instance(9000, 103)
        dump.primitiveArray(4000, 16)
        dump.root(1000)
        dump.root(4000)
    }

    private class RecordingLogger(private val delegate: KLogger) : KLogger by delegate {
        val messages = ArrayList<String>()

        override fun info(message: () -> Any?) {
            messages += message().toString()
            delegate.info(message)
        }

        override fun warn(message: () -> Any?) {
            messages += message().toString()
            delegate.warn(message)
        }
    }
}

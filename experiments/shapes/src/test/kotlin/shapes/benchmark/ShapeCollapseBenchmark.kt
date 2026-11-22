package shapes.benchmark

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Threads
import org.openjdk.jmh.annotations.Warmup
import shapes.analysis.collapse
import shapes.analysis.findComponents
import shapes.analysis.internal.ObjectRelaxations
import shapes.analysis.internal.StronglyConnectedComponents
import shapes.analysis.relax
import shapes.graph.ClassName
import shapes.graph.ObjectGraph
import shapes.relaxation.ShapeRelaxationRules
import java.util.concurrent.TimeUnit

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
@Threads(1)
@Warmup(iterations = 2)
@Measurement(iterations = 5)
@Fork(value = 1, jvmArgsAppend = ["-Xmx2g", "-XX:ActiveProcessorCount=4"])
open class ShapeCollapseBenchmark {
    @Param("ordered", "permuted")
    var layout: String = ""

    @Param("2048", "17949")
    var memberCount: Int = 0

    private lateinit var graph: ObjectGraph
    private lateinit var components: StronglyConnectedComponents
    private lateinit var relaxations: ObjectRelaxations

    @Setup(Level.Trial)
    fun prepare() {
        val leafBase = memberCount * 2
        val nodeClass = ClassName("N")
        graph = ObjectGraph.of(
            classes = Array(leafBase + memberCount) { objectId ->
                if (objectId < leafBase) nodeClass else ClassName("Leaf${objectId - leafBase}")
            },
            shallow = ULongArray(leafBase + memberCount) { 5U },
            refs = Array(leafBase + memberCount) { objectId ->
                if (objectId >= leafBase) {
                    intArrayOf()
                } else {
                    val ring = objectId / memberCount
                    val position = objectId % memberCount
                    val next = ring * memberCount + (position + 1) % memberCount
                    val leafPosition = if (layout == "permuted" && ring == 1) {
                        (position + 17) % memberCount
                    } else {
                        position
                    }
                    intArrayOf(next, leafBase + leafPosition)
                }
            },
            roots = intArrayOf(0, memberCount),
        )
        components = graph.findComponents()
        relaxations = graph.relax(components, ShapeRelaxationRules())

        val verification = graph.collapse(components, relaxations)
        val first = components.assignment.componentOf(0)
        val second = components.assignment.componentOf(memberCount)
        require(verification.shapeOfComponent[first] == verification.shapeOfComponent[second]) {
            "The two isomorphic rings did not merge for $layout/$memberCount"
        }
    }

    @Benchmark
    fun collapseDuplicateRings(): Any = graph.collapse(components, relaxations)
}

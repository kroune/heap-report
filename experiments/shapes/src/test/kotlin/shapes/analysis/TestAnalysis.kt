package shapes.analysis

import shapes.analysis.internal.CanonicalShapes
import shapes.analysis.internal.ObjectRelaxations
import shapes.analysis.internal.StronglyConnectedComponents
import shapes.graph.AnalysisGraph
import shapes.relaxation.ShapeRelaxationRules

/** Every fact the analysis dataflow produced for one graph. */
internal class Analysis(
    val graph: AnalysisGraph,
    val components: StronglyConnectedComponents,
    val relaxations: ObjectRelaxations,
    val shapes: CanonicalShapes,
    val result: ShapeAnalysisResult,
)

/** The analysis dataflow as tests run it; the graph must already be selected. */
internal fun AnalysisGraph.analyzeShapes(
    rules: ShapeRelaxationRules = ShapeRelaxationRules(),
): Analysis {
    val components = findComponents()
    val relaxations = relax(components, rules)
    val shapes = collapse(components, relaxations)
    val result = aggregate(components, shapes, relaxations)
    return Analysis(this, components, relaxations, shapes, result)
}

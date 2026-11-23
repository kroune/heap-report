package shapes.cache

import shapes.HprofAnalyzeConfig
import shapes.hprof.Selection
import shapes.relaxation.FieldConcealmentRules
import shapes.relaxation.ShapeRelaxationRules
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal object CacheKeys {
    private const val GRAPH_VERSION = 1
    private const val SCC_VERSION = 1
    private const val ANALYSIS_VERSION = 1

    fun file(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        Files.newInputStream(path).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    fun graph(config: HprofAnalyzeConfig, hprofFingerprint: String): String = fingerprint {
        text("graph-v$GRAPH_VERSION")
        text(hprofFingerprint)
        boolean(config.projection.filterReferenceMechanics)
        fieldConcealment(config.projection.concealment)
        when (val selection = config.selection) {
            is Selection.WholeHeap -> {
                text("whole-heap")
                boolean(selection.foldLeaves)
            }
            is Selection.ClassClosure -> {
                text("class-closure")
                text(selection.className)
            }
        }
    }

    fun components(graphKey: String): String = fingerprint {
        text("scc-v$SCC_VERSION")
        text(graphKey)
    }

    fun analysis(graphKey: String, rules: ShapeRelaxationRules): String = fingerprint {
        text("analysis-v$ANALYSIS_VERSION")
        text(graphKey)
        shapeRules(rules)
    }

    private fun Fingerprint.shapeRules(rules: ShapeRelaxationRules) {
        val exact = rules.byClass.entries.sortedBy { it.key.name }
        int(exact.size)
        for ((className, relaxation) in exact) {
            text(className.name)
            text(relaxation.name)
        }
        int(rules.byPattern.size)
        for (rule in rules.byPattern) {
            regex(rule.pattern)
            text(rule.relaxation.name)
        }
    }

    private fun Fingerprint.fieldConcealment(rules: FieldConcealmentRules) {
        val exact = rules.fieldsByClass.entries.sortedBy { it.key.name }
        int(exact.size)
        for ((className, fields) in exact) {
            text(className.name)
            strings(fields)
        }
        int(rules.fieldsByPattern.size)
        for (rule in rules.fieldsByPattern) {
            regex(rule.pattern)
            strings(rule.fields)
        }
    }

    private fun Fingerprint.regex(regex: Regex) {
        text(regex.pattern)
        strings(regex.options.map { it.name }.toSet())
    }

    private fun Fingerprint.strings(values: Set<String>) {
        val sorted = values.sorted()
        int(sorted.size)
        sorted.forEach(::text)
    }

    private fun fingerprint(write: Fingerprint.() -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val fingerprint = Fingerprint(digest)
        fingerprint.write()
        fingerprint.finish()
        return digest.digest().toHex()
    }

    private class Fingerprint(private val digest: MessageDigest) {
        private val output = DataOutputStream(object : OutputStream() {
            override fun write(value: Int) = digest.update(value.toByte())
            override fun write(values: ByteArray, offset: Int, length: Int) =
                digest.update(values, offset, length)
        })

        fun text(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            output.writeInt(bytes.size)
            output.write(bytes)
        }

        fun boolean(value: Boolean) = output.writeBoolean(value)
        fun int(value: Int) = output.writeInt(value)
        fun finish() = output.flush()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private const val DEFAULT_BUFFER_SIZE = 8 * 1024 * 1024
}

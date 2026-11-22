package shapes

import io.github.oshai.kotlinlogging.KLogger

/**
 * Runs [block] as a named phase and logs its wall time; [summary] describes
 * the result on the same line ("name: summary in N ms").
 */
inline fun <T> KLogger.phase(
    name: String,
    crossinline summary: (T) -> String = { "" },
    block: () -> T,
): T {
    val startedAt = System.nanoTime()
    val value = block()
    val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
    info {
        val text = summary(value)
        if (text.isEmpty()) "$name: $elapsedMillis ms" else "$name: $text in $elapsedMillis ms"
    }
    return value
}

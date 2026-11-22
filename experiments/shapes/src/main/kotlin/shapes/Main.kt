package shapes

import com.github.ajalt.clikt.core.main
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import shapes.cli.ShapesCli

fun main(args: Array<String>) {
    KotlinLoggingConfiguration.logStartupMessage = false
    ShapesCli().main(args)
}

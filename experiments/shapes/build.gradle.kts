plugins {
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
    kotlin("kapt") version "2.4.10"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.github.ajalt.clikt:clikt-jvm:5.1.0")
    implementation("com.dynatrace.hash4j:hash4j:0.31.0")
    implementation("it.unimi.dsi:fastutil:8.5.16")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.slf4j:slf4j-api:2.0.17")
    runtimeOnly("ch.qos.logback:logback-classic:1.6.8")
    testImplementation(kotlin("test"))
    testImplementation("org.openjdk.jmh:jmh-core:1.37")
    kaptTest("org.openjdk.jmh:jmh-generator-annprocess:1.37")
}

kapt {
    javacOptions {
        option("--enable-preview")
        option("--release", "21")
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        optIn.add("kotlin.ExperimentalUnsignedTypes")
        optIn.add("kotlin.contracts.ExperimentalContracts")
        optIn.add("kotlin.contracts.ExperimentalExtendedContracts")
    }
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "8g"
    // Local benchmark knobs for SccColorRefinementMemoryTest.
    for (name in listOf("wl.scale", "wl.fixtures", "wl.maxRounds")) {
        System.getProperty(name)?.let { systemProperty(name, it) }
    }
}

application {
    mainClass.set("shapes.MainKt")
    // Direct CLI runs stay bounded; the backend sizes each analysis explicitly.
    applicationDefaultJvmArgs = listOf("-Xmx2g")
}

tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    description = "Runs isolated HPROF reader and SCC collapse benchmarks."
    dependsOn("testClasses")
    classpath = sourceSets.test.get().runtimeClasspath +
        files(layout.buildDirectory.dir("tmp/kapt3/classes/test"))
    mainClass.set("org.openjdk.jmh.Main")
    val requestedArguments = providers.gradleProperty("jmhArgs")
        .map { it.trim().split(Regex("\\s+")).filter(String::isNotEmpty) }
    argumentProviders.add(
        org.gradle.process.CommandLineArgumentProvider {
            requestedArguments.orElse(listOf("HprofReadBenchmark|ShapeCollapseBenchmark")).get()
        },
    )
    providers.gradleProperty("benchmarkHprof")
        .orElse(providers.environmentVariable("SHAPES_BENCHMARK_HPROF"))
        .orNull?.let { path ->
            systemProperty("SHAPES_BENCHMARK_HPROF", path)
            environment("SHAPES_BENCHMARK_HPROF", path)
        }
}

// Fat jar for the heap-report backend integration (SHAPES_JAR).
tasks.register<Jar>("fatJar") {
    isZip64 = true
    archiveBaseName.set("shapes-experiment")
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes("Main-Class" to "shapes.MainKt") }
    from({ configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) } })
    from(sourceSets.main.get().output)
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
    exclude("META-INF/versions/**/module-info.class", "module-info.class")
}

// `-Dwl.jfr=/path.jfr` records the test JVM with JFR (profile settings).
System.getProperty("wl.jfr")?.let { recording ->
    tasks.withType<Test>().configureEach {
        jvmArgs("-XX:StartFlightRecording=filename=$recording,settings=profile")
    }
}

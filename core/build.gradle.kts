dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.12")
    implementation("org.slf4j:slf4j-api:2.0.16")
    implementation("com.google.guava:guava:33.7.2-jre")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Chaos test runner (com.quonfig.sdk.chaos) — reads scenario YAML files
    // from integration-test-data/chaos/scenarios. Gated on CHAOS_RUN=1, so
    // this is test-only and never pulled into the published artifact.
    testImplementation("org.yaml:snakeyaml:2.3")
}

// Stamp the artifact version into a classpath resource that Version reads at runtime
// (qfg-y8je.2). The published jar's manifest carries no Implementation-Version, so this
// resource is the single source of truth for both `./gradlew test` and the shipped jar.
tasks.named<ProcessResources>("processResources") {
    val sdkVersion = project.version.toString()
    inputs.property("sdkVersion", sdkVersion)
    filesMatching("com/quonfig/sdk/sdk-version.properties") {
        expand("version" to sdkVersion)
    }
}

// Tests assert the SDK reports the real build version (qfg-y8je.2); hand them the
// Gradle project version so the expectation is never a copy of a literal.
tasks.named<Test>("test") {
    systemProperty("quonfig.expectedSdkVersion", project.version.toString())
    exclude("**/ReadPathAllocationGuardTest*")
    dependsOn("allocationGuard")
}

// Read-path allocation guard (qfg-hcu43.5), run by `test`. Its own JVM with escape analysis
// off: the bytes it counts are then every allocation the read path makes, the same on every
// run, rather than what one JIT compile happened to scalar-replace.
tasks.register<Test>("allocationGuard") {
    description = "Fails when a read-path case allocates more than its ceiling."
    group = "verification"
    val test = project.extensions.getByType<SourceSetContainer>()["test"]
    testClassesDirs = test.output.classesDirs
    classpath = test.runtimeClasspath
    include("**/ReadPathAllocationGuardTest*")
    jvmArgs("-XX:-DoEscapeAnalysis")
}

// Runner for the canonical benchmark workload in integration-test-data bench/ (qfg-hcu43.5).
// Run by hand; it is not part of `check` and never gates CI:
//   ./gradlew :core:bench                          # JSON lines on stdout
//   ./gradlew :core:bench -PbenchOut=/tmp/b.jsonl  # JSON lines to a file
//   ./gradlew :core:bench -PbenchJavaHome=$JAVA_HOME  # measure on another JVM than the toolchain
tasks.register<JavaExec>("bench") {
    description = "Runs the integration-test-data bench/ scenarios and prints JSON lines."
    group = "benchmark"
    classpath = project.extensions.getByType<SourceSetContainer>()["test"].runtimeClasspath
    mainClass.set("com.quonfig.sdk.bench.BenchRunner")
    workingDir = rootProject.projectDir
    jvmArgs("-Xmx1g")
    providers.gradleProperty("benchOut").orNull?.let { args("--out", it) }
    providers.gradleProperty("benchJavaHome").orNull?.let { setExecutable("$it/bin/java") }
}

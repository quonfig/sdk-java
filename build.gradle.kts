import com.diffplug.gradle.spotless.SpotlessExtension
import com.vanniktech.maven.publish.JavaLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SonatypeHost

plugins {
    id("com.diffplug.spotless") version "8.10.3" apply false
    id("com.vanniktech.maven.publish") version "0.30.0" apply false
}

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "com.diffplug.spotless")
    apply(plugin = "com.vanniktech.maven.publish")

    group = providers.gradleProperty("GROUP").get()
    version = providers.gradleProperty("VERSION_NAME").get()

    repositories {
        mavenCentral()
    }

    // Gradle dependency locking (qfg-66ko.19): pins this repo's own build, test and
    // publish classpaths so ssdlc / deps (osv-scanner) can scan them. Lock state is
    // build-only; it does not change the published POM / Gradle module metadata, so
    // consumers resolve exactly as before. Regenerate with
    // `./gradlew resolveAndLockAll --write-locks` after any dependency change.
    dependencyLocking {
        lockAllConfigurations()
    }

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(17))
        }
    }

    // Compile for 17 (the floor), but run the tests on another JDK when asked:
    // `./gradlew test -PtestJavaVersion=25`. qf2 secrets need ML-KEM-768 in the JDK: every JDK
    // from 24, and some older updates that backported it (Temurin 17.0.21 has it, OpenJDK
    // 17.0.1 does not). The SDK decides by a known-answer probe, never by version.
    // `-PexpectXWing=true|false` makes Qf2ProbeExpectationTest fail unless the probe answers that,
    // so each CI step is checked to cover the side of the probe it claims to.
    val testJavaVersion = providers.gradleProperty("testJavaVersion").orNull
    val expectXWing = providers.gradleProperty("expectXWing").orNull
    val toolchains = extensions.getByType<JavaToolchainService>()
    tasks.withType<Test>().configureEach {
        if (testJavaVersion != null) {
            javaLauncher.set(
                toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(testJavaVersion)) },
            )
        }
        if (expectXWing != null) {
            systemProperty("quonfig.test.expectXWing", expectXWing)
        }
        useJUnitPlatform()
        // Tests resolve fixtures via `user.dir`/.. → integration-test-data (sibling of
        // sdk-java). Pinning workingDir to rootProject keeps that lookup stable now that
        // each subproject has its own projectDir.
        workingDir = rootProject.projectDir
        testLogging {
            events("passed", "failed", "skipped")
            showStandardStreams = false
        }
    }

    extensions.configure<SpotlessExtension> {
        java {
            target("src/**/*.java")
            googleJavaFormat("1.24.0")
            removeUnusedImports()
            trimTrailingWhitespace()
            endWithNewline()
        }
        kotlinGradle {
            target("*.gradle.kts")
            ktlint("1.5.0")
        }
    }

    // Vanniktech reads per-subproject POM_ARTIFACT_ID / POM_NAME / POM_DESCRIPTION from
    // each subproject's gradle.properties (Gradle's property hierarchy lets subprojects
    // override root). Coordinates and shared POM metadata (license, scm, developers) come
    // from root gradle.properties so version/group stay in lock-step across all four
    // artifacts. publish.yaml runs `./gradlew publishToMavenCentral` which fans out to
    // every subproject that applies the vanniktech plugin.
    extensions.configure<MavenPublishBaseExtension> {
        publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
        signAllPublications()
        configure(JavaLibrary(javadocJar = JavadocJar.Javadoc(), sourcesJar = true))
    }
}

tasks.register("resolveAndLockAll") {
    notCompatibleWithConfigurationCache("Filters configurations at execution time")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) { "Run with --write-locks" }
    }
    doLast {
        subprojects.forEach { p ->
            p.configurations.filter { it.isCanBeResolved }.forEach { it.resolve() }
        }
    }
}

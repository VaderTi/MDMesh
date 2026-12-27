import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.DetektCreateBaselineTask
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

// Root build script. Plugins are declared here `apply false` so that the version
// catalog pins one version fleet-wide; each module opts in via its own build script.
plugins {
    base
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.licensee) apply false
    alias(libs.plugins.detekt) apply false
}

// Register the tasks directly. Detekt 1.x's plugin uses the removed Android variant API.
val detektVersion = libs.versions.detekt.get()
fun Project.detektCli() = configurations.detachedConfiguration(
    dependencies.create("io.gitlab.arturbosch.detekt:detekt-cli:$detektVersion"),
)
val cli = detektCli()
val sources = files(subprojects.map { it.file("src") })
val baselineFile = file("config/detekt/baseline.xml")

val analysis = tasks.register<Detekt>("detekt") {
    group = "verification"
    detektClasspath.from(cli)
    source(sources)
    include("**/*.kt", "**/*.kts")
    buildUponDefaultConfig = true
    parallel = true
    baseline.set(baselineFile)
    jvmTarget = "17"
    reports {
        html.required.set(true)
        xml.required.set(false)
        txt.required.set(false)
        sarif.required.set(false)
        md.required.set(false)
    }
}

tasks.check { dependsOn(analysis) }

tasks.register<DetektCreateBaselineTask>("detektBaseline") {
    group = "verification"
    detektClasspath.from(cli)
    source(sources)
    include("**/*.kt", "**/*.kts")
    buildUponDefaultConfig.set(true)
    parallel.set(true)
    baseline.set(baselineFile)
    jvmTarget = "17"
}

subprojects {
    pluginManager.withPlugin("com.android.base") {
        val analyzer = detektCli()
        tasks.withType<Detekt>().configureEach {
            detektClasspath.from(analyzer)
            jvmTarget = "17"
        }
        // DpmWrites setters need type resolution. Use the same classpath for the fixture.
        val typed = tasks.register<Detekt>("detektDebug") {
            group = "verification"
            source("src/main", "src/debug")
            include("**/*.kt", "**/*.kts")
            config.from(rootProject.file("config/detekt/dpm-writes.yml"))
            val compilation = tasks.named<KotlinJvmCompile>("compileDebugKotlin").get()
            // The embedded compiler reads its own stdlib metadata for Kotlin scope functions.
            classpath.from(
                analyzer.filter { it.name.startsWith("kotlin-stdlib-") },
                compilation.libraries.filter { !it.name.startsWith("kotlin-stdlib-") },
                compilation.destinationDirectory,
            )
            reports {
                html.outputLocation.set(layout.buildDirectory.file("reports/detekt/debug.html"))
                xml.outputLocation.set(layout.buildDirectory.file("reports/detekt/debug.xml"))
                txt.outputLocation.set(layout.buildDirectory.file("reports/detekt/debug.txt"))
                sarif.outputLocation.set(layout.buildDirectory.file("reports/detekt/debug.sarif"))
                md.outputLocation.set(layout.buildDirectory.file("reports/detekt/debug.md"))
            }
        }
        tasks.named("check") { dependsOn(typed, analysis) }
    }
}

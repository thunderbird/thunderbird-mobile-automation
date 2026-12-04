package org.thunderbird.codequality

import org.jetbrains.amper.plugins.Classpath
import org.jetbrains.amper.plugins.CompilationArtifact
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Input
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * Turns the coverage that the Kover agent recorded during `./kotlin test` into XML and HTML reports for the module's
 * main classes (test classes aren't counted), and prints the line coverage.
 */
@TaskAction(executionAvoidance = ExecutionAvoidance.Disabled)
fun koverReport(
    @Input sourceDir: Path,
    @Input classes: CompilationArtifact,
    @Input koverClasspath: Classpath,
    @Output outputDir: Path,
) {
    val binaryReport = recordedCoverage(outputDir)
    check(binaryReport.isRegularFile()) {
        "No coverage recorded at $binaryReport. Run `./kotlin test` first."
    }
    outputDir.createDirectories()
    val xml = outputDir.resolve("coverage.xml")
    val html = outputDir.resolve("html")
    val args = buildList {
        add("report")
        add(binaryReport.toString())
        add("--classfiles")
        add(classes.artifact.toString())
        add("--src")
        add(sourceDir.toString())
        add("--xml")
        add(xml.toString())
        add("--html")
        add(html.toString())
    }
    val exitCode = runJava(koverClasspath.resolvedFiles, "kotlinx.kover.cli.MainKt", args)
    check(exitCode == 0) { "Kover CLI failed with exit code $exitCode." }

    val summary =
        lineCoverage(xml.readText())?.let {
            "Line coverage: %.1f%% (%d of %d lines)".format(it.percent, it.covered, it.total)
        }
    summary?.let(::println)
    println("Coverage report: ${html.resolve("index.html")}")
    // In GitHub Actions, also show the coverage in the job summary.
    val jobSummary = System.getenv("GITHUB_STEP_SUMMARY")?.takeIf { it.isNotBlank() }
    if (summary != null && jobSummary != null) {
        Path.of(jobSummary).appendText("**${moduleName(sourceDir)}** ${summary.replaceFirstChar { it.lowercase() }}\n")
    }
}

/**
 * Where kover-maven-plugin's agent writes coverage: `<build>/maven-target/kover/test.ic`. Task output
 * folders are `<build>/tasks/<task>`, so the build folder is found from [taskOutputDir] even when
 * `--build-dir` moves it.
 */
internal fun recordedCoverage(taskOutputDir: Path): Path =
    taskOutputDir.parent.parent.resolve("maven-target/kover/test.ic")

/** The module folder's name, for messages. */
private fun moduleName(sourceDir: Path): String = sourceDir.parent.fileName.toString()

internal data class Coverage(val covered: Int, val missed: Int) {
    val total: Int get() = covered + missed
    val percent: Double get() = if (total == 0) 100.0 else covered * 100.0 / total
}

/** The report-level LINE counter of a JaCoCo-format XML report: the last one in the file. */
internal fun lineCoverage(xml: String): Coverage? =
    Regex("""<counter type="LINE" missed="(\d+)" covered="(\d+)"/>""").findAll(xml).lastOrNull()
        ?.let { Coverage(covered = it.groupValues[2].toInt(), missed = it.groupValues[1].toInt()) }

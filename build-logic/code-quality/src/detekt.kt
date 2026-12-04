package org.thunderbird.codequality

import org.jetbrains.amper.plugins.Classpath
import org.jetbrains.amper.plugins.Input
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.isRegularFile

/**
 * Runs detekt on the module's Kotlin code, on top of detekt's default rules and [configFile] if it exists.
 *
 * Without type resolution: detekt 1.x embeds an older Kotlin compiler, which misreads code for newer Kotlin
 * versions when it resolves types (e.g. it reports code after a `Nothing` call as unreachable).
 * Findings listed in [baselineFile] are accepted; [createBaseline] writes all current findings to it instead.
 */
@TaskAction
fun runDetekt(
    @Input sourceDir: Path,
    @Input testDir: Path,
    @Input detektClasspath: Classpath,
    @Input(inferTaskDependency = false) configFile: Path,
    @Input(inferTaskDependency = false) baselineFile: Path,
    @Output report: Path,
    createBaseline: Boolean,
) {
    val dirs = existing(sourceDir, testDir)
    if (dirs.isEmpty()) return
    report.createParentDirectories()
    val args = buildList {
        add("--input")
        add(dirs.joinToString(","))
        add("--build-upon-default-config")
        if (configFile.isRegularFile()) {
            add("--config")
            add(configFile.toString())
        }
        if (createBaseline) {
            baselineFile.createParentDirectories()
            add("--create-baseline")
            add("--baseline")
            add(baselineFile.toString())
        } else if (baselineFile.isRegularFile()) {
            add("--baseline")
            add(baselineFile.toString())
        }
        add("--report")
        add("xml:$report")
    }
    val exitCode = runJava(detektClasspath.resolvedFiles, "io.gitlab.arturbosch.detekt.cli.Main", args)
    check(exitCode == 0) { "detekt found issues (exit code $exitCode). Fix them, or accept them with `./kotlin do updateDetektBaseline`." }
}

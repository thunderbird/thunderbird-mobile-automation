package org.thunderbird.codequality

import org.jetbrains.amper.plugins.Classpath
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Input
import org.jetbrains.amper.plugins.TaskAction
import java.nio.file.Path

/**
 * Formats the module's Kotlin code with ktfmt (kotlinlang style), or with [check] only lists the files that aren't
 * formatted and fails.
 */
@TaskAction(executionAvoidance = ExecutionAvoidance.Disabled)
fun runKtfmt(
    @Input sourceDir: Path,
    @Input testDir: Path,
    @Input ktfmtClasspath: Classpath,
    check: Boolean,
) {
    val dirs = existing(sourceDir, testDir)
    if (dirs.isEmpty()) return
    val args = buildList {
        add("--kotlinlang-style")
        if (check) {
            add("--dry-run")
            add("--set-exit-if-changed")
        }
        dirs.forEach { add(it.toString()) }
    }
    val exitCode = runJava(ktfmtClasspath.resolvedFiles, "com.facebook.ktfmt.cli.Main", args)
    check(exitCode == 0) {
        if (check) "ktfmt: files aren't formatted, or ktfmt failed (see above). To format, run `./kotlin do formatKotlin`." else "ktfmt failed with exit code $exitCode."
    }
}

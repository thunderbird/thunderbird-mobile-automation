package org.thunderbird.codequality

import java.io.File
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable

/** The folders of main and test code that exist. */
internal fun existing(vararg dirs: Path): List<Path> = dirs.filter { it.isDirectory() }

/**
 * The java to run tools with. The toolchain may run on a trimmed runtime without `jdk.compiler`, which ktfmt needs
 * (through google-java-format), so then a full JDK from JAVA_HOME is used.
 */
private fun javaExecutable(): String {
    val current = ProcessHandle.current().info().command().orElse(null)
    if (current != null && ModuleLayer.boot().findModule("jdk.compiler").isPresent) return current
    val fromJavaHome = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }
        ?.let { home -> listOf("bin/java", "bin/java.exe").map { Path(home, it) }.firstOrNull { it.isExecutable() } }
    return fromJavaHome?.toString()
        ?: error("The Kotlin Toolchain runs on a Java runtime without the jdk.compiler module. Set JAVA_HOME to a full JDK (11 or newer).")
}

/** Runs a tool's main class in a separate JVM and returns its exit code. Output goes to this process's output. */
internal fun runJava(classpath: List<Path>, mainClass: String, args: List<String>): Int {
    val command = buildList {
        add(javaExecutable())
        add("-cp")
        add(classpath.joinToString(File.pathSeparator))
        add(mainClass)
        addAll(args)
    }
    return ProcessBuilder(command).inheritIO().start().waitFor()
}

package org.thunderbird.labelsync

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.appendText
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>) = labelSync().main(args)

/** The CLI with all commands. Tests pass their own [Io]. */
fun labelSync(io: Io = Io()): LabelSync =
    LabelSync().subcommands(Check(io), Plan(io), Unmanaged(io), Apply(io))

/**
 * What the commands need from outside: the environment, a GitHub connection and the answer to a
 * question. (clikt-core's context doesn't read the environment, so it's here.)
 */
class Io(
    val env: (String) -> String? = System::getenv,
    val connect: (token: String?, baseUrl: String) -> GitHub = { token, baseUrl ->
        GitHubClient(token, baseUrl)
    },
    val readLine: () -> String? = ::readlnOrNull,
)

class LabelSync : CoreCliktCommand(name = "label-sync") {
    override fun help(context: Context) =
        "Keeps GitHub labels in the Thunderbird mobile repos in line with the config in labels/."

    override fun run() = Unit
}

/** Options every command shares. */
abstract class LabelCommand(name: String, protected val io: Io) : CoreCliktCommand(name = name) {
    private val configDir by
        option("--config-dir", help = "Directory with shared.yml and the team files")
            .default("labels")
    private val stalePrConfig by
        option("--stale-pr-config", help = "stale-pr-reminder config whose labels must be managed")
            .default("bots/stale-pr-reminder/config.yml")

    /**
     * Paths are resolved from the working directory or, failing that, its parents (`kotlin run` may
     * start elsewhere).
     */
    private fun locate(path: String): Path? {
        var dir: Path? = Path("").absolute()
        while (dir != null) {
            val candidate = dir.resolve(path)
            if (candidate.exists()) return candidate
            dir = dir.parent
        }
        return null
    }

    /** Loads and validates the config; prints the errors and exits if it's invalid. */
    protected fun loadValidConfig(): Config {
        val dir = locate(configDir) ?: fail("Label config directory not found: $configDir")
        val config =
            try {
                Config.load(dir)
            } catch (e: IllegalArgumentException) {
                fail("Can't read the label config: ${e.message}")
            } catch (e: IOException) {
                fail("Can't read the label config: ${e.message}")
            }
        val required = locate(stalePrConfig)?.let { stalePrReminderLabels(it.readText()) }.orEmpty()
        val errors = validate(config, required)
        if (errors.isNotEmpty()) {
            echo("The label config has ${errors.size} error(s):", err = true)
            errors.forEach { echo("- $it", err = true) }
            throw ProgramResult(1)
        }
        return config
    }

    protected fun env(name: String): String? = io.env(name)?.takeIf { it.isNotBlank() }

    protected fun fail(message: String): Nothing {
        echo(message, err = true)
        throw ProgramResult(1)
    }

    /** Prints Markdown and adds it to the GitHub Actions job summary when there is one. */
    protected fun output(markdown: String) {
        echo(markdown)
        env("GITHUB_STEP_SUMMARY")?.let { Path(it).appendText(markdown + "\n") }
    }
}

class Check(io: Io = Io()) : LabelCommand("check", io) {
    override fun help(context: Context) = "Validates the label config offline."

    override fun run() {
        val config = loadValidConfig()
        val labels = config.repos.sumOf { (team, repo) -> team.desiredLabels(repo).size }
        echo(
            "Label config is valid: ${config.teams.size} teams, ${config.repos.size} repos, $labels labels."
        )
    }
}

/** Commands that compare the config with the live labels on GitHub. */
abstract class RemoteCommand(name: String, io: Io) : LabelCommand(name, io) {
    private val teams by option("--team", help = "Only this team (repeatable)").multiple()
    private val repos by option("--repo", help = "Only this owner/repo (repeatable)").multiple()
    private val noUsage by
        option("--no-usage", help = "Don't count issues/PRs per label (saves search API requests)")
            .flag()

    protected val hasScope: Boolean
        get() = teams.isNotEmpty() || repos.isNotEmpty()

    protected val token: String?
        get() = env("GITHUB_TOKEN")

    protected val baseUrl: String
        get() = env("GITHUB_API_URL") ?: "https://api.github.com"

    /** Runs [block] with a GitHub connection, which is closed afterwards. */
    protected fun <T> withGitHub(block: suspend (GitHub) -> T): T {
        val github = io.connect(token, baseUrl)
        try {
            return runBlocking { block(github) }
        } finally {
            (github as? AutoCloseable)?.close()
        }
    }

    protected data class Result(
        val plans: List<RepoPlan>,
        val usage: Usage,
        val notes: List<String>,
        val failed: Boolean,
    )

    /**
     * Labels of the selected repos, compared with the config. [usageFor] picks the labels to count
     * issues for.
     */
    protected fun compare(usageFor: (RepoPlan) -> List<String>): Result {
        val config = loadValidConfig()
        val selected =
            config.repos.filter { (team, repo) ->
                (teams.isEmpty() || teams.any { it.equals(team.name, ignoreCase = true) }) &&
                    (repos.isEmpty() || repo in repos)
            }
        if (selected.isEmpty()) fail("No repo matches --team/--repo.")

        val notes = mutableListOf<String>()
        if (token == null)
            notes += "No GITHUB_TOKEN set: unauthenticated requests are limited to 60 an hour."

        return withGitHub { github ->
            var failed = false
            val plans = selected.mapNotNull { (team, repo) ->
                try {
                    plan(team, repo, github.labels(repo))
                } catch (e: GitHubException) {
                    notes += "⚠️ Couldn't read the labels of $repo: ${e.message}"
                    failed = true
                    null
                }
            }
            val withIssueTypes = verifyIssueTypes(github, plans, notes)
            val usage =
                if (noUsage) emptyMap() else countUsage(github, withIssueTypes, usageFor, notes)
            Result(withIssueTypes, usage, notes, failed)
        }
    }

    /**
     * Turns issue-type moves to types the org doesn't have into conflicts. Unreadable types become
     * a note.
     */
    private suspend fun verifyIssueTypes(
        github: GitHub,
        plans: List<RepoPlan>,
        notes: MutableList<String>,
    ): List<RepoPlan> {
        val orgs =
            plans
                .filter { p -> p.actions.any { it is Action.MoveToIssueType } }
                .map { it.repo.substringBefore("/") }
                .toSet()
        val known = orgs.associateWith { org ->
            try {
                github.issueTypes(org).map { it.name.lowercase() }.toSet()
            } catch (e: GitHubException) {
                notes +=
                    "Couldn't read the issue types of $org, so the issue-type names aren't verified: ${e.message}"
                null
            }
        }
        return plans.map { plan ->
            val types = known[plan.repo.substringBefore("/")] ?: return@map plan
            val (missing, ok) =
                plan.actions.partition {
                    it is Action.MoveToIssueType && it.issueType.lowercase() !in types
                }
            plan.copy(
                actions = ok,
                conflicts =
                    plan.conflicts +
                        missing.map {
                            Conflict(
                                it.label,
                                "issue type '${(it as Action.MoveToIssueType).issueType}' doesn't exist in the org",
                            )
                        },
            )
        }
    }

    /**
     * Counts issues/PRs per label with the search API; stops at the first failure (e.g. its rate
     * limit).
     */
    private suspend fun countUsage(
        github: GitHub,
        plans: List<RepoPlan>,
        usageFor: (RepoPlan) -> List<String>,
        notes: MutableList<String>,
    ): Usage {
        val usage = mutableMapOf<String, MutableMap<String, Int>>()
        for (plan in plans) {
            for (label in usageFor(plan)) {
                try {
                    usage.getOrPut(plan.repo) { mutableMapOf() }[labelKey(label)] =
                        github.countWithLabel(plan.repo, label)
                } catch (e: GitHubException) {
                    notes += "Stopped counting issues/PRs per label: ${e.message}"
                    return usage
                }
            }
        }
        return usage
    }
}

/**
 * The labels whose issues/PRs a plan reports: those that get deleted, directly or after an
 * issue-type move.
 */
fun labelsLosingUsage(plan: RepoPlan): List<String> =
    plan.actions.filter { it is Action.Delete || it is Action.MoveToIssueType }.map { it.label }

class Plan(io: Io = Io()) : RemoteCommand("plan", io) {
    override fun help(context: Context) = "Shows what apply would change in each repo. Read-only."

    private val failOnDrift by
        option("--fail-on-drift", help = "Exit with 2 when a repo isn't in sync").flag()

    override fun run() {
        val result = compare(::labelsLosingUsage)
        output(renderPlan(result.plans, result.usage, result.notes))
        when {
            result.failed -> throw ProgramResult(1)
            failOnDrift && result.plans.any { !it.inSync } -> throw ProgramResult(2)
        }
    }
}

class Unmanaged(io: Io = Io()) : RemoteCommand("unmanaged", io) {
    override fun help(context: Context) =
        "Lists labels no config manages, with snippets to adopt or prune them."

    override fun run() {
        val result = compare { plan -> plan.unmanaged.map { it.name } }
        output(renderUnmanaged(result.plans, result.usage, result.notes))
        if (result.failed) throw ProgramResult(1)
    }
}

class Apply(io: Io = Io()) : RemoteCommand("apply", io) {
    override fun help(context: Context) =
        "Makes the changes plan shows. Needs --repo, --team or --all, and a GITHUB_TOKEN with write access."

    private val all by option("--all", help = "Apply to every repo in the config").flag()
    private val yes by option("--yes", help = "Don't ask before changing anything").flag()

    override fun run() {
        if (!all && !hasScope) fail("apply needs --repo, --team or --all.")
        if (all && hasScope) fail("--all can't be combined with --repo or --team.")
        if (token == null)
            fail("apply needs GITHUB_TOKEN with write access (bin/label-sync uses your gh login).")

        val result = compare(::labelsLosingUsage)
        echo(renderPlan(result.plans, result.usage, result.notes))
        if (result.failed) fail("Not applying: some repos couldn't be read.")

        val toChange = result.plans.filter { it.actions.isNotEmpty() }
        val changes = toChange.sumOf { it.actions.size }
        if (changes == 0) {
            echo("Nothing to apply.")
            return
        }
        if (!yes) {
            echo(
                "Apply $changes changes to ${toChange.size} repo(s)? [y/N] ",
                trailingNewline = false,
            )
            val answer = io.readLine()?.trim()?.lowercase()
            if (answer != "y" && answer != "yes") {
                echo(
                    if (answer == null)
                        "\nNo answer (no input); nothing changed. Use --yes to skip the question."
                    else "Nothing changed."
                )
                throw ProgramResult(1)
            }
        }

        val total = withGitHub { github ->
            toChange.map { plan ->
                echo(plan.repo)
                applyPlan(github, plan) { echo(it) }
            }
        }
        val applied = total.sumOf { it.applied }
        val failed = total.sumOf { it.failed }
        val kept = total.sumOf { it.kept }
        echo("Applied $applied, failed $failed, kept $kept.")
        if (failed > 0) throw ProgramResult(1)
    }
}

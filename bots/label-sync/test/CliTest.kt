package org.thunderbird.labelsync

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val REPO = "o/r"

/** A config dir with one team, one repo and two labels. */
private fun configDir(baseColor: String = "fbca04"): Path =
    createTempDirectory("labels").also { dir ->
        dir.resolve("shared.yml")
            .writeText(
                """
                groups:
                  base:
                    - name: "priority: high"
                      color: $baseColor
                    - name: tb-team
                      color: 1373d9
                """
                    .trimIndent()
            )
        dir.resolve("team.yml")
            .writeText(
                """
                team: Android
                issue-types: true
                repos:
                  $REPO: [base]
                to-issue-type:
                  "type: task": Task
                """
                    .trimIndent()
            )
    }

private val inSync =
    listOf(GitHubLabel("priority: high", "fbca04"), GitHubLabel("tb-team", "1373d9"))

private class CliRun(val status: Int, val out: String, val err: String)

/** Runs the CLI like `bin/label-sync` would, with [env] as the environment. */
private fun cli(
    vararg args: String,
    github: FakeGitHub = FakeGitHub(inSync),
    env: Map<String, String> = mapOf("GITHUB_TOKEN" to "t"),
    answer: String? = null,
    config: Path = configDir(),
): CliRun {
    val out = StringBuilder()
    val err = StringBuilder()
    val io = Io(env = { env[it] }, connect = { _, _ -> github }, readLine = { answer })
    val command =
        labelSync(io).context {
            echoMessage = { _, message, newline, isError ->
                (if (isError) err else out).append(message).append(if (newline) "\n" else "")
            }
        }
    val all =
        args.toList() + listOf("--config-dir", config.toString(), "--stale-pr-config", "none.yml")
    // Options belong to the subcommand, so they follow its name.
    val status =
        try {
            command.parse(all)
            0
        } catch (e: ProgramResult) {
            e.statusCode
        } catch (e: CliktError) {
            err.append(e.message)
            e.statusCode
        }
    return CliRun(status, out.toString(), err.toString())
}

val CliTest by testSuite {
    test("reads the real environment by default") {
        // clikt-core's own envvar lookup always returns null, which once hid GITHUB_TOKEN.
        assertThat(Io().env("PATH")).isEqualTo(System.getenv("PATH"))
        assertThat(Io().env("PATH")).isNotNull()
    }

    test("check validates the config") {
        val ok = cli("check")
        assertThat(ok.status).isEqualTo(0)
        assertThat(ok.out).contains("Label config is valid: 1 teams, 1 repos, 2 labels.")

        val broken = cli("check", config = configDir(baseColor = "nothex"))
        assertThat(broken.status).isEqualTo(1)
        assertThat(broken.err).contains("color 'nothex' isn't a 6-digit hex color")
    }

    test("plan reports drift, writes the job summary and fails on drift when asked") {
        // GitHub Actions creates the file before the step runs.
        val summary = createTempDirectory("summary").resolve("summary.md").also { it.createFile() }
        val github =
            FakeGitHub(
                listOf(GitHubLabel("priority: high", "ffffff"), GitHubLabel("old", "000000"))
            )
        val env = mapOf("GITHUB_TOKEN" to "t", "GITHUB_STEP_SUMMARY" to summary.toString())

        val run = cli("plan", github = github, env = env)
        assertThat(run.status).isEqualTo(0)
        assertThat(run.out).contains("1 of 1 repos need changes.")
        assertThat(run.out).contains("update `priority: high`: color ffffff → fbca04")
        assertThat(run.out).contains("create `tb-team`")
        assertThat(run.out).contains("Unmanaged: `old`")
        assertThat(summary.readText()).contains("# Label sync plan")

        assertThat(cli("plan", "--fail-on-drift", github = github).status).isEqualTo(2)
        assertThat(cli("plan", "--fail-on-drift").status).isEqualTo(0)
    }

    test("plan notes a missing token and an issue type the org doesn't have") {
        val github = FakeGitHub(inSync + GitHubLabel("type: task", "000000"))
        val run = cli("plan", github = github, env = emptyMap())
        assertThat(run.out).contains("No GITHUB_TOKEN set")
        assertThat(run.out).contains("`type: task`: issue type 'Task' doesn't exist in the org")
    }

    test("plan rejects a scope that matches no repo") {
        val run = cli("plan", "--repo", "o/other")
        assertThat(run.status).isEqualTo(1)
        assertThat(run.err).contains("No repo matches --team/--repo.")
    }

    test("unmanaged lists labels with YAML to adopt or prune them") {
        val run =
            cli("unmanaged", github = FakeGitHub(inSync + GitHubLabel("old", "abcdef", "Old")))
        assertThat(run.status).isEqualTo(0)
        assertThat(run.out).contains("- `old`, abcdef, 0 issues/PRs — Old")
        assertThat(run.out).contains("- name: \"old\"\n  color: \"abcdef\"\n  description: \"Old\"")
        assertThat(run.out).contains("    repos: [$REPO]")
    }

    test("apply needs a scope and a token") {
        assertThat(cli("apply").err).contains("apply needs --repo, --team or --all.")
        assertThat(cli("apply", "--all", "--repo", REPO).err).contains("can't be combined")
        assertThat(cli("apply", "--all", env = emptyMap()).err).contains("apply needs GITHUB_TOKEN")
    }

    test("apply changes nothing unless the question is answered with yes") {
        val drifted = listOf(GitHubLabel("priority: high", "ffffff"))

        val no = FakeGitHub(drifted)
        val declined = cli("apply", "--all", github = no, answer = "n")
        assertThat(declined.status).isEqualTo(1)
        assertThat(declined.out).contains("Apply 2 changes to 1 repo(s)? [y/N] ")
        assertThat(declined.out).contains("Nothing changed.")
        assertThat(no.labels).isEqualTo(drifted)

        val noInput = cli("apply", "--all", github = FakeGitHub(drifted), answer = null)
        assertThat(noInput.out).contains("No answer (no input); nothing changed.")

        val yes = FakeGitHub(drifted)
        val applied = cli("apply", "--team", "android", github = yes, answer = "y")
        assertThat(applied.status).isEqualTo(0)
        assertThat(applied.out).contains("Applied 2, failed 0, kept 0.")
        assertThat(yes.labels.map { it.name to it.color })
            .containsExactlyInAnyOrder(*inSync.map { it.name to it.color }.toTypedArray())
    }

    test("apply --yes doesn't ask, and an in-sync repo needs nothing") {
        val github = FakeGitHub(listOf(GitHubLabel("priority: high", "ffffff")))
        val run = cli("apply", "--repo", REPO, "--yes", github = github)
        assertThat(run.out).doesNotContain("[y/N]")
        assertThat(run.out).contains("Applied 2, failed 0, kept 0.")

        assertThat(cli("apply", "--all").out.endsWith("Nothing to apply.\n")).isTrue()
    }
}

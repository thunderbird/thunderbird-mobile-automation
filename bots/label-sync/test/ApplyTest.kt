package org.thunderbird.labelsync

import assertk.assertThat
import assertk.assertions.any
import assertk.assertions.contains
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonObject

private val team =
    Team(
        "android.yml",
        TeamFile(
            team = "Android",
            issueTypes = true,
            repos = mapOf("o/r" to listOf("base")),
            renames = mapOf("dependencies" to "type: dependency"),
            toIssueType = mapOf("bug" to "Bug"),
            retired = listOf(Retired("question")),
        ),
        mapOf(
            "base" to
                listOf(
                    LabelSpec("priority: high", "fbca04", "High"),
                    LabelSpec("type: dependency", "c6e4f0", "Deps"),
                    LabelSpec("type: UI/UX", "d4c5f9", "UI"),
                )
        ),
    )

private suspend fun run(github: FakeGitHub): Pair<ApplyResult, List<String>> {
    val log = mutableListOf<String>()
    return applyPlan(github, plan(team, "o/r", github.labels("o/r")), log::add) to log
}

val ApplyTest by testSuite {
    test("brings the repo in sync") {
        val github =
            FakeGitHub(
                listOf(
                    GitHubLabel("Priority: High", "ffffff"),
                    GitHubLabel("dependencies", "0366d6"),
                    GitHubLabel("bug", "d73a4a"),
                    GitHubLabel("question", "d876e3"),
                ),
                issues =
                    mutableMapOf(
                        "bug" to mutableListOf(LabeledIssue(1), LabeledIssue(2, IssueType("Bug")))
                    ),
            )

        val (result, _) = run(github)

        assertThat(result).isEqualTo(ApplyResult(applied = 5, failed = 0, kept = 0))
        assertThat(github.types).isEqualTo(mapOf(1 to "Bug")) // #2 already had the type
        assertThat(plan(team, "o/r", github.labels).inSync).isTrue()
        assertThat(github.labels.map { it.name })
            .containsExactlyInAnyOrder("priority: high", "type: dependency", "type: UI/UX")
    }

    test("keeps a label when issues have another type or PRs carry it") {
        val github =
            FakeGitHub(
                team.desiredLabels("o/r").map { GitHubLabel(it.name, it.color, it.description) } +
                    GitHubLabel("bug", "d73a4a"),
                issues =
                    mutableMapOf(
                        "bug" to
                            mutableListOf(
                                LabeledIssue(1),
                                LabeledIssue(2, IssueType("Task")),
                                LabeledIssue(3, pullRequest = JsonObject(emptyMap())),
                            )
                    ),
            )

        val (result, log) = run(github)

        assertThat(result).isEqualTo(ApplyResult(applied = 0, failed = 0, kept = 1))
        assertThat(github.types).isEqualTo(mapOf(1 to "Bug"))
        assertThat(github.labels.map { it.name }).contains("bug")
        assertThat(log).any {
            it.contains("#2 (Task)")
            it.contains("#3")
        }
    }

    test("reports a failed call and goes on") {
        val github = FakeGitHub(emptyList()).apply { failOn = "type: dependency" }

        val (result, log) = run(github)

        assertThat(result).isEqualTo(ApplyResult(applied = 2, failed = 1, kept = 0))
        assertThat(log).any { it.startsWith("  ✗ o/r: create 'type: dependency'") }
    }
}

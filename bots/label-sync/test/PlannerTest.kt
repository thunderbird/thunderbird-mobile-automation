package org.thunderbird.labelsync

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import assertk.assertions.prop
import de.infix.testBalloon.framework.core.testSuite

private val shared =
    mapOf(
        "base" to
            listOf(
                LabelSpec("priority: high", "fbca04", "High"),
                LabelSpec("type: dependency", "c6e4f0", "Deps"),
                LabelSpec("type: enhancement", "a2eeef", "Improves"),
            )
    )

private fun team(
    renames: Map<String, String> = emptyMap(),
    toIssueType: Map<String, String> = emptyMap(),
    retired: List<Retired> = emptyList(),
    exceptions: List<String> = emptyList(),
) =
    Team(
        "android.yml",
        TeamFile(
            team = "Android",
            issueTypes = toIssueType.isNotEmpty(),
            repos = mapOf("o/a" to listOf("base"), "o/b" to listOf("base")),
            renames = renames,
            toIssueType = toIssueType,
            retired = retired,
            unmanagedExceptions = exceptions,
        ),
        shared,
    )

private fun live(vararg labels: Triple<String, String, String?>) = labels.map {
    GitHubLabel(it.first, it.second, it.third)
}

val PlannerTest by testSuite {
    test("in sync when labels match, ignoring color case") {
        val result =
            plan(
                team(),
                "o/a",
                live(
                    Triple("priority: high", "FBCA04", "High"),
                    Triple("type: dependency", "c6e4f0", "Deps"),
                    Triple("type: enhancement", "a2eeef", "Improves"),
                ),
            )

        assertThat(result.inSync).isTrue()
        assertThat(result.unmanaged).isEmpty()
    }

    test("creates missing labels and updates changed ones") {
        val result =
            plan(
                team(),
                "o/a",
                live(
                    Triple("Priority: High", "ffffff", null),
                    Triple("type: dependency", "c6e4f0", "Deps"),
                ),
            )

        assertThat(result.actions)
            .containsExactly(
                Action.Update(
                    GitHubLabel("Priority: High", "ffffff", null),
                    shared.getValue("base")[0],
                    listOf(
                        "name 'Priority: High' → 'priority: high'",
                        "color ffffff → fbca04",
                        "description",
                    ),
                ),
                Action.Create(shared.getValue("base")[2]),
            )
    }

    test("renames instead of creating, so issues keep the label") {
        val dependencies =
            GitHubLabel("dependencies", "0366d6", "Pull requests that update a dependency file")
        val result =
            plan(
                team(
                    renames =
                        mapOf(
                            "dependencies" to "type: dependency",
                            "enhancement" to "type: enhancement",
                        )
                ),
                "o/a",
                listOf(
                    GitHubLabel("priority: high", "fbca04", "High"),
                    dependencies,
                    GitHubLabel("type: enhancement", "a2eeef", "Improves"),
                    GitHubLabel("enhancement", "a2eeef", "New feature or request"),
                ),
            )

        assertThat(result.actions)
            .containsExactly(Action.Rename(dependencies, shared.getValue("base")[1]))
        assertThat(result.conflicts.map { it.label }).containsExactly("enhancement")
        assertThat(result.unmanaged).isEmpty()
    }

    test("moves issue-kind labels to issue types and deletes retired labels for the listed repos") {
        val team =
            team(
                toIssueType = mapOf("bug" to "Bug"),
                retired =
                    listOf(Retired("question"), Retired("type: gradle", repos = listOf("o/b"))),
            )
        val labels =
            live(
                Triple("priority: high", "fbca04", "High"),
                Triple("type: dependency", "c6e4f0", "Deps"),
                Triple("type: enhancement", "a2eeef", "Improves"),
                Triple("Bug", "d73a4a", null),
                Triple("question", "d876e3", null),
                Triple("type: gradle", "000000", null),
            )

        val a = plan(team, "o/a", labels)
        assertThat(a.actions.map { it.label }).containsExactly("Bug", "question")
        assertThat(a.actions[0])
            .isInstanceOf(Action.MoveToIssueType::class)
            .prop(Action.MoveToIssueType::issueType)
            .isEqualTo("Bug")
        assertThat(a.unmanaged.map { it.name }).containsExactly("type: gradle")

        val b = plan(team, "o/b", labels)
        assertThat(b.actions.map { it.label }).containsExactly("Bug", "question", "type: gradle")
        assertThat(b.unmanaged).isEmpty()
    }

    test("reports unmanaged labels except the exceptions") {
        val result =
            plan(
                team(exceptions = listOf("RLS")),
                "o/a",
                live(Triple("rls", "c2e0c6", null), Triple("quick-win", "357b1d", "Quick")),
            )

        assertThat(result.unmanaged.map { it.name }).containsExactly("quick-win")
    }
}

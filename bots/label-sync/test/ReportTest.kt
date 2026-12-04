package org.thunderbird.labelsync

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import de.infix.testBalloon.framework.core.testSuite

private val old = GitHubLabel("enhancement", "a2eeef", "")
private val spec = LabelSpec("feature: enhancement", "a2eeef", "Improves an existing feature")
private val usage: Usage = mapOf("o/r" to mapOf("bug" to 1, "question" to 3))

private fun repoPlan(
    actions: List<Action> = emptyList(),
    conflicts: List<Conflict> = emptyList(),
    unmanaged: List<GitHubLabel> = emptyList(),
) = RepoPlan("Android", "o/r", actions, conflicts, unmanaged)

val ReportTest by testSuite {
    test("describes each kind of action") {
        fun describe(action: Action) = describe(action, "o/r", usage)

        assertThat(describe(Action.Create(spec)))
            .isEqualTo("create `feature: enhancement` (a2eeef)")
        assertThat(describe(Action.Update(old, spec, listOf("color", "description"))))
            .isEqualTo("update `feature: enhancement`: color, description")
        assertThat(describe(Action.Rename(old, spec)))
            .isEqualTo("rename `enhancement` → `feature: enhancement`, also description")
        assertThat(
                describe(Action.Rename(old.copy(color = "#000000"), spec.copy(description = "")))
            )
            .isEqualTo("rename `enhancement` → `feature: enhancement`, also color 000000 → a2eeef")
        assertThat(describe(Action.MoveToIssueType(GitHubLabel("Bug", "d73a4a"), "Bug")))
            .isEqualTo("move `Bug` to issue type **Bug**, then delete it (1 issue/PR)")
        assertThat(describe(Action.Delete(GitHubLabel("question", "d876e3"))))
            .isEqualTo("delete `question` (3 issues/PRs)")
        assertThat(describe(Action.Delete(GitHubLabel("odd`name", "d876e3"))))
            .isEqualTo("delete `odd'name` (usage unknown)")
    }

    test("plan headline") {
        assertThat(renderPlan(emptyList(), usage, emptyList())).contains("No repo could be read.")
        assertThat(renderPlan(listOf(repoPlan()), usage, emptyList()))
            .contains("All 1 repos are in sync.")
        val drift =
            renderPlan(
                listOf(repoPlan(), repoPlan(listOf(Action.Create(spec)))),
                usage,
                listOf("a note"),
            )
        assertThat(drift).contains("1 of 2 repos need changes.")
        assertThat(drift).contains("> a note")
        assertThat(drift).contains("## Android\n\n### o/r\n\nIn sync.")
    }

    test("plan lists conflicts and unmanaged labels") {
        val text =
            renderPlan(
                listOf(
                    repoPlan(
                        conflicts = listOf(Conflict("enhancement", "can't rename")),
                        unmanaged = listOf(GitHubLabel("rls", "000000")),
                    )
                ),
                usage,
                emptyList(),
            )
        assertThat(text).contains("- ⚠️ `enhancement`: can't rename")
        assertThat(text).contains("Unmanaged: `rls`")
    }

    test("unmanaged report") {
        assertThat(renderUnmanaged(listOf(repoPlan()), usage, emptyList()))
            .contains("Every label is managed or an exception.")

        val text =
            renderUnmanaged(
                listOf(repoPlan(unmanaged = listOf(GitHubLabel("say \"hi\"", "#ABCDEF", " ")))),
                usage,
                emptyList(),
            )
        assertThat(text).contains("## o/r (Android)")
        assertThat(text).contains("- `say \"hi\"`, abcdef, usage unknown\n")
        assertThat(text).contains("- name: \"say \\\"hi\\\"\"\n  color: \"abcdef\"\n# prune")
        assertThat(text).doesNotContain("description:")
    }

    test("yamlString escapes quotes and backslashes") {
        assertThat(yamlString("a \"b\" \\c")).isEqualTo("\"a \\\"b\\\" \\\\c\"")
    }
}

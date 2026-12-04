package org.thunderbird.labelsync

import assertk.assertThat
import assertk.assertions.any
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import de.infix.testBalloon.framework.core.testSuite
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.exists
import kotlin.io.path.readText

private fun config(shared: String, vararg teams: Pair<String, String>) =
    Config(
        Config.parseShared(shared),
        teams.map { (file, text) ->
            Team(file, Config.parseTeam(text), Config.parseShared(shared).groups)
        },
    )

private val sharedYaml =
    """
    groups:
      base:
        - name: tb-team
          color: c2c2c2
        - name: "priority: high"
          color: fbca04
    """
        .trimIndent()

val ValidationTest by testSuite {
    test("valid config has no errors") {
        val errors =
            validate(
                config(
                    sharedYaml,
                    "a.yml" to
                        """
                        team: A
                        issue-types: true
                        repos:
                          o/a: [base, kinds]
                        groups:
                          kinds:
                            - name: "type: enhancement"
                              color: a2eeef
                        renames:
                          enhancement: "type: enhancement"
                        to-issue-type:
                          bug: Bug
                        retired:
                          - name: question
                        unmanaged-exceptions: [rls]
                        """
                            .trimIndent(),
                ),
                requiredLabels = mapOf("o/a" to setOf("tb-team", "Priority: High")),
            )

        assertThat(errors).isEmpty()
    }

    test("reports broken references and contradictions") {
        val errors =
            validate(
                config(
                    sharedYaml,
                    "a.yml" to
                        """
                        team: A
                        repos:
                          o/a: [base, missing]
                          o/b: [base]
                        groups:
                          base:
                            - name: x
                              color: nothex
                        renames:
                          tb-team: nowhere
                        to-issue-type:
                          bug: Bug
                        retired:
                          - name: "priority: high"
                            repos: [o/a, o/zzz]
                        unmanaged-exceptions: [tb-team]
                        """
                            .trimIndent(),
                    "b.yml" to
                        """
                        team: B
                        repos:
                          o/b: [base]
                        """
                            .trimIndent(),
                ),
                requiredLabels =
                    mapOf("o/c" to setOf("tb-team"), "o/a" to setOf("status: blocked")),
            )

        for (part in
            listOf(
                "color 'nothex'",
                "group 'base' is also defined",
                "uses unknown group 'missing'",
                "rename source 'tb-team' is still a managed label",
                "rename target 'nowhere' isn't managed",
                "to-issue-type needs 'issue-types: true'",
                "names 'o/zzz'",
                "'priority: high' is retired in 'o/a' but still managed there",
                "exception 'tb-team' is a managed label",
                "'o/b' is also listed in team 'A'",
                "'o/c' is used by stale-pr-reminder but isn't in any team",
                "'status: blocked' is used by stale-pr-reminder but isn't managed in 'o/a'",
            )) {
            assertThat(errors).any { it.contains(part) }
        }
    }

    test("reads the labels stale-pr-reminder depends on") {
        val labels =
            stalePrReminderLabels(
                """
                labels:
                  exclude: ["status: blocked"]
                  maintainer: [tb-team]
                  rules:
                    - label: "priority: urgent"
                      priority: 0
                teams:
                  - name: Android
                    repos: [o/a, o/b]
                """
                    .trimIndent()
            )

        val names = setOf("status: blocked", "tb-team", "priority: urgent")
        assertThat(labels).isEqualTo(mapOf("o/a" to names, "o/b" to names))
    }

    // The real config in labels/ must stay valid, including what stale-pr-reminder needs.
    test("repository label config is valid") {
        val root =
            generateSequence(Path("").absolute()) { it.parent }
                .first { it.resolve("labels/shared.yml").exists() }
        val config = Config.load(root.resolve("labels"))
        val stalePr = root.resolve("bots/stale-pr-reminder/config.yml")

        assertThat(validate(config, stalePrReminderLabels(stalePr.readText()))).isEmpty()
        assertThat(config.teams.map { it.name }).containsExactly("Android", "iOS")
    }
}

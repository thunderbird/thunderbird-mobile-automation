package org.thunderbird.labelsync

/** Usage counts per repo and label key; a missing entry means unknown. */
typealias Usage = Map<String, Map<String, Int>>

private fun Usage.of(repo: String, label: String): String =
    this[repo]?.get(labelKey(label))?.let { if (it == 1) "1 issue/PR" else "$it issues/PRs" }
        ?: "usage unknown"

private fun code(text: String) = "`${text.replace("`", "'")}`"

fun describe(action: Action, repo: String, usage: Usage): String =
    when (action) {
        is Action.Create -> "create ${code(action.spec.name)} (${action.spec.color})"
        is Action.Update -> "update ${code(action.spec.name)}: ${action.changes.joinToString(", ")}"
        is Action.Rename ->
            buildString {
                append("rename ${code(action.current.name)} → ${code(action.spec.name)}")
                val also = buildList {
                    val (from, to) =
                        normalizeColor(action.current.color) to normalizeColor(action.spec.color)
                    if (from != to) add("color $from → $to")
                    if (action.current.description.orEmpty() != action.spec.description)
                        add("description")
                }
                if (also.isNotEmpty()) append(", also ${also.joinToString(", ")}")
            }
        is Action.MoveToIssueType ->
            "move ${code(action.current.name)} to issue type **${action.issueType}**, " +
                "then delete it (${usage.of(repo, action.label)})"
        is Action.Delete -> "delete ${code(action.current.name)} (${usage.of(repo, action.label)})"
    }

fun renderPlan(plans: List<RepoPlan>, usage: Usage, notes: List<String>): String = buildString {
    appendLine("# Label sync plan")
    appendLine()
    val changed = plans.count { !it.inSync }
    appendLine(
        when {
            plans.isEmpty() -> "No repo could be read."
            changed == 0 -> "All ${plans.size} repos are in sync."
            else -> "$changed of ${plans.size} repos need changes."
        }
    )
    appendLine()
    notes.forEach { appendLine("> $it") }
    if (notes.isNotEmpty()) appendLine()

    for ((team, teamPlans) in plans.groupBy { it.team }) {
        appendLine("## $team")
        appendLine()
        for (plan in teamPlans) {
            appendLine("### ${plan.repo}")
            appendLine()
            if (plan.inSync) appendLine("In sync.")
            plan.actions.forEach { appendLine("- ${describe(it, plan.repo, usage)}") }
            plan.conflicts.forEach { appendLine("- ⚠️ ${code(it.label)}: ${it.message}") }
            if (plan.unmanaged.isNotEmpty()) {
                appendLine()
                appendLine("Unmanaged: ${plan.unmanaged.joinToString(", ") { code(it.name) }}")
            }
            appendLine()
        }
    }
}

fun renderUnmanaged(plans: List<RepoPlan>, usage: Usage, notes: List<String>): String =
    buildString {
        appendLine("# Unmanaged labels")
        appendLine()
        val withUnmanaged = plans.filter { it.unmanaged.isNotEmpty() }
        if (withUnmanaged.isEmpty()) {
            appendLine("Every label is managed or an exception.")
            return@buildString
        }
        appendLine(
            "To **adopt** a label, add it to a group the repo uses. " +
                "To **prune** it, add it to `retired` in the team file."
        )
        appendLine("To keep it as it is, add it to `unmanaged-exceptions`.")
        appendLine()
        notes.forEach { appendLine("> $it") }
        if (notes.isNotEmpty()) appendLine()

        for (plan in withUnmanaged) {
            appendLine("## ${plan.repo} (${plan.team})")
            appendLine()
            for (label in plan.unmanaged) {
                val description =
                    label.description?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                val usage = usage.of(plan.repo, label.name)
                appendLine(
                    "- ${code(label.name)}, ${normalizeColor(label.color)}, $usage$description"
                )
            }
            appendLine()
            appendLine("```yaml")
            appendLine("# adopt")
            for (label in plan.unmanaged) {
                appendLine("- name: ${yamlString(label.name)}")
                appendLine("  color: ${yamlString(normalizeColor(label.color))}")
                label.description
                    ?.takeIf { it.isNotBlank() }
                    ?.let { appendLine("  description: ${yamlString(it)}") }
            }
            appendLine("# prune")
            appendLine("retired:")
            for (label in plan.unmanaged) {
                appendLine("  - name: ${yamlString(label.name)}")
                appendLine("    repos: [${plan.repo}]")
            }
            appendLine("```")
            appendLine()
        }
    }

fun yamlString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

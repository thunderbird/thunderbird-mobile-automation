package org.thunderbird.labelsync

/** What an action does, without usage counts (apply has just shown them in the plan). */
fun summary(action: Action): String =
    when (action) {
        is Action.Create -> "create '${action.spec.name}'"
        is Action.Update -> "update '${action.spec.name}' (${action.changes.joinToString(", ")})"
        is Action.Rename -> "rename '${action.current.name}' → '${action.spec.name}'"
        is Action.MoveToIssueType ->
            "move '${action.current.name}' to issue type ${action.issueType}"
        is Action.Delete -> "delete '${action.current.name}'"
    }

/**
 * Makes the changes of one repo's plan, in the plan's order (renames, updates and creates,
 * issue-type moves, deletes). Conflicts are left alone. A failed call is reported and the next
 * action still runs.
 */
suspend fun applyPlan(github: GitHub, plan: RepoPlan, log: (String) -> Unit): ApplyResult {
    var applied = 0
    var failed = 0
    var kept = 0
    val repo = plan.repo

    for (action in plan.actions) {
        try {
            val keptBecause = perform(github, repo, action, log)
            if (keptBecause == null) {
                log("  ✓ $repo: ${summary(action)}")
                applied++
            } else {
                log("  – $repo: kept '${action.label}': $keptBecause")
                kept++
            }
        } catch (e: GitHubException) {
            log("  ✗ $repo: ${summary(action)}: ${e.message}")
            failed++
        }
    }
    for (conflict in plan.conflicts) log(
        "  – $repo: skipped '${conflict.label}': ${conflict.message}"
    )
    return ApplyResult(applied, failed, kept)
}

/** Makes one change. Returns why the label was kept instead, or null when the change was made. */
private suspend fun perform(
    github: GitHub,
    repo: String,
    action: Action,
    log: (String) -> Unit,
): String? {
    when (action) {
        is Action.Create -> github.createLabel(repo, action.spec)
        is Action.Update -> github.updateLabel(repo, action.current.name, action.spec)
        is Action.Rename -> github.updateLabel(repo, action.current.name, action.spec)
        is Action.Delete -> github.deleteLabel(repo, action.current.name)
        is Action.MoveToIssueType -> return moveToIssueType(github, repo, action, log)
    }
    return null
}

/**
 * Sets the issue type on the label's issues that have none, then deletes the label. Returns why the
 * label was kept instead: issues with another type, or PRs (which can't have a type and would lose
 * the label silently).
 */
private suspend fun moveToIssueType(
    github: GitHub,
    repo: String,
    action: Action.MoveToIssueType,
    log: (String) -> Unit,
): String? {
    val items = github.issuesWithLabel(repo, action.current.name)
    val pullRequests = items.filter { it.isPullRequest }
    val issues = items.filterNot { it.isPullRequest }
    val otherType = issues.filter {
        it.type != null && !it.type.name.equals(action.issueType, ignoreCase = true)
    }

    for (issue in issues.filter { it.type == null }) {
        github.setIssueType(repo, issue.number, action.issueType)
        log("    $repo#${issue.number}: type ${action.issueType}")
    }

    val reasons = buildList {
        if (otherType.isNotEmpty()) {
            add(
                "issues with another type: " +
                    otherType.joinToString(", ") { "#${it.number} (${it.type?.name})" }
            )
        }
        if (pullRequests.isNotEmpty())
            add("PRs carry it: " + pullRequests.joinToString(", ") { "#${it.number}" })
    }
    if (reasons.isNotEmpty()) return reasons.joinToString("; ")

    github.deleteLabel(repo, action.current.name)
    return null
}

data class ApplyResult(val applied: Int, val failed: Int, val kept: Int)

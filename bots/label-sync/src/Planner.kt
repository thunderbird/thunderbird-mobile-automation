package org.thunderbird.labelsync

/** One change to bring a repo's labels in line with the config. */
sealed interface Action {
    val label: String

    data class Create(val spec: LabelSpec) : Action {
        override val label
            get() = spec.name
    }

    /** Changes the name's case, the color or the description. */
    data class Update(val current: GitHubLabel, val spec: LabelSpec, val changes: List<String>) :
        Action {
        override val label
            get() = spec.name
    }

    /** Renames keep the label on existing issues and PRs. */
    data class Rename(val current: GitHubLabel, val spec: LabelSpec) : Action {
        override val label
            get() = current.name
    }

    /** Sets the issue type on issues with the label, then deletes the label. */
    data class MoveToIssueType(val current: GitHubLabel, val issueType: String) : Action {
        override val label
            get() = current.name
    }

    data class Delete(val current: GitHubLabel) : Action {
        override val label
            get() = current.name
    }
}

/** Something the tool won't resolve on its own. */
data class Conflict(val label: String, val message: String)

data class RepoPlan(
    val team: String,
    val repo: String,
    val actions: List<Action>,
    val conflicts: List<Conflict>,
    /** Labels no config manages and that aren't exceptions. */
    val unmanaged: List<GitHubLabel>,
) {
    val inSync: Boolean
        get() = actions.isEmpty() && conflicts.isEmpty()
}

fun plan(team: Team, repo: String, live: List<GitHubLabel>): RepoPlan =
    RepoPlanner(team, repo, live).plan()

/** Builds one repo's plan. [handled] collects the live labels the config accounts for. */
private class RepoPlanner(
    private val team: Team,
    private val repo: String,
    private val live: List<GitHubLabel>,
) {
    private val liveByKey = live.associateBy { labelKey(it.name) }
    private val desired = team.desiredLabels(repo)
    private val handled = mutableSetOf<String>()
    private val actions = mutableListOf<Action>()
    private val conflicts = mutableListOf<Conflict>()
    private val renamedTo = mutableSetOf<String>()

    fun plan(): RepoPlan {
        // Renames first, so the target isn't created next to the old label.
        planRenames()
        desired.forEach(::planDesired)
        if (team.config.issueTypes) {
            for ((label, type) in team.config.toIssueType) {
                planRemoval(label) { Action.MoveToIssueType(it, type) }
            }
        }
        team.retiredIn(repo).forEach { name -> planRemoval(name) { Action.Delete(it) } }

        val exceptions = team.config.unmanagedExceptions.map(::labelKey).toSet()
        val unmanaged =
            live
                .filter { labelKey(it.name) !in handled && labelKey(it.name) !in exceptions }
                .sortedBy { labelKey(it.name) }
        return RepoPlan(team.name, repo, actions, conflicts, unmanaged)
    }

    private fun planRenames() {
        val desiredByKey = desired.associateBy { labelKey(it.name) }
        for ((from, to) in team.config.renames) {
            val old = liveByKey[labelKey(from)]
            val spec = desiredByKey[labelKey(to)] // null when the repo doesn't manage the target
            if (old != null && spec != null) planRename(old, spec)
        }
    }

    private fun planRename(old: GitHubLabel, spec: LabelSpec) {
        handled += labelKey(old.name)
        val target = labelKey(spec.name)
        if (target in liveByKey || target in renamedTo) {
            conflicts +=
                Conflict(
                    old.name,
                    "can't rename to '${spec.name}', which already exists; " +
                        "move its issues over and delete '${old.name}' by hand",
                )
        } else {
            actions += Action.Rename(old, spec)
            renamedTo += target
        }
    }

    private fun planDesired(spec: LabelSpec) {
        val key = labelKey(spec.name)
        handled += key
        val current = liveByKey[key]
        when {
            key in renamedTo -> Unit
            current == null -> actions += Action.Create(spec)
            else -> {
                val changes = changes(current, spec)
                if (changes.isNotEmpty()) actions += Action.Update(current, spec, changes)
            }
        }
    }

    /** A deletion or issue-type move, unless the label doesn't exist or is already handled. */
    private fun planRemoval(name: String, action: (GitHubLabel) -> Action) {
        val current = liveByKey[labelKey(name)]
        if (current != null && handled.add(labelKey(name))) actions += action(current)
    }
}

/** How a live label differs from its spec. */
private fun changes(current: GitHubLabel, spec: LabelSpec): List<String> = buildList {
    if (current.name != spec.name) add("name '${current.name}' → '${spec.name}'")
    if (normalizeColor(current.color) != normalizeColor(spec.color)) {
        add("color ${normalizeColor(current.color)} → ${normalizeColor(spec.color)}")
    }
    if (current.description.orEmpty() != spec.description) add("description")
}

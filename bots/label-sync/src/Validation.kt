package org.thunderbird.labelsync

/** GitHub's limit for label descriptions. */
private const val MAX_DESCRIPTION_LENGTH = 100
private val HEX_COLOR = Regex("^[0-9a-fA-F]{6}$")
private val REPO_NAME = Regex("^[\\w.-]+/[\\w.-]+$")

/**
 * Offline checks of the label config. Returns error messages; empty means valid.
 *
 * [requiredLabels] maps repo -> label names something else depends on (e.g. stale-pr-reminder);
 * each must be managed in that repo.
 */
fun validate(config: Config, requiredLabels: Map<String, Set<String>> = emptyMap()): List<String> {
    val errors = mutableListOf<String>()
    checkGroups(errors, Config.SHARED_FILE, config.shared.groups)
    val teamOfRepo = mutableMapOf<String, String>()
    for (team in config.teams) TeamValidation(team, config.shared, errors).run(teamOfRepo)
    checkRequiredLabels(errors, config, requiredLabels)
    return errors
}

private fun checkGroups(
    errors: MutableList<String>,
    where: String,
    groups: Map<String, List<LabelSpec>>,
) {
    for ((group, labels) in groups) {
        val seen = mutableSetOf<String>()
        for (label in labels) {
            val at = "$where: group '$group': '${label.name}'"
            if (label.name.isBlank()) errors += "$where: group '$group': label with empty name"
            if (!HEX_COLOR.matches(normalizeColor(label.color))) {
                errors += "$at: color '${label.color}' isn't a 6-digit hex color"
            }
            if (label.description.length > MAX_DESCRIPTION_LENGTH) {
                errors += "$at: description is longer than $MAX_DESCRIPTION_LENGTH characters"
            }
            if (!seen.add(labelKey(label.name))) errors += "$at: listed twice"
        }
    }
}

private fun checkRequiredLabels(
    errors: MutableList<String>,
    config: Config,
    requiredLabels: Map<String, Set<String>>,
) {
    val managedByRepo =
        config.repos.associate { (team, repo) ->
            repo to team.desiredLabels(repo).map { labelKey(it.name) }.toSet()
        }
    for ((repo, labels) in requiredLabels) {
        val managed = managedByRepo[repo]
        if (managed == null) {
            errors += "'$repo' is used by stale-pr-reminder but isn't in any team"
        } else {
            for (label in labels.filter { labelKey(it) !in managed }.sorted()) {
                errors += "'$label' is used by stale-pr-reminder but isn't managed in '$repo'"
            }
        }
    }
}

/** The checks of one team file. */
private class TeamValidation(
    private val team: Team,
    private val shared: SharedFile,
    private val errors: MutableList<String>,
) {
    private val file = team.file
    private val config = team.config
    private val managed =
        config.repos.keys.flatMap { team.desiredLabels(it) }.map { labelKey(it.name) }.toSet()
    private val renameSources = config.renames.keys.map(::labelKey).toSet()
    private val issueTypeSources = config.toIssueType.keys.map(::labelKey).toSet()

    fun run(teamOfRepo: MutableMap<String, String>) {
        checkGroups(errors, file, config.groups)
        checkGroupDefinitions()
        checkRepos(teamOfRepo)
        checkRenames()
        checkIssueTypes()
        config.retired.forEach(::checkRetired)
        for (exception in config.unmanagedExceptions.filter { labelKey(it) in managed }) {
            errors += "$file: exception '$exception' is a managed label"
        }
    }

    /** Team groups don't shadow shared ones, and a label name has one definition in the team. */
    private fun checkGroupDefinitions() {
        for (group in config.groups.keys.filter { it in shared.groups }) {
            errors += "$file: group '$group' is also defined in ${Config.SHARED_FILE}"
        }
        val definedIn = mutableMapOf<String, String>()
        for ((group, labels) in team.groups) {
            for (label in labels) {
                val other = definedIn.putIfAbsent(labelKey(label.name), group)
                if (other != null && other != group) {
                    errors += "$file: '${label.name}' is defined in groups '$other' and '$group'"
                }
            }
        }
    }

    private fun checkRepos(teamOfRepo: MutableMap<String, String>) {
        for ((repo, groups) in config.repos) {
            if (!REPO_NAME.matches(repo)) errors += "$file: '$repo' isn't an owner/repo name"
            teamOfRepo.put(repo, team.name)?.let {
                errors += "$file: '$repo' is also listed in team '$it'"
            }
            for (group in groups.filter { it !in team.groups }) {
                errors += "$file: '$repo' uses unknown group '$group'"
            }
            if (groups.size != groups.toSet().size) errors += "$file: '$repo' lists a group twice"
        }
    }

    private fun checkRenames() {
        for ((from, to) in config.renames) {
            if (labelKey(from) in managed) {
                errors += "$file: rename source '$from' is still a managed label"
            }
            if (labelKey(to) !in managed) {
                errors += "$file: rename target '$to' isn't managed in any repo"
            }
            if (labelKey(to) in renameSources) {
                errors += "$file: rename target '$to' is itself renamed"
            }
        }
    }

    private fun checkIssueTypes() {
        if (config.toIssueType.isNotEmpty() && !config.issueTypes) {
            errors += "$file: to-issue-type needs 'issue-types: true'"
        }
        for (label in config.toIssueType.keys) {
            if (labelKey(label) in managed) {
                errors += "$file: '$label' moves to an issue type but is still a managed label"
            }
            if (labelKey(label) in renameSources) {
                errors += "$file: '$label' is both renamed and moved to an issue type"
            }
        }
    }

    private fun checkRetired(retired: Retired) {
        val key = labelKey(retired.name)
        if (key in renameSources || key in issueTypeSources) {
            errors += "$file: retired '${retired.name}' is also renamed or moved to an issue type"
        }
        for (repo in retired.repos.orEmpty().filter { it !in config.repos }) {
            errors +=
                "$file: retired '${retired.name}' names '$repo', which isn't a repo of this team"
        }
        val repos = (retired.repos ?: config.repos.keys).filter { it in config.repos }
        for (repo in repos.filter { r -> team.desiredLabels(r).any { labelKey(it.name) == key } }) {
            errors += "$file: '${retired.name}' is retired in '$repo' but still managed there"
        }
    }
}

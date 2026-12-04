package org.thunderbird.labelsync

/** In-memory GitHub: one repo's labels and issues. */
internal class FakeGitHub(
    labels: List<GitHubLabel>,
    val issues: MutableMap<String, MutableList<LabeledIssue>> = mutableMapOf(),
) : GitHub {
    val labels = labels.toMutableList()
    val types = mutableMapOf<Int, String>()
    var failOn: String? = null

    private fun find(name: String) = labels.indexOfFirst { it.name.equals(name, ignoreCase = true) }

    private fun maybeFail(name: String) {
        if (name == failOn) throw GitHubException("HTTP 422", 422)
    }

    override suspend fun labels(repo: String) = labels.toList()

    override suspend fun issueTypes(org: String) = listOf(IssueType("Bug"))

    override suspend fun countWithLabel(repo: String, label: String) = issues[label]?.size ?: 0

    override suspend fun issuesWithLabel(repo: String, label: String) = issues[label].orEmpty()

    override suspend fun createLabel(repo: String, spec: LabelSpec) {
        maybeFail(spec.name)
        labels += GitHubLabel(spec.name, spec.color, spec.description)
    }

    override suspend fun updateLabel(repo: String, currentName: String, spec: LabelSpec) {
        maybeFail(spec.name)
        labels[find(currentName)] = GitHubLabel(spec.name, spec.color, spec.description)
        issues.remove(currentName)?.let { issues[spec.name] = it }
    }

    override suspend fun deleteLabel(repo: String, name: String) {
        labels.removeAt(find(name))
        issues.remove(name)
    }

    override suspend fun setIssueType(repo: String, number: Int, type: String) {
        types[number] = type
    }
}

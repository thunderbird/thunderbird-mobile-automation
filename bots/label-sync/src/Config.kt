package org.thunderbird.labelsync

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** A label as it should exist in a repo. */
@Serializable
data class LabelSpec(
    val name: String,
    val color: String,
    val description: String = "",
)

/** labels/shared.yml: label groups any team can use. */
@Serializable data class SharedFile(val groups: Map<String, List<LabelSpec>> = emptyMap())

/** A label to delete, from every repo of the team or only from the listed ones. */
@Serializable
data class Retired(
    val name: String,
    val repos: List<String>? = null,
)

/** labels/<team>.yml: one team's repos, its own groups, and how to clean up old labels. */
@Serializable
data class TeamFile(
    val team: String,
    /** The team uses GitHub issue types for issue kinds (bug, feature, task, ...). */
    @SerialName("issue-types") val issueTypes: Boolean = false,
    /** Repo -> label groups it uses, from shared.yml or this file. */
    val repos: Map<String, List<String>>,
    val groups: Map<String, List<LabelSpec>> = emptyMap(),
    /**
     * Old name -> new name. Applied in repos that manage the new name; keeps the label on issues.
     */
    val renames: Map<String, String> = emptyMap(),
    /** Label -> issue type. Issues with the label get the type, then the label is deleted. */
    @SerialName("to-issue-type") val toIssueType: Map<String, String> = emptyMap(),
    val retired: List<Retired> = emptyList(),
    /** Unmanaged labels that are left alone on purpose and not reported. */
    @SerialName("unmanaged-exceptions") val unmanagedExceptions: List<String> = emptyList(),
)

/** A team file together with the shared groups. */
data class Team(
    val file: String,
    val config: TeamFile,
    val shared: Map<String, List<LabelSpec>>,
) {
    val name: String
        get() = config.team

    /**
     * Shared and team groups. A team group with a shared group's name is an error (see [validate]);
     * the shared one wins.
     */
    val groups: Map<String, List<LabelSpec>>
        get() = config.groups + shared

    /**
     * The labels a repo should have. Unknown groups are skipped here and reported by [validate].
     */
    fun desiredLabels(repo: String): List<LabelSpec> =
        config.repos[repo].orEmpty().flatMap { groups[it].orEmpty() }

    fun retiredIn(repo: String): List<String> =
        config.retired.filter { it.repos == null || repo in it.repos }.map { it.name }
}

data class Config(
    val shared: SharedFile,
    val teams: List<Team>,
) {
    val repos: List<Pair<Team, String>>
        get() = teams.flatMap { team -> team.config.repos.keys.map { team to it } }

    companion object {
        const val SHARED_FILE = "shared.yml"

        private val yaml = Yaml(configuration = YamlConfiguration(strictMode = true))

        fun parseShared(text: String): SharedFile =
            yaml.decodeFromString(SharedFile.serializer(), text)

        fun parseTeam(text: String): TeamFile = yaml.decodeFromString(TeamFile.serializer(), text)

        /** Parse errors name the file, as an [IllegalArgumentException]. */
        private fun <T> parseFile(path: Path, parse: (String) -> T): T =
            try {
                parse(path.readText())
            } catch (e: SerializationException) {
                throw IllegalArgumentException("${path.name}: ${e.message}", e)
            }

        /**
         * Loads shared.yml and every other .yml file in [dir] as a team file.
         *
         * @throws IllegalArgumentException for a missing directory or an invalid file
         * @throws java.io.IOException when a file can't be read
         */
        fun load(dir: Path): Config {
            require(dir.isDirectory()) { "Label config directory not found: $dir" }
            val sharedPath = dir.resolve(SHARED_FILE)
            val shared =
                if (sharedPath.exists()) parseFile(sharedPath, ::parseShared) else SharedFile()
            val teams =
                dir.listDirectoryEntries("*.yml")
                    .filter { it.name != SHARED_FILE }
                    .sortedBy { it.name }
                    .map { path -> Team(path.name, parseFile(path, ::parseTeam), shared.groups) }
            return Config(shared, teams)
        }
    }
}

/** GitHub compares label names case-insensitively. */
fun labelKey(name: String): String = name.lowercase()

fun normalizeColor(color: String): String = color.removePrefix("#").lowercase()

package org.thunderbird.labelsync

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar

/**
 * The labels bots/stale-pr-reminder/config.yml depends on, per repo it checks. Every label applies
 * to every repo, like in stale-pr-reminder itself.
 */
fun stalePrReminderLabels(configText: String): Map<String, Set<String>> {
    val root = Yaml.default.parseToYamlNode(configText) as? YamlMap ?: return emptyMap()

    val labels = root.get<YamlMap>("labels")
    val names = buildSet {
        addAll(labels?.get<YamlList>("exclude").scalars())
        addAll(labels?.get<YamlList>("maintainer").scalars())
        labels?.get<YamlList>("rules")?.items.orEmpty().forEach { rule ->
            (rule as? YamlMap)?.get<YamlScalar>("label")?.content?.let(::add)
        }
    }

    val repos =
        root.get<YamlList>("teams")?.items.orEmpty().flatMap { team ->
            (team as? YamlMap)?.get<YamlList>("repos").scalars()
        }
    return repos.associateWith { names }
}

private fun YamlList?.scalars(): List<String> =
    this?.items.orEmpty().mapNotNull { (it as? YamlScalar)?.content }

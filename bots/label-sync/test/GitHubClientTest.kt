package org.thunderbird.labelsync

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.prop
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf

private val json = headersOf(HttpHeaders.ContentType, "application/json")

private fun HttpRequestData.line(): String {
    val body = (body as? TextContent)?.text?.let { " $it" }.orEmpty()
    return "${method.value} ${url.encodedPath}$body"
}

val GitHubClientTest by testSuite {
    test("follows Link headers and sends auth") {
        val auth = mutableListOf<String?>()
        val engine = MockEngine { request ->
            auth += request.headers[HttpHeaders.Authorization]
            when (request.url.parameters["page"]) {
                null ->
                    respond(
                        """[{"name":"a","color":"000000","description":null,"id":1}]""",
                        headers =
                            headersOf(
                                HttpHeaders.ContentType to listOf("application/json"),
                                HttpHeaders.Link to
                                    listOf(
                                        "<https://api.example/repos/o/r/labels?per_page=100&page=2>; rel=\"next\""
                                    ),
                            ),
                    )
                "2" ->
                    respond("""[{"name":"b","color":"ffffff","description":"B"}]""", headers = json)
                else -> error("unexpected ${request.url}")
            }
        }

        val labels = GitHubClient("t", "https://api.example", engine).use { it.labels("o/r") }

        assertThat(labels)
            .containsExactly(GitHubLabel("a", "000000"), GitHubLabel("b", "ffffff", "B"))
        assertThat(auth).containsExactly("Bearer t", "Bearer t")
    }

    test("reports HTTP errors with status") {
        val engine = MockEngine {
            respond("""{"message":"Not Found"}""", HttpStatusCode.NotFound, json)
        }

        GitHubClient(null, "https://api.example", engine).use { github ->
            assertFailure { github.labels("o/missing") }
                .isInstanceOf(GitHubException::class)
                .prop(GitHubException::status)
                .isEqualTo(404)
        }
    }

    test("counts issues with a label through search") {
        val queries = mutableListOf<String?>()
        val engine = MockEngine { request ->
            queries += request.url.parameters["q"]
            respond("""{"total_count":7,"items":[]}""", headers = json)
        }

        val count =
            GitHubClient(null, "https://api.example", engine).use {
                it.countWithLabel("o/r", "type: bug")
            }

        assertThat(count).isEqualTo(7)
        assertThat(queries).containsExactly("repo:o/r label:\"type: bug\"")
    }

    test("writes labels with encoded names and JSON bodies") {
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            requests += request.line()
            respond("{}", headers = json)
        }

        GitHubClient("t", "https://api.example", engine).use { github ->
            github.createLabel("o/r", LabelSpec("type: UI/UX", "#D4C5F9", "UI"))
            github.updateLabel("o/r", "type: UI/UX", LabelSpec("type: design", "d4c5f9", "Design"))
            github.setIssueType("o/r", 7, "Bug")
        }

        assertThat(requests)
            .containsExactly(
                """POST /repos/o/r/labels {"name":"type: UI/UX","color":"d4c5f9","description":"UI"}""",
                "PATCH /repos/o/r/labels/type%3A%20UI%2FUX " +
                    """{"new_name":"type: design","color":"d4c5f9","description":"Design"}""",
                """PATCH /repos/o/r/issues/7 {"type":"Bug"}""",
            )
    }

    test("deletes a label by its encoded name") {
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            requests += request.line()
            respond("", HttpStatusCode.NoContent)
        }

        GitHubClient("t", "https://api.example", engine).use {
            it.deleteLabel("o/r", "good first issue")
        }

        assertThat(requests).containsExactly("DELETE /repos/o/r/labels/good%20first%20issue")
    }

    test("parses the next link") {
        assertThat(
                nextLink(
                    "<https://x/1>; rel=\"prev\", <https://x/2>; rel=\"next\", <https://x/9>; rel=\"last\""
                )
            )
            .isEqualTo("https://x/2")
        assertThat(nextLink("<https://x/1>; rel=\"prev\"")).isNull()
        assertThat(nextLink(null)).isNull()
    }
}

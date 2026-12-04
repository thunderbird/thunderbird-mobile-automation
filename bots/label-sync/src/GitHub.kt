package org.thunderbird.labelsync

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import java.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
data class GitHubLabel(
    val name: String,
    val color: String,
    val description: String? = null,
)

@Serializable data class IssueType(val name: String)

/** An issue or PR that carries a label. PRs can't have an issue type. */
@Serializable
data class LabeledIssue(
    val number: Int,
    val type: IssueType? = null,
    @SerialName("pull_request") val pullRequest: JsonObject? = null,
) {
    val isPullRequest: Boolean
        get() = pullRequest != null
}

@Serializable private data class SearchResult(@SerialName("total_count") val totalCount: Int)

@Serializable
private data class LabelBody(
    val name: String? = null,
    @SerialName("new_name") val newName: String? = null,
    val color: String,
    val description: String,
)

@Serializable private data class IssueTypeBody(val type: String)

/** Labels and issues per page; GitHub's maximum. */
private const val PAGE_SIZE = 100

/** How much of an error response goes into the message. */
private const val MAX_ERROR_BODY = 200

class GitHubException(message: String, val status: Int) : Exception(message)

interface GitHub {
    suspend fun labels(repo: String): List<GitHubLabel>

    suspend fun issueTypes(org: String): List<IssueType>

    /** Open and closed issues and PRs with the label. */
    suspend fun countWithLabel(repo: String, label: String): Int

    /** Open and closed issues and PRs with the label. */
    suspend fun issuesWithLabel(repo: String, label: String): List<LabeledIssue>

    suspend fun createLabel(repo: String, spec: LabelSpec)

    /**
     * Sets name, color and description of the label currently named [currentName]; a new name
     * renames it.
     */
    suspend fun updateLabel(repo: String, currentName: String, spec: LabelSpec)

    suspend fun deleteLabel(repo: String, name: String)

    suspend fun setIssueType(repo: String, number: Int, type: String)
}

class GitHubClient(
    token: String?,
    baseUrl: String = "https://api.github.com",
    engine: HttpClientEngine? = null,
) : GitHub, AutoCloseable {
    private val ownEngine = engine == null
    private val engine = engine ?: Java.create()

    private val http =
        HttpClient(this.engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            defaultRequest {
                url(baseUrl.trimEnd('/') + "/")
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header("X-GitHub-Api-Version", "2022-11-28")
                header(HttpHeaders.UserAgent, "thunderbird-mobile-automation")
                if (!token.isNullOrBlank()) header(HttpHeaders.Authorization, "Bearer $token")
            }
        }

    override suspend fun labels(repo: String): List<GitHubLabel> = paginate("repos/$repo/labels")

    override suspend fun issueTypes(org: String): List<IssueType> =
        checked(call(HttpMethod.Get, "orgs/$org/issue-types")).body()

    override suspend fun countWithLabel(repo: String, label: String): Int {
        val response =
            call(HttpMethod.Get, "search/issues") {
                parameter("q", "repo:$repo label:\"$label\"")
                parameter("per_page", 1)
            }
        return checked(response).body<SearchResult>().totalCount
    }

    override suspend fun issuesWithLabel(repo: String, label: String): List<LabeledIssue> =
        paginate("repos/$repo/issues") {
            parameter("labels", label)
            parameter("state", "all")
        }

    override suspend fun createLabel(repo: String, spec: LabelSpec) {
        checked(
            call(HttpMethod.Post, "repos/$repo/labels") {
                json(
                    LabelBody(
                        name = spec.name,
                        color = normalizeColor(spec.color),
                        description = spec.description,
                    )
                )
            }
        )
    }

    override suspend fun updateLabel(repo: String, currentName: String, spec: LabelSpec) {
        checked(
            call(HttpMethod.Patch, "repos/$repo/labels/${segment(currentName)}") {
                json(
                    LabelBody(
                        newName = spec.name,
                        color = normalizeColor(spec.color),
                        description = spec.description,
                    )
                )
            }
        )
    }

    override suspend fun deleteLabel(repo: String, name: String) {
        checked(call(HttpMethod.Delete, "repos/$repo/labels/${segment(name)}"))
    }

    override suspend fun setIssueType(repo: String, number: Int, type: String) {
        checked(call(HttpMethod.Patch, "repos/$repo/issues/$number") { json(IssueTypeBody(type)) })
    }

    private inline fun <reified T> HttpRequestBuilder.json(body: T) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend inline fun <reified T> paginate(
        path: String,
        noinline block: HttpRequestBuilder.() -> Unit = {},
    ): List<T> {
        val items = mutableListOf<T>()
        var response =
            call(HttpMethod.Get, path) {
                parameter("per_page", PAGE_SIZE)
                block()
            }
        while (true) {
            items += checked(response).body<List<T>>()
            val next = nextLink(response.headers[HttpHeaders.Link]) ?: break
            response = call(HttpMethod.Get, next)
        }
        return items
    }

    /**
     * A request whose network failures (DNS, refused connection, proxy) become a [GitHubException]
     * with status 0.
     */
    private suspend fun call(
        method: HttpMethod,
        url: String,
        block: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse =
        try {
            http.request(url) {
                this.method = method
                block()
            }
        } catch (e: IOException) {
            throw GitHubException(
                "${method.value} $url: network error: ${e.message ?: e::class.simpleName}",
                0,
            )
        }

    private suspend fun checked(response: HttpResponse): HttpResponse {
        if (response.status.isSuccess()) return response
        val hint =
            when {
                response.status == HttpStatusCode.Unauthorized -> " (is GITHUB_TOKEN valid?)"
                response.status == HttpStatusCode.Forbidden &&
                    response.headers["X-RateLimit-Remaining"] == "0" ->
                    " (rate limit reached; set GITHUB_TOKEN)"
                else -> ""
            }
        val request = response.call.request
        val body = response.bodyAsText().take(MAX_ERROR_BODY)
        throw GitHubException(
            "${request.method.value} ${request.url.encodedPath}: " +
                "HTTP ${response.status.value}$hint: $body",
            response.status.value,
        )
    }

    override fun close() {
        http.close()
        if (ownEngine) engine.close()
    }
}

/** A label name as one URL path segment: spaces, colons and slashes ("type: UI/UX") are encoded. */
fun segment(name: String): String = name.encodeURLParameter()

/** The `next` URL from a GitHub `Link` header. */
fun nextLink(header: String?): String? =
    header
        ?.split(",")
        ?.map { it.trim() }
        ?.firstOrNull { it.endsWith("rel=\"next\"") }
        ?.substringAfter("<")
        ?.substringBefore(">")

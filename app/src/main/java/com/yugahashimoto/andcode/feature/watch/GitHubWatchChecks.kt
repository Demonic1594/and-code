package com.yugahashimoto.andcode.feature.watch

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

/**
 * The GitHub side of [WatchChecker], over GitHub's REST API with the token the user connected in
 * AndCode's settings.
 *
 * Every request is conditional: the ETag (or, for notifications, Last-Modified) from the last
 * answer goes back with the next one, and GitHub answers `304 Not Modified` when nothing changed. A
 * 304 does not count against the token's rate limit, so a watch that polls every 30 seconds for an
 * hour costs almost nothing while nothing happens. What a check needs from an answer is kept in the
 * watch's memo under the request's key, so a 304 can be read without the body.
 *
 * The token is only ever sent to [API] (redirects are not followed, see [OkHttpWatchHttp]) and never
 * written to the memo, the store or an error message.
 */
internal class GitHubWatchChecks(
    private val http: WatchHttp,
    private val token: () -> String?,
    private val clock: () -> Long,
) {
    fun pullRequest(watch: AgentWatch): CheckResult =
        guarded(watch) { memo ->
            val repo = watch.target.getValue("repo")
            val number = watch.target.getValue("number")
            val pr = fetch("/repos/$repo/pulls/$number", "pr", memo, ::pullFields)
            val prUrl = pr["url"]
            val closed = pr["state"] == "closed"
            val merged = pr["merged"] == "true"
            when (watch.condition) {
                "merged" ->
                    when {
                        merged -> CheckResult.Fired("PR #$number in $repo was merged", "merged", prUrl, memo)
                        closed -> CheckResult.Fired("PR #$number in $repo was closed without merging", "closed", prUrl, memo)
                        else -> CheckResult.Waiting("open", memo)
                    }
                "closed" ->
                    if (closed) {
                        val how = if (merged) "merged" else "closed without merging"
                        CheckResult.Fired("PR #$number in $repo was $how", if (merged) "merged" else "closed", prUrl, memo)
                    } else {
                        CheckResult.Waiting("open", memo)
                    }
                "review" -> review(watch, repo, number, prUrl, memo)
                "comment" -> comment(watch, repo, number, prUrl, memo)
                else ->
                    when {
                        merged -> CheckResult.Fired("PR #$number in $repo was merged before its checks finished", "merged", prUrl, memo)
                        closed -> CheckResult.Fired("PR #$number in $repo was closed before its checks finished", "closed", prUrl, memo)
                        else -> checks(watch, repo, number, pr.getValue("sha"), prUrl, memo)
                    }
            }
        }

    private fun pullFields(body: String): Map<String, String> {
        val json = JSONObject(body)
        return mapOf(
            "sha" to json.getJSONObject("head").getString("sha"),
            "state" to json.optString("state"),
            "merged" to json.optBoolean("merged").toString(),
            "url" to json.optString("html_url"),
        )
    }

    private fun checks(
        watch: AgentWatch,
        repo: String,
        number: String,
        sha: String,
        prUrl: String?,
        memo: MutableMap<String, String>,
    ): CheckResult {
        val short = sha.take(SHORT_SHA)
        watch.target[AFTER_SHA]?.let { after ->
            // Waiting for a fix to be pushed: the failed commit's checks are old news.
            if (sha.startsWith(after) || after.startsWith(sha)) {
                return CheckResult.Waiting("waiting for a commit after ${after.take(SHORT_SHA)}", memo)
            }
        }
        // A new push moves the head: the old commit's checks and their ETags no longer apply.
        val runs =
            fetch("/repos/$repo/commits/$sha/check-runs?per_page=100", "runs", memo, ::checkRunFields, fresh = memo["head:runs"] != sha)
        memo["head:runs"] = sha
        val statuses = fetch("/repos/$repo/commits/$sha/status", "status", memo, ::statusFields, fresh = memo["head:status"] != sha)
        memo["head:status"] = sha
        val total = runs.count("total") + statuses.count("total")
        val pending = runs.count("pending") + statuses.count("pending")
        val failed = (runs.names("failed") + statuses.names("failed")).distinct()
        val checksUrl = prUrl?.let { "$it/checks" }
        return when {
            total == 0 && clock() - watch.createdAtMillis >= NO_CHECKS_GRACE_MILLIS ->
                CheckResult.Fired(
                    "No checks reported on PR #$number ($short) within ${NO_CHECKS_GRACE_MILLIS / 60_000} minutes",
                    "no_checks",
                    prUrl,
                    memo,
                )
            total == 0 -> CheckResult.Waiting("no checks reported on $short yet", memo)
            pending > 0 -> CheckResult.Waiting("$pending of $total checks still running on $short", memo)
            failed.isEmpty() -> CheckResult.Fired("All $total checks passed on PR #$number ($short)", "success", checksUrl, memo)
            else ->
                CheckResult.Fired(
                    "${failed.size} of $total checks failed on PR #$number ($short): ${failed.joinToString(", ")}",
                    "failure",
                    checksUrl,
                    memo,
                )
        }
    }

    private fun checkRunFields(body: String): Map<String, String> {
        val runs = JSONObject(body).optJSONArray("check_runs") ?: JSONArray()
        val items = newestPerName((0 until runs.length()).mapNotNull(runs::optJSONObject)) { it.optString("name") }
        return mapOf(
            "total" to items.size.toString(),
            "pending" to items.count { it.optString("status") != "completed" }.toString(),
            "failed" to
                items.filter {
                    it.optString(
                        "conclusion",
                    ) in FAILED_CONCLUSIONS
                }.joinToString(NAME_SEPARATOR) { it.optString("name") },
        )
    }

    private fun statusFields(body: String): Map<String, String> {
        val statuses = JSONObject(body).optJSONArray("statuses") ?: JSONArray()
        val items = newestPerName((0 until statuses.length()).mapNotNull(statuses::optJSONObject)) { it.optString("context") }
        return mapOf(
            "total" to items.size.toString(),
            "pending" to items.count { it.optString("state") == "pending" }.toString(),
            "failed" to
                items.filter {
                    it.optString(
                        "state",
                    ) in setOf("failure", "error")
                }.joinToString(NAME_SEPARATOR) { it.optString("context") },
        )
    }

    /**
     * One entry per [name], the newest. GitHub lists every status a commit was given and every check
     * run made for it, so one that was re-run appears twice: `pending` before `success`, or `failure`
     * before it. Counted as they come, a re-run either never finishes or never stops failing. The
     * newest is the one with the greatest `id`, which GitHub increases over time, and not simply the
     * first listed: the order of the list is not something GitHub promises.
     */
    private fun newestPerName(
        items: List<JSONObject>,
        name: (JSONObject) -> String,
    ): List<JSONObject> {
        val newest = HashMap<String, JSONObject>()
        for (item in items) {
            val key = name(item)
            val known = newest[key]
            if (known == null || item.optLong("id", 0L) > known.optLong("id", 0L)) newest[key] = item
        }
        // Listed order, so the names keep the order GitHub gave them.
        return items.filter { item -> newest[name(item)] === item }
    }

    private fun review(
        watch: AgentWatch,
        repo: String,
        number: String,
        prUrl: String?,
        memo: MutableMap<String, String>,
    ): CheckResult {
        val me = login(memo)
        val newest =
            fetch("/repos/$repo/pulls/$number/reviews?per_page=100", "reviews", memo, { body ->
                val reviews = JSONArray(body)
                val found =
                    (0 until reviews.length()).mapNotNull(reviews::optJSONObject).lastOrNull { review ->
                        review.optString("state") != "PENDING" &&
                            review.optJSONObject("user")?.optString("login") != me &&
                            millis(review.optString("submitted_at")) >= watch.createdAtMillis
                    }
                if (found == null) {
                    mapOf("found" to "false")
                } else {
                    mapOf(
                        "found" to "true",
                        "login" to found.optJSONObject("user")?.optString("login").orEmpty(),
                        "state" to found.optString("state"),
                        "url" to found.optString("html_url"),
                    )
                }
            })
        if (newest["found"] != "true") return CheckResult.Waiting("no new review yet", memo)
        val who = newest["login"].orEmpty().ifEmpty { "someone" }
        val what =
            when (newest["state"]) {
                "APPROVED" -> "approved"
                "CHANGES_REQUESTED" -> "requested changes on"
                "DISMISSED" -> "had a review dismissed on"
                else -> "reviewed"
            }
        return CheckResult.Fired("$who $what PR #$number in $repo", newest["state"].orEmpty().lowercase(), newest["url"] ?: prUrl, memo)
    }

    private fun comment(
        watch: AgentWatch,
        repo: String,
        number: String,
        prUrl: String?,
        memo: MutableMap<String, String>,
    ): CheckResult {
        val me = login(memo)
        val since = Instant.ofEpochSecond(watch.createdAtMillis / 1000).toString()
        val newComment = { body: String ->
            val comments = JSONArray(body)
            val found =
                (0 until comments.length()).mapNotNull(comments::optJSONObject).firstOrNull { comment ->
                    comment.optJSONObject(
                        "user",
                    )?.optString("login") != me && millis(comment.optString("created_at")) >= watch.createdAtMillis
                }
            if (found == null) {
                mapOf("found" to "false")
            } else {
                mapOf(
                    "found" to "true",
                    "login" to found.optJSONObject("user")?.optString("login").orEmpty(),
                    "url" to found.optString("html_url"),
                )
            }
        }
        val conversation = fetch("/repos/$repo/issues/$number/comments?since=$since&per_page=100", "comments", memo, newComment)
        val found =
            conversation.takeIf { it["found"] == "true" }
                ?: fetch("/repos/$repo/pulls/$number/comments?since=$since&per_page=100", "reviewComments", memo, newComment)
                    .takeIf { it["found"] == "true" }
                ?: return CheckResult.Waiting("no new comment yet", memo)
        val who = found["login"].orEmpty().ifEmpty { "someone" }
        return CheckResult.Fired("$who commented on PR #$number in $repo", "comment", found["url"] ?: prUrl, memo)
    }

    fun workflowRun(watch: AgentWatch): CheckResult =
        guarded(watch) { memo ->
            val repo = watch.target.getValue("repo")
            val runId = watch.target["run_id"]
            if (runId != null) {
                val run = fetch("/repos/$repo/actions/runs/$runId", "run", memo, { runFields(JSONObject(it)) })
                val name = run["name"].orEmpty()
                if (run["status"] == "completed") {
                    val conclusion = run["conclusion"].orEmpty().ifEmpty { "unknown" }
                    CheckResult.Fired("Workflow run \"$name\" in $repo finished: $conclusion", conclusion, run["url"], memo)
                } else {
                    CheckResult.Waiting("\"$name\" is ${run["status"]}", memo)
                }
            } else {
                runsOnBranch(watch, repo, memo)
            }
        }

    private fun runFields(run: JSONObject): Map<String, String> =
        mapOf(
            "name" to run.optString("name"),
            "status" to run.optString("status"),
            "conclusion" to (if (run.isNull("conclusion")) "" else run.optString("conclusion")),
            "url" to run.optString("html_url"),
        )

    /**
     * Every run of the branch (or of one commit, with `sha`) that started around or after the watch
     * was set up: a push usually starts several workflows, and the agent wants to hear once they have
     * all finished.
     */
    private fun runsOnBranch(
        watch: AgentWatch,
        repo: String,
        memo: MutableMap<String, String>,
    ): CheckResult {
        val branch = watch.target["branch"]
        val sha = watch.target["sha"]
        val workflow = watch.target["workflow"]
        val query = if (sha != null) "head_sha=$sha" else "branch=${urlEncode(branch.orEmpty())}"
        val runs =
            fetch("/repos/$repo/actions/runs?$query&per_page=30", "runs", memo, { body ->
                val array = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
                val matching =
                    (0 until array.length()).mapNotNull(array::optJSONObject).filter { run ->
                        (sha != null || millis(run.optString("created_at")) >= watch.createdAtMillis - RUN_LOOKBACK_MILLIS) &&
                            (
                                workflow == null || run.optString(
                                    "name",
                                ) == workflow || run.optString("path").substringAfterLast('/') == workflow
                            )
                    }
                mapOf(
                    "count" to matching.size.toString(),
                    "pending" to matching.count { it.optString("status") != "completed" }.toString(),
                    "results" to
                        matching.joinToString(NAME_SEPARATOR) {
                            "${it.optString(
                                "name",
                            )}: ${if (it.isNull("conclusion")) it.optString("status") else it.optString("conclusion")}"
                        },
                    "failed" to matching.any { !it.isNull("conclusion") && it.optString("conclusion") in FAILED_CONCLUSIONS }.toString(),
                    "url" to (matching.firstOrNull()?.optString("html_url") ?: ""),
                )
            })
        val where = sha?.let { "commit ${it.take(SHORT_SHA)}" } ?: "branch $branch"
        val count = runs.count("count")
        val pending = runs.count("pending")
        return when {
            count == 0 -> CheckResult.Waiting("no workflow run on $where yet", memo)
            pending > 0 -> CheckResult.Waiting("$pending of $count workflow runs on $where still running", memo)
            else ->
                CheckResult.Fired(
                    "Workflow runs on $where in $repo finished: ${runs.names("results").joinToString(", ")}",
                    if (runs["failed"] == "true") "failure" else "success",
                    runs["url"]?.takeIf(String::isNotEmpty),
                    memo,
                )
        }
    }

    fun notifications(watch: AgentWatch): CheckResult =
        guarded(watch) { memo ->
            if (token().isNullOrBlank()) {
                return@guarded CheckResult.Failed(
                    "GitHub notifications need GitHub connected in AndCode's settings",
                    permanent = true,
                    memo = memo,
                )
            }
            val repo = watch.target["repo"]
            val reply = request("/notifications?per_page=50", ifModifiedSince = memo["notifications.lastModified"])
            val retryAfter = reply.headers["x-poll-interval"]?.toLongOrNull()?.times(1000)
            reply.headers["last-modified"]?.let { memo["notifications.lastModified"] = it }
            if (reply.code == WatchChecker.HTTP_NOT_MODIFIED) {
                return@guarded CheckResult.Waiting("no new notifications", memo, retryAfter)
            }
            // A refused or rate-limited token is reported as such, not as an unreadable answer.
            requireOk(reply)
            val array = JSONArray(reply.body)
            val fresh =
                (0 until array.length()).mapNotNull(array::optJSONObject).filter { item ->
                    millis(item.optString("updated_at")) >= watch.createdAtMillis &&
                        (repo == null || item.optJSONObject("repository")?.optString("full_name").equals(repo, ignoreCase = true))
                }
            if (fresh.isEmpty()) return@guarded CheckResult.Waiting("no new notifications", memo, retryAfter)
            // Type, repository and reason only: the subject's title is someone else's words.
            val described =
                fresh.take(MAX_LISTED).joinToString("; ") { item ->
                    val type = item.optJSONObject("subject")?.optString("type").orEmpty()
                    val where = item.optJSONObject("repository")?.optString("full_name").orEmpty()
                    "$type in $where (${item.optString("reason")})"
                }
            val more = if (fresh.size > MAX_LISTED) " and ${fresh.size - MAX_LISTED} more" else ""
            CheckResult.Fired("${fresh.size} new GitHub notification(s): $described$more", "notification", NOTIFICATIONS_PAGE, memo)
        }

    /** The token owner's login, so their own reviews and comments (often the agent's) do not count. */
    private fun login(memo: MutableMap<String, String>): String? {
        memo["me"]?.let { return it.ifEmpty { null } }
        if (token().isNullOrBlank()) return null
        val login = runCatching { JSONObject(request("/user").also(::requireOk).body).optString("login") }.getOrNull()
        if (login != null) memo["me"] = login
        return login?.ifEmpty { null }
    }

    /**
     * GETs [path] and returns what [fields] makes of the body, stored in [memo] under `[key].` with
     * the ETag beside it; a 304 returns the stored fields instead. [fresh] skips the ETag, for a
     * request whose last answer no longer applies.
     */
    private fun fetch(
        path: String,
        key: String,
        memo: MutableMap<String, String>,
        fields: (String) -> Map<String, String>,
        fresh: Boolean = false,
    ): Map<String, String> {
        val prefix = "$key."
        val stored = memo.filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
        val etag = memo["etag:$key"].takeUnless { fresh || stored.isEmpty() }
        val reply = request(path, ifNoneMatch = etag)
        if (reply.code == WatchChecker.HTTP_NOT_MODIFIED && etag != null) return stored
        requireOk(reply)
        val parsed = fields(reply.body)
        memo.keys.removeAll { it.startsWith(prefix) }
        parsed.forEach { (name, value) -> memo[prefix + name] = value }
        reply.headers["etag"]?.let { memo["etag:$key"] = it } ?: memo.remove("etag:$key")
        return parsed
    }

    private fun request(
        path: String,
        ifNoneMatch: String? = null,
        ifModifiedSince: String? = null,
    ): HttpReply {
        val headers =
            mutableMapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to API_VERSION,
                "User-Agent" to WatchChecker.USER_AGENT,
            )
        token()?.takeIf(String::isNotBlank)?.let { headers["Authorization"] = "Bearer $it" }
        ifNoneMatch?.let { headers["If-None-Match"] = it }
        ifModifiedSince?.let { headers["If-Modified-Since"] = it }
        return http.get(API + path, headers)
    }

    private fun requireOk(reply: HttpReply) {
        if (reply.code in 200..299) return
        val now = clock()
        val retryAfter =
            reply.headers["retry-after"]?.toLongOrNull()?.times(1000)
                ?: reply.headers["x-ratelimit-reset"]?.toLongOrNull()?.let { it * 1000 - now }?.coerceAtLeast(0)
        val limited =
            reply.code == HTTP_TOO_MANY || reply.headers["x-ratelimit-remaining"] == "0" ||
                reply.headers.containsKey(
                    "retry-after",
                )
        throw Problem(
            when {
                reply.code == HTTP_UNAUTHORIZED ->
                    CheckResult.Failed("GitHub refused the token (HTTP 401); connect GitHub again in AndCode's settings", permanent = true)
                limited ->
                    CheckResult.Failed(
                        "GitHub rate limit reached (HTTP ${reply.code})",
                        permanent = false,
                        retryAfterMillis = retryAfter,
                    )
                reply.code == HTTP_FORBIDDEN ->
                    CheckResult.Failed("GitHub refused access (HTTP 403); the token may not reach this repository", permanent = true)
                reply.code == HTTP_NOT_FOUND ->
                    CheckResult.Failed("GitHub has no such repository or item, or the token cannot see it (HTTP 404)", permanent = true)
                reply.code >= HTTP_SERVER_ERROR -> CheckResult.Failed("GitHub answered HTTP ${reply.code}", permanent = false)
                else -> CheckResult.Failed("GitHub answered HTTP ${reply.code}", permanent = true)
            },
        )
    }

    /** Runs [check] on a copy of the memo; a GitHub refusal or an unreadable answer becomes a [CheckResult.Failed]. */
    private inline fun guarded(
        watch: AgentWatch,
        check: (MutableMap<String, String>) -> CheckResult,
    ): CheckResult {
        val memo = watch.memo.toMutableMap()
        return try {
            check(memo)
        } catch (problem: Problem) {
            problem.failure.copy(memo = memo)
        } catch (unreadable: JSONException) {
            CheckResult.Failed("GitHub sent an answer AndCode could not read", permanent = false, memo = memo)
        }
    }

    private class Problem(val failure: CheckResult.Failed) : IOException(failure.message)

    private fun Map<String, String>.count(key: String): Int = this[key]?.toIntOrNull() ?: 0

    private fun Map<String, String>.names(key: String): List<String> = this[key].orEmpty().split(NAME_SEPARATOR).filter(String::isNotEmpty)

    companion object {
        const val API = "https://api.github.com"

        /** Target key for a checks watch that only counts commits other than this one (the autopilot's failed commit). */
        const val AFTER_SHA = "after_sha"
        private const val API_VERSION = "2022-11-28"
        private const val NOTIFICATIONS_PAGE = "https://github.com/notifications"
        private const val SHORT_SHA = 7
        private const val NAME_SEPARATOR = "\n"
        private const val MAX_LISTED = 3
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_TOO_MANY = 429
        private const val HTTP_SERVER_ERROR = 500

        /** How long a PR may show no checks at all before the watch says so, rather than wait out its whole time. */
        const val NO_CHECKS_GRACE_MILLIS = 5 * 60_000L

        /** Runs that started this long before the watch still count: the agent usually pushes, then sets up the watch. */
        const val RUN_LOOKBACK_MILLIS = 10 * 60_000L

        private val FAILED_CONCLUSIONS = setOf("failure", "timed_out", "cancelled", "action_required", "startup_failure")

        fun millis(iso: String): Long = runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)

        private fun urlEncode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")
    }
}

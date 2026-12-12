package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import io.github.xerootg.gemstone.net.neverLeft
import io.github.xerootg.gemstone.sources.fetch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException

/**
 * A failed call to the server, by kind. The message names only the kind and the status, never an
 * address, a token or anything a task says, so it is safe to log.
 */
class VikunjaException(val kind: Kind, val status: Int = 0, val notSent: Boolean = false, val noNetwork: Boolean = false) : Exception("vikunja: $kind $status") {
    enum class Kind {
        /** The server turned the sign-in down (or its renewal): the owner has to sign in again. */
        SignedOut,

        /** No answer: offline, or the server is out of reach. */
        Offline,

        /** It has no such call: an older or newer version. */
        Missing,

        /** Its certificate is not one this phone trusts: nothing was sent, and sending again will not help. */
        Untrusted,

        /** Its lists were too long to tell whether a task is there: nothing can be concluded from them. */
        Unsure,

        /**
         * It said the change was taken, but its answer could not be read: the change may well
         * have been made, so it is checked for before it is sent again, never taken as refused.
         */
        Unconfirmed,

        /** Any other error, or an answer that is not Vikunja's. */
        Failed,
    }
}

/** What a sign-in or a renewal gives: the JWT, and the refresh token that renews it on servers that issue one. */
data class Issued(val jwt: String, val refresh: String?)

/**
 * Vikunja's API, version 1, the calls a to-do client needs, as its own web pages make them.
 * Neither client may carry a JWT to another host on a redirect (see sameServerOnly). Reads go
 * through [http], which may retry; sign-ins, renewals and changes through [once], which must
 * reach the network at most once per call (see ActionHttp), so a spent refresh token is never
 * sent again and a task is never added twice. Every call names its server, as the owner may
 * change it; [server] is the address without the API's path.
 */
class VikunjaApi(
    private val http: OkHttpClient,
    private val once: OkHttpClient,
    /** The phone's clock, which [tasksMadeSince]'s time is on. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The server's public facts, which say how to sign in. */
    suspend fun info(server: HttpUrl): VikunjaInfo = call(get(api(server, "info")), VikunjaInfo.serializer())

    /** Trades an OpenID Connect code for a sign-in, naming the same return address the code was asked with. */
    suspend fun openIdCallback(server: HttpUrl, provider: String, code: String, redirect: String): Issued {
        val body = buildJsonObject {
            put("code", code)
            put("redirect_url", redirect)
        }
        return issued(post(api(server, "auth", "openid", provider, "callback"), body))
    }

    /** Signs in with a user name and password, asking for the longer session; [totp] only when the account uses one. */
    suspend fun login(server: HttpUrl, user: String, password: String, totp: String): Issued {
        val body = buildJsonObject {
            put("username", user)
            put("password", password)
            put("long_token", true)
            if (totp.isNotBlank()) put("totp_passcode", totp.trim())
        }
        return issued(post(api(server, "login"), body))
    }

    /** Older servers: a JWT still valid traded for a fresh one. An answer with no JWT fails, so the one kept is not written over. */
    suspend fun renew(server: HttpUrl, jwt: String): Issued =
        issued(post(api(server, "user", "token"), JsonObject(emptyMap()), jwt)).copy(refresh = null)

    /** Newer servers: the refresh token traded for a fresh JWT and the next refresh token (each is used once). */
    suspend fun refresh(server: HttpUrl, refresh: String): Issued {
        val request = post(api(server, "user", "token", "refresh"), JsonObject(emptyMap())).newBuilder()
            .header("Cookie", "$REFRESH_COOKIE=$refresh").build()
        return issued(request)
    }

    /** Ends the session at the server. */
    suspend fun logout(server: HttpUrl, jwt: String) {
        send(post(api(server, "user", "logout"), JsonObject(emptyMap()), jwt), once) { check(it) }
    }

    internal suspend fun user(server: HttpUrl, jwt: String): VikunjaUser = call(get(api(server, "user"), jwt), VikunjaUser.serializer())

    /**
     * Every project, leaving out the server's own views (Favorites, saved filters), which hold no
     * tasks of their own. Once each, as a project added during the read can push one onto the next page too.
     */
    suspend fun projects(server: HttpUrl, jwt: String): List<VikunjaProject> =
        pages(server, jwt, listOf("projects"), emptyMap(), VikunjaProject.serializer()).filter { it.id > 0 }.distinctBy { it.id }

    /**
     * Every task not done across the owner's projects. Newer servers list them at "tasks", older
     * ones at "tasks/all"; servers older still ignore the filter, so done ones are dropped here too.
     * Pages are read one after another, so a task that joins the open set meanwhile can push the
     * last one of a page onto the next: each task is kept once.
     */
    internal suspend fun openTasks(server: HttpUrl, jwt: String): List<VikunjaTask> {
        val query = mapOf("filter" to "done = false", "sort_by" to "due_date", "order_by" to "asc")
        val tasks = try {
            pages(server, jwt, listOf("tasks"), query, VikunjaTask.serializer())
        } catch (e: VikunjaException) {
            if (e.kind != VikunjaException.Kind.Missing) throw e
            pages(server, jwt, listOf("tasks", "all"), query, VikunjaTask.serializer())
        }
        return tasks.filter { !it.done }.distinctBy { it.id }
    }

    /**
     * Every task made at [since] or after, done or not, in every project: read newest first, page
     * after page, until a page reaches back before [since] or the last page is read. One ticked
     * done elsewhere since was still made, so done ones are kept. When the pages run out first
     * (the bound on how many are read) it fails as [VikunjaException.Kind.Unsure]: part of the
     * tasks never stands in for all of them.
     *
     * [since] is on the phone's clock, the tasks' times on the server's: the two are told apart
     * by the time the server gives with its first answer, so a server whose clock is behind the
     * phone's never has a task it made passed over as too old. A server that gives no time is
     * taken to keep the phone's.
     */
    internal suspend fun tasksMadeSince(server: HttpUrl, jwt: String, since: Long): List<VikunjaTask> {
        val query = mapOf("sort_by" to "created", "order_by" to "desc")
        var cutoff: Long? = null
        val seen = { response: Response ->
            if (cutoff == null) cutoff = since + (response.headers.getDate("Date")?.time?.let { it - clock() } ?: 0L)
        }
        // A page whose oldest task was made before the cutoff holds the last of those wanted.
        val enough = { page: List<VikunjaTask> -> page.lastOrNull()?.createdMillis?.let { it < (cutoff ?: since) } == true }
        val tasks = try {
            pages(server, jwt, listOf("tasks"), query, VikunjaTask.serializer(), enough, VikunjaException.Kind.Unsure, seen)
        } catch (e: VikunjaException) {
            if (e.kind != VikunjaException.Kind.Missing) throw e
            cutoff = null
            pages(server, jwt, listOf("tasks", "all"), query, VikunjaTask.serializer(), enough, VikunjaException.Kind.Unsure, seen)
        }
        // A task that does not say when it was made may be one of them.
        val from = cutoff ?: since
        return tasks.filter { (it.createdMillis ?: Long.MAX_VALUE) >= from }.distinctBy { it.id }
    }

    /** One task whole, as the server keeps it. */
    suspend fun task(server: HttpUrl, jwt: String, id: Long): JsonObject = call(get(api(server, "tasks", id.toString()), jwt), JsonObject.serializer())

    /** Writes [task] whole over task [id]: the server sets every field it is sent, so it is sent every field it gave. */
    suspend fun update(server: HttpUrl, jwt: String, id: Long, task: JsonObject): JsonObject =
        call(post(api(server, "tasks", id.toString()), task, jwt), JsonObject.serializer(), once, VikunjaException.Kind.Unconfirmed)

    /** Adds a task to [project]: [body] holds its title, and its due date when it has one. */
    internal suspend fun create(server: HttpUrl, jwt: String, project: Long, body: JsonObject): VikunjaTask =
        call(put(api(server, "projects", project.toString(), "tasks"), body, jwt), VikunjaTask.serializer(), once, VikunjaException.Kind.Unconfirmed)

    // Pages of [PER_PAGE] until one comes back short, the server says it was the last, or a page
    // is [enough]; capped, so a server that never says stops being asked. Reaching the cap first
    // fails the read as [capped], so a part of the tasks never stands in for all of them.
    private suspend fun <T> pages(
        server: HttpUrl,
        jwt: String,
        path: List<String>,
        query: Map<String, String>,
        item: KSerializer<T>,
        enough: (List<T>) -> Boolean = { false },
        capped: VikunjaException.Kind = VikunjaException.Kind.Failed,
        seen: (Response) -> Unit = {},
    ): List<T> {
        val all = ArrayList<T>()
        for (page in 1..MOST_PAGES) {
            val url = api(server, *path.toTypedArray()).newBuilder().apply {
                query.forEach { (key, value) -> addQueryParameter(key, value) }
                addQueryParameter("page", page.toString())
                addQueryParameter("per_page", PER_PAGE.toString())
            }.build()
            val (items, last) = send(get(url, jwt)) { response ->
                check(response)
                seen(response)
                val text = response.body?.string().orEmpty()
                val items = parse(text, ListSerializer(item))
                // The server's count of pages is the one to follow; a short page ends it only when it gives none.
                val total = response.header("x-pagination-total-pages")?.toIntOrNull()
                items to (items.isEmpty() || if (total != null) page >= total else items.size < PER_PAGE)
            }
            all += items
            if (last || enough(items)) return all
        }
        throw VikunjaException(capped)
    }

    // Sign-ins and renewals, each sent once.
    private suspend fun issued(request: Request): Issued = send(request, once) { response ->
        check(response)
        val token = parse(response.body?.string().orEmpty(), VikunjaToken.serializer()).token
        if (token.isEmpty()) throw VikunjaException(VikunjaException.Kind.Failed, response.code)
        Issued(token, refreshCookie(response))
    }

    // An answer that says it worked but cannot be read fails as [unreadable]: for a change,
    // [VikunjaException.Kind.Unconfirmed], as what was sent may have been made.
    private suspend fun <T> call(
        request: Request,
        serializer: KSerializer<T>,
        client: OkHttpClient = http,
        unreadable: VikunjaException.Kind = VikunjaException.Kind.Failed,
    ): T = send(request, client) { response ->
        // For a change, a gateway that gave up waiting (or lost the server mid-answer) says
        // nothing of whether the server made it: checked for before it goes again.
        if (unreadable == VikunjaException.Kind.Unconfirmed && response.code in GATEWAY_GAVE_UP) {
            throw VikunjaException(VikunjaException.Kind.Unconfirmed, response.code)
        }
        check(response)
        parse(response.body?.string().orEmpty(), serializer, unreadable)
    }

    // A call, with no answer at all turned into the kind that says so, and whether it is certain
    // the request never left: held back with no network, or no connection made at all. A
    // certificate the phone will not take is its own kind, never the network's: the request was
    // not sent, and sending it again will not help until the owner deals with it.
    private suspend fun <T> send(request: Request, client: OkHttpClient = http, read: (Response) -> T): T = try {
        client.fetch(request, read)
    } catch (e: IOException) {
        val trouble = classify(e)
        if (trouble == SourceTrouble.Untrusted) throw VikunjaException(VikunjaException.Kind.Untrusted, notSent = true)
        throw VikunjaException(VikunjaException.Kind.Offline, notSent = neverLeft(e), noNetwork = trouble == SourceTrouble.Offline)
    }

    private fun check(response: Response) {
        val kind = when {
            response.isSuccessful -> return
            response.code == 401 -> VikunjaException.Kind.SignedOut
            response.code == 404 || response.code == 405 -> VikunjaException.Kind.Missing
            else -> VikunjaException.Kind.Failed
        }
        throw VikunjaException(kind, response.code)
    }

    private fun <T> parse(text: String, serializer: KSerializer<T>, unreadable: VikunjaException.Kind = VikunjaException.Kind.Failed): T = try {
        VikunjaJson.decodeFromString(serializer, text)
    } catch (e: SerializationException) {
        throw VikunjaException(unreadable)
    } catch (e: IllegalArgumentException) {
        throw VikunjaException(unreadable)
    }

    private fun api(server: HttpUrl, vararg path: String): HttpUrl =
        server.newBuilder().apply {
            addPathSegment("api")
            addPathSegment("v1")
            path.forEach(::addPathSegment)
        }.build()

    private fun get(url: HttpUrl, jwt: String? = null) = Request.Builder().url(url).bearer(jwt).build()

    private fun post(url: HttpUrl, body: JsonObject, jwt: String? = null) =
        Request.Builder().url(url).post(body.toString().toRequestBody(JSON)).bearer(jwt).build()

    private fun put(url: HttpUrl, body: JsonObject, jwt: String) =
        Request.Builder().url(url).put(body.toString().toRequestBody(JSON)).bearer(jwt).build()

    private fun Request.Builder.bearer(jwt: String?) = apply { if (jwt != null) header("Authorization", "Bearer $jwt") }

    companion object {
        // A gateway's answers that come whether or not the server behind it acted: bad gateway, gateway timeout.
        private val GATEWAY_GAVE_UP = setOf(502, 504)

        /** The cookie newer servers carry the refresh token in. */
        const val REFRESH_COOKIE = "vikunja_refresh_token"
        private const val PER_PAGE = 50
        private const val MOST_PAGES = 40
        private val JSON = "application/json".toMediaType()

        /** The refresh token a response sets, or null when it sets none (older servers) or clears it. */
        fun refreshCookie(response: Response): String? =
            Cookie.parseAll(response.request.url, response.headers).firstOrNull { it.name == REFRESH_COOKIE }?.value?.takeIf { it.isNotEmpty() }
    }
}

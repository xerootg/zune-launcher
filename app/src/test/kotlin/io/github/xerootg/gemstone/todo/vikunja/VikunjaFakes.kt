package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.automation.ActionHttp
import io.github.xerootg.gemstone.backup.InstallBox
import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.backup.MapFile
import io.github.xerootg.gemstone.net.Outboxes
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A JWT as Vikunja makes one, issued at [issued] and ending at [ends] (milliseconds); its signature is never checked here. */
fun jwt(issued: Long, ends: Long, id: String = "a"): String {
    val enc = Base64.getUrlEncoder().withoutPadding()
    val header = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
    val payload = enc.encodeToString("""{"type":1,"id":7,"iat":${issued / 1000},"exp":${ends / 1000},"jti":"$id"}""".toByteArray())
    return "$header.$payload.signature"
}

fun json(body: String, code: Int = 200): MockResponse = MockResponse().setResponseCode(code).setBody(body).setHeader("Content-Type", "application/json")

/** A Vikunja account on [server], with everything the source needs around it, against a clock the test moves. */
class VikunjaRig(val server: MockWebServer) {
    var now = 1_800_000_000_000L
    val values = MapFile()
    val box = InstallBox()
    val cache = MapBlobs()

    /** Where changes wait to be sent, as the app keeps them. */
    val waiting = MapBlobs()
    val outboxes = Outboxes(waiting, "vikunja", Held.serializer())
    val http: OkHttpClient = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val calls = ActionHttp(http)
    val api = VikunjaApi(calls.read, calls.send)
    val account = VikunjaAccount(values, box)
    val vikunja = Vikunja(account, api, cache, outboxes) { now }

    val address: String get() = server.url("/").toString()

    /** Signed in as if through a provider, with [session], as user [userId]. */
    fun signedIn(session: VikunjaSession, project: Long = 0, userId: Long = 7) {
        account.save(address, address, "sam", "authentik", session, userId)
        if (project != 0L) account.chooseProject(project)
    }

    /** A JWT fresh from the server: ten minutes long, issued now. */
    fun freshJwt(id: String = "a") = jwt(now, now + 10 * 60_000, id)
}

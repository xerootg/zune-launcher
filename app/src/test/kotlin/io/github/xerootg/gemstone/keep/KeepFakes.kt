package io.github.xerootg.gemstone.keep

import io.github.xerootg.gemstone.net.Gate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.internal.tls.OkHostnameVerifier
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.URLDecoder
import java.util.Collections

/** A note, checklist or line as the notes sync sends one. */
fun node(
    id: String,
    type: String,
    parent: String = KeepTree.ROOT,
    sort: Long = 0,
    title: String? = null,
    text: String? = null,
    checked: Boolean? = null,
    pinned: Boolean = false,
    archived: Boolean = false,
    trashed: String? = null,
    superItem: String? = null,
    version: String = "1",
): String = buildString {
    append("""{"id":"$id","kind":"notes#node","type":"$type","parentId":"$parent","serverId":"srv-$id","sortValue":"$sort","baseVersion":"$version"""")
    title?.let { append(""","title":"$it"""") }
    text?.let { append(""","text":"$it"""") }
    checked?.let { append(""","checked":$it""") }
    append(""","isPinned":$pinned,"isArchived":$archived""")
    superItem?.let { append(""","superListItemId":"$it"""") }
    append(""","timestamps":{"kind":"notes#timestamps","created":"2024-01-01T00:00:00.000Z","updated":"2024-01-02T00:00:00.000Z"""")
    append(""","trashed":"${trashed ?: "1970-01-01T00:00:00.000Z"}"}""")
    append(""","nodeSettings":{"newListItemPlacement":"BOTTOM","graveyardState":"COLLAPSED","checkedListItemsPolicy":"GRAVEYARD"}""")
    append(""","annotationsGroup":{"kind":"notes#annotationsGroup"}}""")
}

fun changes(version: String, vararg nodes: String, truncated: Boolean = false) =
    """{"kind":"notes#downSync","toVersion":"$version","truncated":$truncated,"nodes":[${nodes.joinToString(",")}]}"""

/**
 * Google's sign-in service and the notes sync on one local server over HTTPS, as far as these
 * tests need them. Every request is kept in [seen]; the answers are set by each test. [http]
 * and [auth] are clients that trust its certificate.
 */
class FakeGoogle {
    val server = MockWebServer()
    private val certificate = HeldCertificate.Builder()
        .addSubjectAlternativeName("localhost")
        .addSubjectAlternativeName(InetAddress.getByName("localhost").canonicalHostName)
        .build()
    private val trusting = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    val http: OkHttpClient = OkHttpClient.Builder().sslSocketFactory(trusting.sslSocketFactory(), trusting.trustManager).build()
    val auth = NoAlpnHttps(trusting.sslSocketFactory(), OkHostnameVerifier)
    val seen: MutableList<Seen> = Collections.synchronizedList(ArrayList())

    /** The sign-in service's answer to a token exchange, and to an access-token request. */
    @Volatile var exchange = "Token=aas_et/master-1\nEmail=owner@example.com\nfirstName=Owner\n"
    @Volatile var access = "Auth=ya29.access-1\nExpiry=9999999999\nissueAdvice=auto\n"

    /** The sign-in service's status code, whatever its answer. */
    @Volatile var authStatus = 200

    /** The notes sync's answers, by the version asked from (null for the first read). */
    val reads = Collections.synchronizedMap(HashMap<String?, String>())

    /** What a write gets back, given the node it sent; null answers with an error. */
    @Volatile var write: ((JsonObject) -> String?)? = null

    /** Answer the notes sync with this status instead, while set. */
    @Volatile var status: Int? = null

    /** Called as each read of the notes is answered, before the answer goes. */
    @Volatile var onRead: (() -> Unit)? = null

    /** A connection to the sign-in service through [gate], as the app makes one. */
    fun auth(gate: Gate) = NoAlpnHttps(trusting.sslSocketFactory(), OkHostnameVerifier, gate = gate)

    init {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        // HTTP/1.1, as the tests were written against: no HTTP/2 connection shared between calls.
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                seen += Seen(request.path, body, request.getHeader("Authorization"))
                return when (request.path) {
                    "/auth" -> MockResponse().setResponseCode(authStatus).setBody(if (form(body)["service"] == "ac2dm") exchange else access)
                    "/notes/v1/changes" -> notes(request, body)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private fun notes(request: RecordedRequest, body: String): MockResponse {
        if (request.getHeader("Authorization") != "OAuth ya29.access-1") return MockResponse().setResponseCode(401)
        status?.let { return MockResponse().setResponseCode(it) }
        val sent = Json.parseToJsonElement(body).jsonObject
        val nodes = sent["nodes"] as JsonArray
        if (nodes.isNotEmpty()) {
            val answer = write?.invoke(nodes.first().jsonObject) ?: return MockResponse().setResponseCode(500)
            return MockResponse().setBody(answer)
        }
        val from = (sent["targetVersion"] as? JsonPrimitive)?.content
        onRead?.invoke()
        return reads[from]?.let { MockResponse().setBody(it) } ?: MockResponse().setResponseCode(500)
    }

    /** The bodies of the requests made to [path], in order. */
    fun bodies(path: String): List<String> = synchronized(seen) { seen.filter { it.path == path }.map { it.body } }

    fun url(path: String): String = server.url(path).toString()

    fun close() = server.shutdown()

    companion object {
        fun form(body: String): Map<String, String> = body.split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
    }
}

/** A request as the fake server saw it, its body kept as text. */
class Seen(val path: String?, val body: String, val authorization: String?)

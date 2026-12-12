/*
 * The notes sync call follows gkeepapi (https://github.com/kiwiz/gkeepapi), Copyright 2017 Kai
 * Zhong, under the MIT licence. See third_party/gkeepapi/LICENSE.
 */
package io.github.xerootg.gemstone.keep

import io.github.xerootg.gemstone.automation.ActionHttp
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import io.github.xerootg.gemstone.net.neverLeft
import io.github.xerootg.gemstone.sources.fetch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import kotlin.random.Random

/**
 * The notes app's sync call: one request that sends any changed nodes up and brings back every
 * node changed since the version named, with the version reached. [address] is the service's,
 * another one only in tests; [clock] and [random] make the session's id. A call that sends a
 * change goes on the action client, which reaches the network once per call, so a tick is never
 * sent twice behind the caller's back.
 */
class KeepApi(
    http: OkHttpClient,
    private val address: String = ADDRESS,
    private val clock: () -> Long = System::currentTimeMillis,
    random: Random = Random.Default,
) {
    /** What one call brought back. [nodes] are the owner's notes: never logged. */
    class Changes(
        val nodes: List<JsonObject>,
        val toVersion: String?,
        val truncated: Boolean,
        val forceFullResync: Boolean,
        val upgradeRecommended: Boolean,
    ) {
        override fun toString() = "Changes(${nodes.size})"
    }

    /**
     * Why a call brought nothing back. For [Kind.Unreachable], [trouble] says whether the phone's
     * network or the service was at fault, and [notSent] whether the request certainly never left
     * the phone, so a change in it can wait and go later.
     */
    class Failure(val kind: Kind, val trouble: SourceTrouble = SourceTrouble.Failed, val notSent: Boolean = false) : Exception(kind.name) {
        enum class Kind {
            /** No answer, or the connection broke: a change sent may or may not have arrived, unless [notSent]. */
            Unreachable,

            /** The service's certificate is not one the phone trusts: nothing was sent, and sending again will not help. */
            Untrusted,

            /** The access token was turned down. */
            Unauthorized,

            /** Any other error from the service. */
            Refused,

            /** An answer this code does not understand. */
            Changed,
        }
    }

    private val clients = ActionHttp(http)

    // One for the life of the app, as the notes app keeps one per session.
    private val sessionId = "s--${clock()}--${random.nextLong(1_000_000_000L, 10_000_000_000L)}"

    /** Sends [nodes] (none to only read) with the access token [token], from [targetVersion] (null for everything). */
    suspend fun changes(token: String, targetVersion: String?, nodes: List<JsonObject> = emptyList()): Changes {
        val request = Request.Builder().url(address + "changes")
            .header("Authorization", "OAuth $token")
            .header("User-Agent", USER_AGENT)
            .post(body(targetVersion, nodes).toString().toRequestBody(JSON_TYPE))
            .build()
        val (code, text) = try {
            (if (nodes.isEmpty()) clients.read else clients.send).fetch(request) { it.code to it.body?.string().orEmpty() }
        } catch (e: IOException) {
            val trouble = classify(e)
            // A certificate turned down is its own trouble, never the network's: nothing waits for it.
            if (trouble == SourceTrouble.Untrusted) throw Failure(Failure.Kind.Untrusted, trouble, notSent = true)
            throw Failure(Failure.Kind.Unreachable, trouble, neverLeft(e))
        }
        val answer = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        }
        val error = (answer?.get("error") as? JsonObject)?.get("code")?.let { (it as? JsonPrimitive)?.intOrNull }
        when {
            code == 401 || error == 401 -> throw Failure(Failure.Kind.Unauthorized)
            code !in 200..299 || error != null -> throw Failure(Failure.Kind.Refused)
            answer == null -> throw Failure(Failure.Kind.Changed)
        }
        val changes = Changes(
            nodes = (answer!!["nodes"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>(),
            toVersion = answer.text("toVersion"),
            truncated = answer.flag("truncated"),
            forceFullResync = answer.flag("forceFullResync"),
            upgradeRecommended = answer.flag("upgradeRecommended"),
        )
        // An ordinary answer must say where it got to and whether more is waiting; only an answer
        // asking for a full read or an update may leave those out. Anything else is not understood.
        val control = changes.forceFullResync || changes.upgradeRecommended
        if (!control && (changes.toVersion == null || (answer["truncated"] as? JsonPrimitive)?.booleanOrNull == null)) {
            throw Failure(Failure.Kind.Changed)
        }
        return changes
    }

    /** The request's body: the nodes, the time, who is asking and what it can show. */
    internal fun body(targetVersion: String?, nodes: List<JsonObject>): JsonObject {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["nodes"] = JsonArray(nodes)
        fields["clientTimestamp"] = JsonPrimitive(KeepTree.stamp(Instant.ofEpochMilli(clock())))
        fields["requestHeader"] = JsonObject(
            mapOf(
                "clientSessionId" to JsonPrimitive(sessionId),
                "clientPlatform" to JsonPrimitive("ANDROID"),
                "clientVersion" to JsonObject(listOf("major", "minor", "build", "revision").associateWith { JsonPrimitive("9") }),
                // What the client can show: the service sends notes in the shape these name.
                "capabilities" to JsonArray(CAPABILITIES.map { JsonObject(mapOf("type" to JsonPrimitive(it))) }),
            ),
        )
        if (targetVersion != null) fields["targetVersion"] = JsonPrimitive(targetVersion)
        return JsonObject(fields)
    }

    companion object {
        const val ADDRESS = "https://www.googleapis.com/notes/v1/"

        /** The scopes an access token needs, and the app it is made for. */
        const val SCOPES = "oauth2:https://www.googleapis.com/auth/memento https://www.googleapis.com/auth/reminders"
        const val APP = "com.google.android.keep"

        private const val USER_AGENT = "gemstone"
        private val CAPABILITIES = listOf("NC", "PI", "LB", "AN", "SH", "DR", "TR", "IN", "SNB", "MI", "CO")
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
    }
}

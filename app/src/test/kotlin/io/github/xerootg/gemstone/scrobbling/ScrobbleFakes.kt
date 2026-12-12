package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.sources.SecretBox
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit

class MapValues : KeyValues {
    val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

/** Stands in for the key store: reversible, and visibly not the plain text. */
class FakeBox : SecretBox {
    override fun seal(plain: String) = "sealed:" + plain.reversed()
    override fun open(sealed: String) = sealed.removePrefix("sealed:").takeIf { it != sealed }?.reversed()
}

val testClient = ClientInfo("gemstone", "1.2")

/** Short timeouts, so a server that never answers ends a test quickly. */
val testHttp: OkHttpClient = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).callTimeout(3, TimeUnit.SECONDS).build()

/** Settings signed in to [server] with the token "tok", as saving a checked token leaves them. */
fun signedInSettings(server: MockWebServer, choices: MapValues = MapValues()): ScrobbleSettings =
    ScrobbleSettings(choices, MapValues(), FakeBox()).apply { save(server.url("/").toString(), "owner", "tok") }

fun sender(settings: ScrobbleSettings, queue: ListenQueue) = ListenSender(settings, queue) { ListenBrainzClient(testHttp, it, testClient) }

fun song(source: String = "local", kind: Reported = Reported.Music, durationMs: Long = 200_000, track: String = "song") =
    PlayedItem(source, kind, track, "artist", "album", durationMs)

fun listen(n: Int) = Listen("song $n", "artist", listenedAt = 1_700_000_000L + n)

/** The account a test's listens wait for. */
val listener = ScrobbleAccount("https://listens.example/", "owner")

/** A queue of listens waiting for [account], kept in [blobs]. */
fun listenQueue(blobs: Blobs, cap: Int = ListenQueue.CAP, account: () -> ScrobbleAccount? = { listener }) = ListenQueue(blobs, account, cap)

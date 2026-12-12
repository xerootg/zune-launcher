package io.github.xerootg.gemstone.sources.feeds

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.net.classify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** A feed that could not be read; the message names the kind of trouble and the HTTP status only, never an address. */
internal class FeedException(trouble: SourceTrouble, val notAFeed: Boolean = false, status: Int? = null) :
    ServerException(trouble, aboutServer = false, "feed could not be read: $trouble ${status ?: ""}")

/**
 * How a fetch ended: a feed read afresh from [Read.address] (the address asked for, or the feed a
 * web page there named), or the server saying it has not changed since [Subscription.etag].
 */
internal sealed interface Fetched {
    class Read(val feed: Feed, val etag: String?, val modified: String?, val address: HttpUrl) : Fetched
    data object Unchanged : Fetched
}

/**
 * Fetches feeds over the shared client, with limits of its own: a feed may be large, so the
 * whole fetch may take longer than an API call, but never more than [MOST_SECONDS], and no more
 * than [MOST_BYTES] is read before giving up. Asks with the last answer's validators, so an
 * unchanged feed costs one short reply. An address that turns out to be a web page that names
 * its feed (as podcast sites' pages do) is followed to that feed, once.
 */
internal class FeedFetcher(http: OkHttpClient, private val parser: FeedParser) {
    private val http = http.newBuilder().callTimeout(MOST_SECONDS, TimeUnit.SECONDS).build()

    suspend fun fetch(url: String, etag: String? = null, modified: String? = null): Fetched {
        val address = url.toHttpUrlOrNull() ?: throw FeedException(SourceTrouble.Failed, notAFeed = true)
        return fetch(address, etag, modified, followPage = true)
    }

    private suspend fun fetch(address: HttpUrl, etag: String?, modified: String?, followPage: Boolean): Fetched {
        val request = Request.Builder().url(address)
            .header("Accept", "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.9, */*;q=0.5")
            .apply {
                etag?.let { header("If-None-Match", it) }
                modified?.let { header("If-Modified-Since", it) }
            }
            .build()
        val reply = try {
            http.fetch(request) { response ->
                if (response.code == 304) return@fetch null
                if (!response.isSuccessful) {
                    throw FeedException(SourceTrouble.Failed, notAFeed = response.code == 404 || response.code == 410, status = response.code)
                }
                val body = response.body ?: throw FeedException(SourceTrouble.Failed)
                Triple(bounded(body), response.header("ETag"), response.header("Last-Modified")) to response.request.url
            }
        } catch (e: FeedException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FeedException(classify(e))
        } ?: return Fetched.Unchanged
        val (read, landed) = reply
        val (bytes, newEtag, newModified) = read
        return try {
            // Reading a large feed takes a while: never on the caller's thread, which may be the screen's.
            val feed = withContext(Dispatchers.Default) { parser.parse(bytes) }
            Fetched.Read(withPictures(feed, landed), newEtag, newModified, address)
        } catch (e: NotAFeed) {
            val page = if (followPage) feedLinkIn(bytes, landed) else null
            page?.let { fetch(it, null, null, followPage = false) } ?: throw FeedException(SourceTrouble.Failed, notAFeed = true)
        }
    }

    // Reads up to the limit, and refuses anything longer rather than parse half a feed.
    private fun bounded(body: ResponseBody): ByteArray {
        val declared = body.contentLength()
        if (declared > MOST_BYTES) throw FeedException(SourceTrouble.Failed)
        val out = ByteArrayOutputStream(if (declared in 1..MOST_BYTES) declared.toInt() else 64 * 1024)
        val buffer = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > MOST_BYTES) throw FeedException(SourceTrouble.Failed)
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    companion object {
        /** The longest a feed may take to arrive. */
        const val MOST_SECONDS = 60L

        /** The most of a feed read: far above the largest real feeds, far below what would hurt the phone. */
        const val MOST_BYTES = 16L * 1024 * 1024

        private val ALTERNATE = Regex("""<link\b[^<>]*>""", RegexOption.IGNORE_CASE)
        private val FEED_TYPE = Regex("""type\s*=\s*["']application/(rss|atom)\+xml["']""", RegexOption.IGNORE_CASE)
        private val HREF = Regex("""href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        /**
         * The feed with its pictures' addresses resolved against the address it was read from,
         * as feeds sometimes give them relative to it; one that is not a web address is dropped.
         */
        fun withPictures(feed: Feed, base: HttpUrl): Feed {
            // An address resolves only to http or https; anything else (data:, a file) comes back null.
            fun picture(address: String?) = address?.let { base.resolve(it.trim()) }?.toString()
            return feed.copy(image = picture(feed.image), episodes = feed.episodes.map { if (it.image == null) it else it.copy(image = picture(it.image)) })
        }

        /** The feed a web page names in its head, as an address resolved against the page's; null when it names none. */
        fun feedLinkIn(bytes: ByteArray, page: HttpUrl): HttpUrl? {
            val text = String(bytes, 0, minOf(bytes.size, 256 * 1024), Charsets.UTF_8)
            val link = ALTERNATE.findAll(text).map { it.value }.firstOrNull { "alternate" in it.lowercase() && FEED_TYPE.containsMatchIn(it) } ?: return null
            val href = HREF.find(link)?.groupValues?.get(1)?.replace("&amp;", "&") ?: return null
            return page.resolve(href)?.takeIf { it != page }
        }
    }
}

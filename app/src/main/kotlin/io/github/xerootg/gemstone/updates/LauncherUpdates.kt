package io.github.xerootg.gemstone.updates

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import io.github.xerootg.gemstone.net.reachWords
import io.github.xerootg.gemstone.net.troubleWords
import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.fetch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Whether a newer release of the launcher is out, from GitHub's public releases API over https,
 * without any sign-in. It is asked when the updates page opens ([check]) and otherwise at most
 * once a day, only on an unmetered network, when the launcher comes to the front ([checkIfDue]).
 * The launcher never downloads or installs itself: a newer release is only named, for Obtainium
 * or the release page to take over.
 *
 * The newest release's tag and when it was last asked are kept in [values] (nothing secret), so
 * what was found shows again after a restart without asking. The time is kept as the ask starts,
 * so a daily check that fails counts as that day's check and is not tried again until the next;
 * one never sent, the phone not reaching the internet, is still due.
 * [runningName] is the running copy's version name, for the page to show.
 */
class LauncherUpdates(
    private val http: OkHttpClient,
    private val values: KeyValues,
    private val versionCode: Long,
    val runningName: String,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val address: String = LauncherRepo.LATEST,
) {
    private val _state = MutableStateFlow(kept())
    val state: StateFlow<ReleaseState> = _state

    // Both guarded by this object: whether an ask is out, so two never run at once, and whether
    // the owner is waiting on it, so its outcome is shown even if it was started unasked.
    private var asking = false
    private var shownWanted = false

    /** Asks now, whatever the network, as the owner opened the page; a failure is shown. */
    fun check() = ask(shown = true)

    /** Asks if a day has passed since the last ask and the network is [unmetered]; a failure is not shown. */
    fun checkIfDue(unmetered: Boolean) {
        if (backgroundCheckDue(values.get(CHECKED_AT)?.toLongOrNull(), clock(), unmetered)) ask(shown = false)
    }

    private fun ask(shown: Boolean) {
        val before = synchronized(this) {
            if (shown) shownWanted = true
            val before = _state.value
            if (shown) _state.value = ReleaseState.Checking
            // The owner asking while an unasked check is out waits on that one's answer.
            if (asking) return
            asking = true
            before
        }
        val checkedBefore = values.get(CHECKED_AT)
        values.put(CHECKED_AT, clock().toString())
        scope.launch {
            try {
                val found = latest()
                if (found == OFFLINE) values.put(CHECKED_AT, checkedBefore)
                found.release?.let { values.put(TAG, it.tag) }
                // A check nobody is waiting on leaves what was shown before when it fails.
                synchronized(this@LauncherUpdates) {
                    _state.value = if (shownWanted || found !is ReleaseState.Failed) found else before
                }
            } finally {
                synchronized(this@LauncherUpdates) {
                    asking = false
                    shownWanted = false
                    // Nothing may leave the page checking for ever.
                    if (_state.value == ReleaseState.Checking) _state.value = ReleaseState.Failed("the check stopped before github answered")
                }
            }
        }
    }

    private suspend fun latest(): ReleaseState = try {
        val request = Request.Builder().url(address)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        http.fetch(request) { reply ->
            when {
                reply.isSuccessful -> releaseState(parseRelease(reply.peekBody(ANSWER_LIMIT).string()), versionCode)
                reply.code == 404 -> ReleaseState.Failed("github has no release to compare with yet")
                reply.code == 403 || reply.code == 429 -> ReleaseState.Failed("github is turning checks away for now; try again later")
                else -> ReleaseState.Failed("github answered with an error")
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        // Named as every network failure is: a certificate the phone will not take says so.
        when (val trouble = classify(e)) {
            SourceTrouble.Offline -> OFFLINE
            SourceTrouble.Untrusted -> ReleaseState.Failed(troubleWords(trouble, "github"))
            else -> ReleaseState.Failed(reachWords(SourceTrouble.Unreachable, "github"))
        }
    } catch (e: Exception) {
        // Anything else stays a line on the page rather than ending the launcher.
        ReleaseState.Failed("github's answer could not be read")
    }

    // What was found last time, as it stands against the running copy.
    private fun kept(): ReleaseState {
        val tag = values.get(TAG) ?: return ReleaseState.NotChecked
        return parseRelease("""{"tag_name":"${tag.replace("\"", "")}"}""")?.let { releaseState(it, versionCode) } ?: ReleaseState.NotChecked
    }

    private companion object {
        val OFFLINE = ReleaseState.Failed("offline: github is asked once the phone reaches the internet")
        const val CHECKED_AT = "release_checked_at"
        const val TAG = "release_tag"

        /** Far more than GitHub's answer for one release; anything longer is cut, and then not read. */
        const val ANSWER_LIMIT = 1L shl 20
    }
}

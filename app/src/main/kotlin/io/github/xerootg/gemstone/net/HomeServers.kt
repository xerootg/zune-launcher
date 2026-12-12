package io.github.xerootg.gemstone.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The owner's own servers, in one place: every part of the app that signs in to one ([add])
 * says where its servers are, and both the name lookups that find them at home ([hosts]) and
 * the hold that keeps the local network up for them ([any]) read this one list, so a part that
 * signs in later is never missed by one of them.
 */
class HomeServers {
    private class Part(val now: () -> Collection<String?>, val changes: Flow<*>)

    private val parts = MutableStateFlow<List<Part>>(emptyList())

    /** Adds a part whose servers' addresses are [addresses] of [state], as it is now and whenever it changes. */
    fun <T> add(state: StateFlow<T>, addresses: (T) -> Collection<String?>) {
        parts.update { it + Part({ addresses(state.value) }, state) }
    }

    /** The hosts of every server added, as they are now, lowercased. */
    fun hosts(): Set<String> = parts.value.flatMap { it.now() }.mapNotNullTo(HashSet()) { it?.toHttpUrlOrNull()?.host?.lowercase() }

    /** Whether any server is set up, told again whenever a part changes or joins. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val any: Flow<Boolean> = parts
        .flatMapLatest { list -> if (list.isEmpty()) flowOf(Unit) else combine(list.map { it.changes }) { } }
        .map { hosts().isNotEmpty() }
        .distinctUntilChanged()
}

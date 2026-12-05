package com.necroware.terminusplayer.data.repository.enrichment

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Emits targeted artwork URI keys whenever background enrichment updates or replaces
 * a song's cover art so Coil memory/disk caches and active SongArt views evict only
 * affected images rather than clearing the entire cache.
 */
object ArtworkInvalidationBus {
    private val _invalidatedKeys = MutableSharedFlow<Set<String>>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val invalidatedKeys: SharedFlow<Set<String>> = _invalidatedKeys.asSharedFlow()

    fun invalidate(uris: Collection<String?>) {
        val normalized = uris.asSequence()
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .flatMap { expandArtworkKeys(it).asSequence() }
            .toSet()
        if (normalized.isNotEmpty()) {
            _invalidatedKeys.tryEmit(normalized)
        }
    }

    internal fun expandArtworkKeys(uri: String): Set<String> {
        val keys = linkedSetOf(uri)
        if (uri.startsWith("terminus://")) {
            val id = uri.removePrefix("terminus://")
            keys += "https://terminus.invalid/rest/getCoverArt?id=$id&v=1.16.1&c=Terminus"
        }
        return keys
    }
}

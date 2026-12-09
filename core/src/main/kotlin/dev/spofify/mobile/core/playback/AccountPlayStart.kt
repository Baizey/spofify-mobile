package dev.spofify.mobile.core.playback

import kotlinx.serialization.json.*

/** An explicit selection, not the first playable member of a collection. */
internal data class PlayStartSelection(val track: PlaybackTrackReference, val context: PlaybackContext?) {
    val localEligible: Boolean get() = track.targetId == null && track.occurrenceId == null &&
        if (context == null) track.entryId == null else context.kind == "playlist" && !track.entryId.isNullOrEmpty()

    fun matches(row: PlaybackTrack) = track.id == row.id && track.entryId == row.entryId &&
        track.targetId == row.targetId && track.occurrenceId == row.occurrenceId &&
        context?.id == row.playbackContext?.id && context?.kind == row.playbackContext?.kind

    fun sameSelection(other: PlayStartSelection) = track == other.track &&
        context?.id == other.context?.id && context?.kind == other.context?.kind
}

internal fun AccountCommand.playStartSelection(): PlayStartSelection? {
    if (action.kind != "play" || action["shuffle"] == JsonPrimitive(true)) return null
    val selection = action["selection"] as? JsonObject ?: return null
    if (selection["kind"] != JsonPrimitive("track")) return null
    val track = selection["track"]?.let { playbackJson.decodeFromJsonElement<PlaybackTrackReference>(it) } ?: return null
    val context = selection["context"]?.takeUnless { it == JsonNull }?.let { playbackJson.decodeFromJsonElement<PlaybackContext>(it) }
    return PlayStartSelection(track, context)
}

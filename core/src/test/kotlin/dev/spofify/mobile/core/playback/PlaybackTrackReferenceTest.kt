package dev.spofify.mobile.core.playback

import org.junit.Assert.*
import org.junit.Test

class PlaybackTrackReferenceTest {
    private val row = PlaybackTrack(
        "song", "Song", emptyList(), "Album", "album", 60.0, 0, 0, "",
        entryId = "entry", targetId = "list", occurrenceId = "occurrence",
    )

    @Test fun omittedOccurrenceFieldsDoNotRestrictRecordingMatch() {
        assertTrue(PlaybackTrackReference("song").matches(row))
        assertTrue(PlaybackTrackReference("song").matches(row.copy(entryId = null, targetId = null, occurrenceId = null)))
        assertFalse(PlaybackTrackReference("other").matches(row))
    }

    @Test fun everySpecifiedFieldMustMatchIncludingMissingAndRepeatedOccurrences() {
        val reference = PlaybackTrackReference("song", "entry", "list", "occurrence")
        assertTrue(reference.matches(row))
        assertFalse(reference.matches(row.copy(entryId = "other")))
        assertFalse(reference.matches(row.copy(entryId = null)))
        assertFalse(reference.matches(row.copy(targetId = "other")))
        assertFalse(reference.matches(row.copy(targetId = null)))
        assertFalse(reference.matches(row.copy(occurrenceId = "other")))
        assertFalse(reference.matches(row.copy(occurrenceId = null)))
        assertFalse(reference.matches(row.copy(id = "other")))
        assertTrue(reference.copy(entryId = null).matches(row.copy(entryId = "other")))
    }
}

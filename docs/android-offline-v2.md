# Android Offline Mode v2 implementation

See the shared [Offline Mode v2 specification](offline-mode-v2.md).

## Account data

Connection admission and top-level `sync` supply the complete account playlist list and the newest 40 server play occurrences. History identity is `(event ID, origin)`, not track ID. Unmatched local plays remain separately durable and are merged into the view. There is no REST refresh path.

A watched playlist uses `syncPlaylist`. Continuations use the current token and accepted row count; Go can restart at offset zero with a new token. Android validates the binding, offset, summary, count, ordering and occurrence identities. A scoped `missing` for the active transfer has the local effect of confirmed deletion without disconnecting. A partial, invalid, disconnected, or superseded transfer cannot advance freshness. When a remove delta does not describe exact resulting positions, Android keeps the accepted rows while performing a scoped repair.

Completing the wire transfer is not the same as obtaining a ready rules evaluation. A complete ready result replaces rows and advances freshness. An evaluation that isn't ready updates the status and invalidates detail freshness without replacing previously accepted rows or changing the last successful refresh time. If there are no saved rows, a complete, validated stored projection may be shown as stale; a playlist with no materialization is not an empty playlist. Neither case authorizes shared selection, copy, or new downloads. Verified local downloads remain the authority for isolated playback.

Playlist artwork follows the account summary’s `artworkRevision`, independently of row revisions, transfer tokens, rules and downloads. Zero needs no read. The playlist list and detail header fetch the cover and banner on demand via authenticated `GET /api/me/playlists/{id}/artwork/{artworkRevision}/{cover|banner}`. Android saves each PNG or 204 absence separately by origin, account, playlist and artwork revision. A different artwork revision retires both slots. Offline mode uses disk only, including when a pin supplies older rows.

## Downloads

Android preserves the previous playlist download until directory sync succeeds and the replacing job is still authorized. A failed or retired replacement cannot become playable through a later read. The worker reuses verified tracks on disk, including those from incomplete downloads.

An interrupted save gets up to two immediate retries after 2 and 4 seconds. If it still fails transiently, the same pin gets one new attempt after 30 seconds, then at doubling intervals capped at 15 minutes. No network change or user action is required. A fresh eligible connection may wake local backoff but never shortens `Retry-After`. A positive server cooldown goes directly to the pin's schedule; exhausted read backpressure does not start another immediate burst. Permanent rejections, invalid cooldowns and insufficient storage stop only the affected pin.

The account's durable choices include retry deadlines. Unpinning clears the associated work. Manual offline, account retirement and loss of the exact online grant stop network access. Explicit saves can use metered data; refreshing a playable copy waits for unmetered access. Android schedules unfinished work using a network-constrained job, releasing background execution during backoff. Actual background start times depend on Android scheduling. A job has a bounded startup wait and execution lease; neither limits healthy foreground transfer duration.

Cached account details remain browsable while the committed index is loading or unavailable. A wanted pin uses committed membership when present, even if a blob is later lost. In that case the missing row is unplayable and the playlist is no longer marked Saved. If the readable index has no commit, verified individual downloads in cached rows remain playable without counting as a saved playlist. Opting out immediately returns selection to the unpinned cache. Unlike Desktop's archived Saved pins, Mobile does not expose a retained pin in Personal after a complete account snapshot omits it or a scoped deletion is confirmed. Hiding an out-of-scope pin does not itself delete its blobs.

## Track content

Playback opens verified local audio first, including the automatic cache. A miss streams immediately. Once audio is playing, automatic caching uses the audio-only media descriptor, subject to cache and metered-network settings. It yields to buffering, not normal read-ahead. Metadata never gates the stream or this download.

New audio admissions for playlists and individual downloads first request the offline bundle. Its unchanged media descriptor still controls versioned audio transfer and SHA-256 verification. Unsupported routes and unusable successful envelopes can fall back to `/media`; typed admission failures do not. Existing verified blobs, including promotions and resumed playlists, are reused without a bundle look-up or backfill.

The blob store retains accepted waveform, explicitly transferable lyrics, and artwork in one bounded, lazy sidecar per verified entry. The sidecar is included in storage usage and follows the audio references and open pins; it is not part of audio availability or playlist completeness. Blob metadata stays rollback-compatible. While offline, the player reads the downloads immediately before and after the current song, keyed by their verified storage entries. During a skip the selected download can supply the waveform for drawing while Media3 opens the file. The decoder still determines the timeline, seek limits and timed lyrics. A replaced or removed entry loses its preloaded content. Isolated playback can show timed text against the prepared duration; lyric-row seeking still requires shared playback authority.

The player resolves each resource independently, regardless of where the audio plays. It checks matching bundle content and the account's on-disk catalogue. Missing resources use the ordinary seek bar, artwork placeholder or empty lyric area while online reads run. A saved plain lyric stays readable during the check for timed lyrics. A failed check never removes usable text. Isolated or offline playback uses disk only.

Ready [energy waveforms](player-layout.md#waveform-seek) and transferable plain/timed lyrics from direct reads are stored separately by origin, account and track ID (up to 2,048 entries and 32 MiB per resource). Files are revalidated on read. Obsolete or duration-mismatched waveforms can be replaced. A saved recording version fences lyric upgrades. The existing artwork catalogue keeps original images independently of Coil's display sizes.

## Integration test

`bash scripts/test-current-go-offline.sh /path/to/spofify-go` builds the pinned provider-free fixture from a local Go checkout with cached modules. The runner uses a disposable Gradle home unless you supply an isolated `GRADLE_USER_HOME` (for example a prewarmed copy plus `--offline`). This is opt-in; default CI does not fetch the Go repository. It needs loopback TCP; set `SPOFIFY_GO_FIXTURE_PORT` if the harness requires a fixed port.

For track content, build `./cmd/offline-fixture` at the paired Go revision with `-ldflags "-X main.sourceRevision=<full revision>"`, then set `SPOFIFY_GO_TRACK_CONTENT_FIXTURE_BIN` to the absolute binary path and `SPOFIFY_GO_TRACK_CONTENT_FIXTURE_REVISION` to that revision. Run `./gradlew :app:testDebugUnitTest --tests '*OfflineTrackContentGoFixtureTest'` with an isolated Gradle home. The test starts its own synthetic loopback fixture and verifies real bundle admission, retained content after same-duration server replacement, and cold Work offline playback with no transport creation. Its executor substitutes for the Android decoder.

The paired test checks paginated manual/derived manifests, online selection of the second duplicate, scoped missing/unauthenticated requests, and a complete `A, A, B` save with two verified WAV blobs. It also checks that a real membership edit and failed replacement leave the committed order selectable offline after disk reopen. Retry and cancellation fault injection use the focused Mobile JVM tests. None of these tests install an APK, render Android UI, or exercise Media3/physical audio output.

# Android History contract

Recent continues to use `GET /api/me/history/v1/recent`. Ranked history uses only
`GET /api/me/history/v1/top`, with `period` (`all`, `YYYY`, or `YYYY-MM`), `kind`
(`tracks`, `artists`, `albums`, or `genres`), and the explicit device `timeZone`
(an IANA zone or a supported `±HH:MM` offset). Calendar bounds and response
fields are unchanged from the former `/api/me/history/v2/top`. The server
removes that route and `/api/me/history/v1/preferences`, and rejects ranked
requests without `timeZone`. Android has no fallback. Update the server and
clients together. The Android presentation does not change the requests or
ordered Play contract.

Artist detail requests the same all-time tracks ranking with an exact `artistId`. Your plays displays the five highest-ranked recordings for that artist.

## Offline and detached listens

A visit qualifies after **more than 30,000 milliseconds** of observed playback.
The recorder sums forward decoder progress within the monotonic time budget;
seeks, pauses and buffering are not elapsed listening. At qualification it freezes
the wall-clock `occurredAtMs`, the same measured duration for `elapsedMs` and
`progressedMs`, `trackId`, `eventId` and `origin`. Private visits use `offline`
and a `mobile:` occurrence ID. An interrupted shared visit uses `online` and
`v3:` plus lowercase SHA-256 of the original session ID, a NUL and the occurrence
ID. Go and Android therefore name the same visit even if the last live report
and a receipt cross. A fully attached qualification stays with the player unless
the visit detaches; the fallback then uses the original evidence.

Android stores one atomic record per play in private, non-backed-up storage,
scoped to server origin and account ID. The queue is independent of the cached
40-event socket tail, **Recent**'s 100 distinct exact track IDs, and downloads.
Only the newest pending play per recording needs an overlay. Seeing the same
origin and event ID in a server snapshot, edit or Recent read durably suppresses
that overlay but keeps the receipt until its ACK. A clear followed by an offline
restart cannot bring an already-observed event back after a lost ACK. Pre-outbox cache
rows have no measured evidence: they aren't uploaded, and the next successful
full Recent read retires them. A failed disk write stays in memory for a later
save attempt; only durable records are sent.

With a verified online grant and a network, one worker drains the queue through
`POST /api/me/offline/v1/play-receipts` even when History is closed. A matching
ACK, including `duplicate: true`, removes the record and its overlay. Transient
failures get three retries (2, 4 and 8 seconds, respecting `Retry-After`); a new
play or reconnect can restart an exhausted drain. The exact payload survives
cancellation and restart. Invalid payloads and conflicts are quarantined. A
clock rejection or unusable ACK leaves the original record for a later connection
without blocking other plays. Retiring the grant cancels the worker.

Each ACK and every personal `change.recent`, **including `{}`**, invalidates
visible Recent, Top, Year, Month and artist rankings. An empty edit means a play
outside the tail, not a clear. Reads coalesce bursts and keep the last good data
while refreshing. Repeat plays count separately in all server aggregates.
`HistoryCalendarClient.week` binds `GET /api/me/history/v1/week?timeZone=…`
using the same zones as Top. `today` is the server's `YYYY-MM-DD` in that zone;
`counts` has seven nonnegative counts, oldest through today. Android adds no
weekly chart or background week polling.

## Daybook

**Recent** and **Top** share a fixed switch beside the History title. Top's
period picker offers All time, Year and Month. The period and ranking controls
stay below the banner while scrolling. Switching to Recent and back keeps the
period, ranking and each list's reading position.

The newest play or rank 1 rests directly above playback and navigation.
Scrolling away folds the scenery into a compact title. Tap that title to
expand without moving the list, or return to the bottom to restore the banner.
Tapping the selected view returns to the resting edge. The scenery comes from
bundled playlist banners, not album metadata or a network request.

- Recent shows the latest occurrence of each recording. Day headings and times
  use `playedAt` in the device zone, including for locally recorded plays.
  The clock follows the device's 12/24-hour preference.
- Ranks are positions in the server's ordered result, including ties and rows
  without metadata. The header uses `totalPlays`, not a sum of the returned
  rows. Changing the period, kind or time zone starts a new ranking at rank 1.
  The calendar cannot select a future month or year.
- Reverse layout changes only where rows appear. The entire returned window
  (up to 100 rows) is scrollable. Play now still starts at the selected track
  and wraps in source order. **Add to queue** and **Play next** act on one
  recording. Offline playback requires a verified download. A missing cached
  ranking is different from a period with no plays.
- Recent, ranked tracks and an artist’s **Your plays** use the same song sheet.
  **More** includes known artist and album links and **Add to playlist** for
  eligible recordings. Only editable manual playlists are destinations; the
  ranking is read-only. Refreshes keep the selected recording and any new
  playlist draft. If the recording leaves the list, the draft remains but
  playback and writes cannot target a replacement row.

## Verification

`DaybookDatesTest` covers clock changes and tie order. The Android Compose
fixtures `RecentLayoutTest` and `HistoryTopLayoutTest` exercise the resting
edge, fixed header targets, folding, period and rank selection, playback actions and scaled text
without an account or live server.

The usual CI JVM tasks exercise qualification, ownership, durability, reconnect,
ACKs, bounded retry, empty socket edits and strict weekly decoding. Run the exact
authenticated request test:

```sh
./gradlew :core:test --tests '*HistoryCalendarClientTest'
```

Run `bash scripts/test-current-go-offline.sh /path/to/spofify-go` to build the
synthetic Go fixture from the landed server revision
`c63fbf8278217866ba84c0810e6eb848804010b9` and run both paired account tests. The history test
uses `--history-recent --history-sync`, a real verified 45-second WAV, a simulated
decoder clock, offline restart, two clients and a separate account. It checks
backfill outside the live tail, repeated private plays, a detached receipt,
duplicate ACK, and Recent, Top, Year, Month and weekly REST results. To run it
alone, set `SPOFIFY_GO_HISTORY_FIXTURE_BIN` and `SPOFIFY_GO_HISTORY_FIXTURE_REVISION`
and run `./gradlew :app:testDebugUnitTest --tests '*HistoryRecentGoFixtureTest'`.

Run the paired calendar test with an `offline-fixture` binary built from the matching Go
revision, with `-ldflags "-X main.sourceRevision=$revision"`. The test checks the
fixture's reported revision and Top path, and uses the Android client to check
Recent and ranked data over loopback. It uses synthetic data and does not need
an emulator, installed app, or live server. It is opt-in; run on a CI runner
with loopback access if local loopback is unavailable.

```sh
SPOFIFY_GO_HISTORY_CALENDAR_FIXTURE_BIN=/absolute/path/to/offline-fixture \
SPOFIFY_GO_HISTORY_CALENDAR_FIXTURE_REVISION="$revision" \
  ./gradlew :app:testDebugUnitTest --tests '*HistoryCalendarGoFixtureTest'
```

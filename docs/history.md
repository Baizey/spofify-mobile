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

Run the exact authenticated request test:

```sh
./gradlew :core:test --tests '*HistoryCalendarClientTest'
```

Run the paired test with an `offline-fixture` binary built from the matching Go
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

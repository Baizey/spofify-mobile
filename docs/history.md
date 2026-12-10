# Android History contract

Recent continues to use `GET /api/me/history/v1/recent`. Ranked history uses only
`GET /api/me/history/v1/top`, with `period` (`all`, `YYYY`, or `YYYY-MM`), `kind`
(`tracks`, `artists`, `albums`, or `genres`), and the explicit device `timeZone`
(an IANA zone or a supported `±HH:MM` offset). Calendar bounds and response
fields are unchanged from the former `/api/me/history/v2/top`. The server
removes that route and `/api/me/history/v1/preferences`, and rejects ranked
requests without `timeZone`. Android has no fallback. Update the server and
clients together. History screens and ordered Play are unchanged.

Artist detail requests the same all-time tracks ranking with an exact `artistId`. Your plays displays the five highest-ranked recordings for that artist.

## Verification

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

# Unified mobile search

The Search tab uses the authenticated application API `GET /search`, backed by the
server’s private Typesense index. It never connects to Typesense, reads an index
key, configures the service or starts indexing. The backend contract is
`spofify-go/docs/search.md`. Library browsing, details and artwork retain their
existing endpoints. Device search uses the local catalog.

## Stream

Selecting **Search** explicitly starts an empty, unfiltered search and focuses the
field. Returning from a result restores the query, filter and list position.
System Back dismisses editing first, then removes a kind filter, then clears the
query. Clearing the field directly keeps the filter. The field stays mounted
while changing filters, so the keyboard and text selection need not be recreated.

The first, strongest match sits next to the filters and input. Weaker matches
extend upward. **Tracks**, **Albums** and **Artists** query the whole source,
not just the loaded rows. Tap the active filter again to return to mixed results
without clearing the query. Offline, the same filters query the device catalog
immediately. There are no local type boosts,
per-kind quotas or client-side reordering of the returned pages.

Tap a row to play or open it. Its byline uses the shared artist credits; known
artist and album links are in **More**. Swipe a playable result right or choose
**Add to queue** to append it. For songs, **Play next** inserts it next instead. The recording highlight follows playback independently
of searching, filtering and navigation.

**Quick add** pins an editable manual playlist. While typing, the pin control
moves beside the input. The destination and count sit between the filters and
the field; the track add/check target replaces duration, not **More**. The
playlist name changes the destination and **Done** unpins it. Membership and
pending or uncertain writes still belong to the account's `PlaylistQuickAdd`.
A mini-player add does not change the pin. Device search offers no playlist writes.

## Ownership and ranking

`core.search.SearchClient` owns validated account/session-bound requests and safe
failures. `SearchViewModel` owns the editable query, debounce, accepted snapshot
prefix, continuation cursors and interrupted requests. `SearchResultSnapshot`
validates accepted and staged coherent prefixes, including the requested kind on
cursor-only continuations. A changed query, filter or paused screen cancels
pending work and retires its request generation; stale successes, failures and
cleanup cannot change the successor request. Paused state also blocks new paging
admission, including reentrant requests from scroll observers during disposal.

An online first page uses a 300 ms debounce and a limit of 25. For the current
query only, each visited filter retains its own prefix, cursor, interrupted
operation or terminal failure and reverse-list position. Switching back can
therefore restore even a deep position without fetching the same pages again.
Editing the query discards those prefixes and resets the scroll anchor. A local
presentation token, not a server timestamp/version, owns that reset. Cursor
appends and quiet cache recovery keep their scroll position. Changing sources
invalidates **all** parked results and outstanding requests, keeping the query
and filter. A new focus intent clears the old query and filter before lifecycle
recovery can issue an obsolete read.

## Snapshot continuation

The first request sends `query` and `limit`; the optional core API `kind` filter uses
singular values. Every continuation sends `cursor` alone. Cursors stay opaque and
in memory, scoped to the authenticated account/session; they are not credentials
or playback authority. The client does not decode them or manufacture offsets.

`resultCount` is a bounded retained-result count (up to 300), not the complete
catalogue match count. `expiresAt` identifies the server snapshot; device-clock
comparisons do not decide whether a cursor is valid. Continuations must preserve
that timestamp and count, add unique kind/ID identities, advance the cursor and
account for the retained count. Cyclic cursors, empty nonterminal pages, changed
snapshot metadata and incomplete terminal pages never publish a partial append.

Paging is automatic near the weak end of the reverse list, with a five-row
prefetch margin and no normal **More results** button. The scroll observer requires
a measured current layout, a continuation cursor, an active view and no loading
or error state. Cursor/count changes re-arm it even if a fast response conflates
a loading frame. It does not repeatedly retry failures or fetch against stale
layout measurements.

Cache expiry is internal protocol maintenance, not a user-facing search state.
An expired cursor quietly starts a fresh search and stages coherent pages through
the previously loaded depth plus another page, or until the fresh results end.
The old rows remain visible while this work runs; only the complete fresh prefix
replaces them. Fresh pages never append to the old snapshot. Stable row keys and
an unchanged presentation token preserve the viewport when those results still
exist; catalogue changes that remove the visible row can necessarily change its
position. No local-clock deadline clears results.

Each operation permits only one automatic recovery: an expiry rebuild or one
backed-off repeat of a classified transient online read under the same session.
A transient continuation repeats its cursor; a known expired cursor is never
reissued. An interrupted rebuild can resume coherent staging to the same target
depth. Terminal failure retains the old prefix and shows a concise status without
an action. Returning to a completed or failed view does not rerun it. No query
read occurs while the view is paused.

## Errors and trust boundaries

Index-not-ready, unavailable, busy, invalid-response and connection errors are
distinct from successful empty results. UI notices use fixed client text, never
backend diagnostics. Exhausted cache recovery uses a generic load failure rather
than an expiration notice. Busy, index-not-ready, rate-limited and `Retry-After`
responses do not trigger recovery. Index maintenance remains an explicit server
administrator operation.

The GET transport prevents automatic 408/421/503 status follow-ups. Search explicitly
opts into bounded JSON 503 diagnostics, at most 8 KiB, so stable search codes survive.
The default for other readers still discards 503 bodies; non-JSON, oversized,
media/artwork and 408/421 bodies also remain discarded. The policy travels with the
request, not a URL allowlist or a global transport setting. Advisory retry headers
do not trigger a client retry loop. Current 401 handling still retires the session.

Both roles consume the same positive search projection, including an explicit
`hasAudio`; administrator path-based availability fallback belongs only to the
Library browse/detail projection. Manual artist credits without an identity retain
their names but do not become navigation targets. Required identities and supplied
nonempty artist IDs remain validated. Shared metadata projection keeps these rules
consistent between Library and Search.

Snapshot coverage describes discovery, not guaranteed current playback admission.
Artist discovery may include appearances even when an own-release playback queue
is empty. Playback commands continue to resolve against current server state;
search never selects an output, fabricates playback success or replays commands.

## Verification boundary

Contract tests exercise local HTTP fixtures, parsing, account retirement, safe
error handling and absence of status replay. View-model tests cover order, debounce,
continuation consistency, atomic cache recovery, automatic scroll paging,
lifecycle recovery and stale/reentrant asynchronous ownership. `SearchFilterTest`
covers filter changes, cursor isolation, source replacement and recovery budgets.
`SearchStreamTest` and `QuickAddTest` exercise the native controls, ranking,
scroll restoration, focus, scaled text, offline queueing and separate pin, add
and menu targets. These tests do not measure production relevance or latency,
prove index readiness, or replace device acceptance. No live-server performance
claim follows from fewer requests or synthetic fixtures.

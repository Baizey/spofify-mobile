# Android playlist library

The first playlist is nearest the player. Tap the picture or title for the full playlist, tap **Play** to listen, or swipe the row right to queue it. **⋯** opens actions, including **Save for offline**. A check means the download is complete. Pending, verified progress and failure are distinct from a saved playlist.

## Browse

- **Name** uses natural ordering (Mix 2 before Mix 10). **Recently played** uses the last actual play, not a visit, queue action or edit. A folder uses its most recently played descendant. Ties use Name.
- **Custom order** shows the shared arrangement. Playlists not yet arranged follow at the root. The selected sort is a private device preference per server and account. Neither changing sort nor filtering writes to the account.
- **Saved** shows completed playlist downloads; **Rules** shows rule playlists. Tap the active filter again to show all playlists. Search matches names. Matching descendants keep their folders visible. Opening a folder starts a fresh view. Back restores the previous search, filter and scroll position.
- The overview uses only the account's custom banner or a bundled scene chosen by playlist ID. Banners use the private, revision-scoped [offline cache](android-offline-v2.md). The duration is shown only for a nonempty exact count and a known total. A complete matching set of cached songs can supply it without a network read.

## Playlist detail

The banner collapses as you scroll away from the player. The song filter stays visible. Tap the compact title to restore the controls in place, or scroll back to the bottom. Clearing the filter restores the previous position. Neither scrolling nor filtering changes playback or queue order.

Tapping a song or choosing **Play now** on its row starts at that exact occurrence in the full playlist, even if the same recording appears earlier. Only songs below it are up next.

The banner uses the same artwork and download state as the overview. Play starts the playlist or pauses/resumes its current occurrence. Shuffle controls the active queue. Song rows show known durations, with the current recording highlighted across all its occurrences. Swipe right or choose **Add to queue** to append the selected entry. **Play next** inserts that occurrence next instead.

## Organize

Use **+** for a playlist or folder. Manual and rule playlists start in Playlists. Folders start at the current level. **⋯** on a folder includes **New subfolder**, **Rename folder** and **Dissolve folder**. Dissolving promotes its contents one level without deleting any music.

Choose **Custom order**, clear any active filter and close search, then tap **Edit order**. Drag anywhere on a row. A line marks insertion; a highlighted folder takes the row inside. Tap a folder to work inside it. Drag onto its header to move out one level. The list scrolls automatically near the edges. Moving a folder moves its entire subtree. **Done** restores play, queue and menu controls.

With a keyboard, focus a row and press Space to lift, use Up/Down to aim, then Enter to place or Escape to cancel. Screen readers expose Lift and placement actions. The header also has aim, **Place** and **Cancel** controls while lifted.

Layout edits require a live account connection. The app displays only the confirmed arrangement. A move, folder edit or **Undo** submits one whole layout against the revision shown. A conflicting server update supersedes the pending edit; disconnecting or timing out never resends it. Cached lists and folders remain browsable offline.

## Verification

`PlaylistLibraryTest` exercises sibling projections, artwork seeds, duration, placement, conflicts and undo. Run `PlaylistMixTest`, `PlaylistHorizonTest`, `PlaylistArtworkRenderingTest`, `RuleFiltersTest` and `LibrarySyncNoticeTest` on a representative Android display to check the native interactions, rendering and offline transitions with synthetic data.

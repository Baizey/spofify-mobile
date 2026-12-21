# Album and artist detail

Album and artist use the same Horizon header as playlists. Artwork comes from
the account’s artwork loader. There is one scroll surface under the title and no
second detail bar above the player. A movement of more than 9dp away from the
resting edge folds the controls into a scenic 48dp title and chevron. Tap that
bar to expand in place, or scroll back to the resting edge. Albums and artists
start at the top; playlists start at the bottom and retain their filter. The
220ms transition follows the system animation duration scale. A short viewport
starts compact and offers an explicit collapse control when expanded.

## Albums

The numbered rows follow the full revision-checked, in-library sequence in
source order. The current-recording marker replaces the number, not the song’s
actions. The count and duration describe the displayed sequence, not a coverage
estimate. A missing duration suppresses the total time. Credits use the shared
artist links, also available as full-size actions in More. Play/Pause follows
the current queue entry’s collection, while **Play now** in More always starts
the collection. **Play now**, **Add to queue** and a song’s **Play next** use
the collection context and revision, not a partially loaded page.

## Artist rankings

**Your plays** uses the account’s all-time artist-specific track ranking (up to
five recordings). Track taps and **Play now** in the shared song sheet use
that ordered set and the same playback and verified-download rules as
[History](history.md). A cached result can remain
visible offline. **Catalogue** reports unavailable rather than inferring
popularity from the listener’s history or album order. Switching modes does not
reload the discography. The rankings and releases scroll together.

## Release groups and paging

`LibraryClient.artistAlbums` requests published, in-library releases with
`scope=all` and `releaseGroup=all`. Grouping uses `MusicItem.albumType` and the
artist-relative `relation`, not display names, credits or release position:

- **Albums:** `relation=release` and `albumType=album`.
- **Singles:** `relation=release` and `albumType=single` (also used for EPs).
- **Appears on:** guest appearances, compilations and other release types,
  including missing or unfamiliar metadata. A guest single or album stays here.

Groups preserve server order and identities within the loaded prefix. Empty
groups are omitted. Each tile opens its album. The three-column phone grid
reduces columns for narrow widths and large text and adapts to wider windows.
**Appears on** starts collapsed, with an explicit accessibility state and a
full-width target at least 48dp high. Its state belongs to this artist and
survives configuration recreation. Expanding it does not play or download music.

The revision-fenced artist pager’s loading indicator precedes **Appears on**.
Discovering subsequent own releases never depends on expanding appearances.
Paging reads metadata, not audio. Transient reads have a bounded automatic
recovery; failure preserves any previously published rows without a retry action.

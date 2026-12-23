# Bloom player layout

## Dock and expansion

The shell places the mini player above navigation on phones and beside it on
wide displays. The rounded player has its own 5dp top and 1dp bottom spacing,
a 60dp or 66dp minimum height and an inset 2dp progress line. Playback samples
invalidate that line at draw time. The identity expands the player; a linked
credit navigates independently. Swipe left for next or right for previous,
use the same arrow directions with focus, or long-press for the two actions.
Previous restarts after three seconds or when there is no earlier entry.
A centered repeat icon previews a restart. Repeat all wraps in either direction;
Repeat one only affects natural endings. Crossing the restart threshold updates
an open preview without rebinding the gesture. For shared playback, the preview
and pending Previous command use the last compatible measured position or, if
none is available, the command cursor. Display clock extrapolation never picks
the target. The selected output, quick add (when available) and play/pause
have separate touch targets. The playlist picker
keeps the song selected when it opened, even if playback advances or the
keyboard hides the dock. A new playlist draft stays with that picker. A send
or receipt for the original song never marks its successor as added.

`MusicArtwork` supplies the exact decoded image it displayed, including
retained-recording and offline fallback decisions. Bloom averages a square
crop down to an 8×8 color field off the UI thread, then filters it over the
shell, player and lyric backgrounds. These washes make no additional requests
and require no device-specific blur API. The full lyrics header reuses the
player bitmap. Missing art uses the shared glyph and neutral theme colors.

`LocalBloomOrigin` connects the measured dock and thumbnail to the full-screen
dialog in **screen** coordinates. One Compose animation reveals the player
from the card and moves the cover into place (310ms open, 238ms close). A
cancelled pull settles in 160ms. Without an origin or with motion disabled,
expansion does not require the transition. The playback owner, queue, clocks
and content reads outlive the dialog. Opening a panel or closing the player
never restarts the recording.

## Controls and queue

- The known album sits above the cover. The song and linked artist credits sit
  immediately before seek. The trailing chevron and system Back collapse the
  player; there is no top-left Back button.
- Elapsed and total time align with Shuffle and Repeat in five equal
  transport columns. The entire 56dp-high seek target remains available.
  The footer aligns the named output and the **See queue** icon button to
  opposite edges of that target. The icon opens the queue without editing it.
  Local, remote, unselected and offline outputs stay distinct.
- Selecting a song without shuffle keeps the list in order. With A, B, C, D
  from top to bottom, selecting C leaves A and B available through Previous.
  The queue shows C as current and only D under **Up next**. At the end of D,
  Repeat off stops and Repeat all wraps to A. Repeat one replays C when it ends.
- Every occurrence of the current recording shares its title highlight. Only
  the current occurrence has the playback marker. Jump, move and remove bind
  to upcoming entry keys, not recording IDs. The queue retains its list anchor
  across the action sheet and credit navigation. One-step moves remain
  available; **Play next** and **Move to end** shortcut longer moves. Right
  swipe or **Add to queue** appends a copy; left swipe or **Remove from queue**
  removes the exact entry.
- Credit navigation returns to the player, queue or lyrics only for the same
  occurrence. A changed content binding invalidates the lyrics panel.

## Waveform seek

The live waveform GET and offline bundles use the same v1 response. Every
state requires `algorithmVersion: "energy-u8-v1"`. Ready responses carry
`min(frames, 2048)` display levels from 0 (silence) to 255. The server scales
these relative to the track, primarily from PCM RMS with a small contribution
from transients. Android does not normalize them or use LUFS for drawing.

The player keeps up to 56 levels as received. For more, slice `i` spans
`floor(i * size / 56)` up to but excluding `floor((i + 1) * size / 56)`.
Blend seven parts mean with one part maximum and round half up once. A brief
transient stays visible without making every slice as tall as its loudest bin.
This changes only the drawing, not the playback clock, seek range, or focus.

Use Plain whenever no matching waveform is ready, including during loading or a failed check.
Switch to the preferred style when a usable product arrives. Keep the chosen style in settings.
Zero levels are measured silence, not a missing product.
A matching downloaded preview still paints during preparation without taking
over the decoder clock or seek authority.

## Height budget

The player measures the album header and lower controls in the same pass,
including wrapped titles, linked credits, time labels and playback errors.
The body is centered up to 560dp wide. Safe drawing insets, status clearance
and bottom spacing sit outside it. The window height determines these budgets:

| Height | Cover cap (also bounded by available width and 385dp) | Header gap | Inline minimum | Title |
| --- | --- | --- | --- | --- |
| Below 780dp | 81% width / 37% height | 5dp | 67dp | 24sp |
| 780–859dp | 85% width / 38% height | 8dp | 84dp | 25sp |
| 860dp and up | 41% height | 12dp | 84dp | 29sp |

Artwork shrinks first to protect controls and lyrics, down to 164dp or the
available width if narrower. At 1.5× text and above it stays at that floor.
Inline lyrics take the residual gap and retain one scaled 14sp / 20.3sp line
plus 24dp of vertical padding. Each line wraps and scrolls without shrinking or
ellipsis. Touch, accessibility scroll, arrows, Page Up/Down and Home/End work
inside this fixed viewport. Tap opens lyrics; plain text and timed silent gaps
retain a direct “View lyrics” entry. Loading, gaps and missing lyrics reserve
the same space, so metadata alone does not move the controls.

When that budget cannot fit, the body retains the readable viewport and
artwork floor and scrolls as a whole. The bounded lyric scroller nests inside
it, so controls and terminal content remain reachable on short/narrow screens
or with large text. On these displays, scroll and Back remain available
while lyrics load; the artwork's swipe-to-dismiss gesture is only enabled
when the body fits without scrolling.

Inline scroll resets by resource/occurrence binding, recording/source version,
and timed line index/start/text—not by playback ticks or seeking within the
same line. Reset is immediate, with no added motion or animation. The existing
actual-duration gates, account/content fences and seek behavior are unchanged.

## Lyric delivery

Fetching jobs save lyrics beside the music. Display reads use the adjacent `.lrc`
first, otherwise embedded lyrics; they never fetch or require an imported cache.
Mobile renders the lyric text without a format or source label in the sheet.
Attribution remains response metadata and does not gate file-backed lyrics. The player
opens the sheet only for available plain or timed lyrics. Otherwise it shows
**Lyrics unavailable** as non-interactive text once the read returns. The sheet
has no Refresh action. The mini player starts the same independent reads as the full player.
A saved timed lyric needs no request. Plain text stays visible while checking for timing.
There is no automatic polling or acquisition.

The full lyrics dialog enters over the player in 180ms. Its fixed cover,
identity, trailing close control and following indicator surround a scrollable
JetBrains Mono list. The timed seek rail occupies a separate 48dp start-side
lane, outside the highlighted row. The rail runs between the first and last eligible cue
centers, using the measured lyric rows, not a time-linear physical scale. Its
thumb follows the verified playback cue while browsing. A rail drag previews a
cue on the thumb and fill without changing the current lyric highlight; leaving
the rail or cancelling restores the playback position. Gaps retain the fill
through the last played eligible cue without a thumb. Plain and
missing lyrics have no rail; verified timed lyrics can show read-only progress.
Cue times are available to screen readers without printing them beside the text.
Tap a lyric or use its keyboard action to seek to it. Tap or drag the rail to
seek to the nearest visible eligible cue on release inside the rail viewport.
Dragging the lyrics still
browses; the current-line control resumes following.

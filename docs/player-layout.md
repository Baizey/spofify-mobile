# Player layout: approved native revision

`docs/reference/index.html` now includes the approved native refinements below.
This note records their layout and ownership constraints alongside that
interactive visual reference.

- Actual album name sits above the artwork and opens a known album through
  the existing navigation callback. The redundant full-player More menu is removed.
- Song title and artist remain below the lyric area, immediately before seek.
  The artist text no longer reserves its own 48dp-high layout gap. Artist
  navigation remains available through the compact identity block.
- Timed inline lyrics use the same supporting text style as album and artist:
  **13.2sp / 17.82sp line height, normal weight**, with native font scaling.
  The decorative lyric icon is removed and horizontal text padding is 8dp
  rather than 26dp.
  The viewport still has a fixed height for a given layout, independent of the
  current line's length. Full text wraps and scrolls vertically without
  ellipsis, shortening, or per-line font shrinking.
- There is no visible “Scroll lyrics” hint, arrow row, or reserved hint space.
  Tap opens the existing full lyrics sheet; vertical dragging reads the text,
  never invokes the player-dismiss gesture. Plain lyrics and timed silent gaps
  retain a direct “View lyrics” entry. Loading-only states do not add a
  flashing placeholder. Accessibility scroll semantics and
  keyboard arrows/Page Up/Page Down/Home/End are available.
- Elapsed and total time labels are centered in the first and fifth equal
  transport columns, directly above Shuffle and Repeat. The seek target remains
  full width. The wireframe lays the identities and controls directly on the
  player canvas, without a backing card.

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

Use Plain for this visit when the current product is definitively unavailable,
including a known duration mismatch, a missing track, or an exact installed
recording with no saved waveform. Keep the chosen style in settings. A queued
or running job, pending read, transient transport failure, or unknown duration
is not absence. Zero levels are measured silence, not a missing product.
A matching downloaded preview still paints during preparation without taking
over the decoder clock or seek authority.

## Height budget

The body measures the top album header and all lower controls in the same
layout pass. Safe insets and the existing 16dp top / 18dp bottom padding are
outside that body. Inside it, the header-to-art gap is 8dp.

Artwork is capped at 330dp (164dp for large text) and at available width. It
can shrink toward 164dp to protect the controls and lyric viewport. The lyric
viewport uses the residual gap, retaining at least one natively scaled line,
24dp vertical text padding and an 8dp gap before identity.
Its base minimum is 96dp before that final gap. Pending reads reserve the
same space as timed lines, clearing lines, and unavailable lyrics, without
showing a placeholder or retaining stale text. Arrival of metadata alone no
longer changes the artwork size or controls layout.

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
has no Refresh action. Reopening the player reads the lyrics again; there is no
automatic polling or acquisition.

The full sheet uses JetBrains Mono and reserves one fixed start-side lane for
its timed seek rail. The rail runs between the first and last eligible cue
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

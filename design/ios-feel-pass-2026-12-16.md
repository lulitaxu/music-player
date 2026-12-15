# arzxsh iOS-feel UI pass — 2026-12-16

Local only, not pushed. Base: origin main fe42205 (0.6.34). One file changed:
`android/app/src/main/java/com/arzx/music/MainActivity.kt` (+123 / -104).
No new comments in shipped code. Theme engine untouched: every surface still
reads `accent` / `bgColor` / `surface` / `surface2` at build time, and glass
on/off still swaps the same fills.

## Audit summary

The app was already partway there from the 0.6.9-0.6.15 passes: spring motion
system, glass chrome over a blurred snapshot, pull-to-refresh with the logo
chip, Spotify/Apple Home, cover-color lyrics accent. The remaining
Android/Spotify tells were the chrome geometry (full-width flat bottom bar,
8dp mini player, dot tab indicator, Material ripple on tabs), type weights
(Poppins Bold everywhere instead of semibold large titles), row geometry
(52dp thumbs, 9dp corners), a square search field, and total-duration instead
of negative remaining time on Now Playing.

## What changed, per screen

### Global chrome
- Bottom chrome is now two detached floating capsules: the mini player
  (26dp radius) and the tab bar (32dp radius) float with 12dp side margins
  and a 10dp bottom margin over scrolling content, Apple-style. The old
  full-width bar background is gone; content insets still come from the
  measured bar height (`fitContentPadding`), so last rows clear the capsules.
- Mini player: 44dp artwork at 12dp corners, semibold 15sp title, height
  64dp (56dp compact), progress line inset to the capsule curve.
- Tab bar: selected tab sits in a soft white inner pill (Apple selected-tab
  treatment) with accent glyph/label; the dot bead is retired. Material
  ripple removed from tab cells; the existing press spring is the feedback.
- Content side insets 22dp to 20dp.

### Headers and type
- Large title 32sp Bold to 34sp Semibold, tighter tracking (-0.02).
- Section titles 21sp Bold to 22sp Semibold with more air above (28dp) and
  below (10dp). Recent Searches matches.
- Home greeting subtitle 13.5sp to 15sp; card captions 13.5sp Medium to
  14sp Semibold everywhere (quick picks, shelves, album cards).

### Home
- Quick-pick chips 8dp to 14dp corners (skeleton twin matches).
- Shelf/rail/top-result artwork corners 10dp to 12dp.

### Search
- Search field is a full capsule (999dp radius), 50dp tall, wider padding.

### Lists (Home shelves, Search, Library, playlist, Mix, Downloads rows)
- Track rows: 48dp artwork at 7dp corners (was 52/9), 7dp vertical padding,
  12dp text inset, artist line 14sp. Hairline separators realigned to the
  new text inset (60dp) and slightly stronger.

### Now Playing
- Grabber handle added at the top of the sheet.
- Artwork corners 10dp to 14dp (clip and edge ring), tighter top margin.
- Title 21sp Bold to 22sp Semibold; artist 16.5sp to 17sp.
- Right time label is now negative remaining time (-m:ss, Apple) instead of
  total duration; both time labels use tabular figures so they stop jittering.
- Control zone glass radius 18dp to 26dp with roomier padding.

### Menus / sheets
- Menu sheet radius 22dp to 28dp, grabber handle added, margins tightened
  to 10dp so it floats like the chrome.

### Settings
- Group headers 13sp Bold/0.12 tracking to 12.5sp Semibold/0.08, closer to
  iOS grouped-list headers.

## Deliberately not changed
- Tabs stay Home/Search/Library/Downloads/Settings (no separate search
  circle; that is a navigation decision for Arz, not a styling pass).
- Mini player keeps its bottom-edge progress line (existing deviation).
- Shuffle/repeat stay on Now Playing (v4 deviation, spec 2.1).
- No scroll-minimize chrome, no live backdrop blur: perf bar on the G95.
- Poppins stays; swapping typeface is Arz's call.

## Build verdict

assembleDebug could NOT run on this VM. Honest chain: no Java/SDK preinstalled;
Temurin JDK 17 and the Android 35 platform/build-tools were fetched directly,
but Gradle's daemon IPC fails in this sandbox ("Could not receive a message
from the daemon") even for `gradle help` in an empty project, and Java's proxy
tunneling cannot reach the dependency repositories. That is an environment
block, not a code failure.

Fallback verification that did run: kotlinc 2.0.20 against android.jar
(API 35). No syntax errors. Total diagnostics 1766 vs 1767 on unmodified
HEAD, all of them unresolved-reference fallout from compiling one file
without its dependency classpath; the pass introduced no new diagnostics.
A real assembleDebug still needs Arz's machine or CI before this ships.

No screenshots: no emulator/device here. Phone test on the Realme 8 is the
visual gate.

## Security + bug sweep (diff + manifest surface)

- Diff is one file, view geometry/type/color only. No new permissions, no
  manifest change, no new components, exported surface unchanged
  (MainActivity VIEW/SEND intents, non-exported PlaybackService and
  FileProvider, widget receiver), no new network calls, no new storage,
  no credential or token handling touched.
- No source branding added; rows still show no source badges. Error copy
  untouched: page errors stay plain-language with the prominent Retry,
  playback errors stay sanitized in showPlaybackError.
- Pull-to-refresh, logo chip, springs, reduce-motion paths untouched.
- Bug risks found and handled in-build:
  - Mini artwork 44dp overflowed the old 58/52dp mini heights; heights and
    padding raised together (64/56dp) in applyMiniSize so build and the
    Settings toggle cannot disagree.
  - Retired tab dot still occupied layout space; set to GONE so the pill
    cell geometry is exact.
  - Floating chrome bottom margin is inside the measured inset math
    (bar height + 28dp), so last rows still scroll clear.
  - Glass blur registry no longer includes the now-transparent bottomBar
    container; mini and nav keep snapshot alignment by window coordinates.
- Named, not fixed: elevation shadows under the glass capsules use the
  view outline; if the shadow reads rectangular on device, that is the
  first thing to check. Negative remaining time changes a deliberate
  Spotify-ism to the Apple treatment; revert is one hunk if Arz prefers
  total duration.

## Needs Arz's eye on the Realme 8
1. Floating capsules: shadow shape, glass tint over bright artwork, and
   whether content scrolling under them reads clean at the bottom edge.
2. Selected-tab pill strength (white 15% fill) against his theme accent.
3. Mini player height with compact mode on and off; swipe-skip still lands.
4. Now Playing grabber + pinned chevron spacing; negative remaining time.
5. Large title 34sp semibold with long greetings; section spacing rhythm.
6. Search capsule and menu sheet grabber.
7. Scroll feel: no new jank (nothing per-frame was added; all changes are
   static geometry, one less blur surface than before).

## Next step
Phone test first. On Arz's go: assembleDebug on his machine or CI, then push
to main. Nothing has been pushed.

## Now Playing v2 — inspo 1 + inspo 2 blend (Arz approved)

Arz rejected the v1 Now Playing mockup (heavy glass control box, accent
glow) and picked Pinterest inspo 1 (cover-color gradient, container-free
controls), then also inspo 2 (true-black Apple Music concept, Now Playing
as a sheet). Blend rule: inspo 1 wins the background, inspo 2 wins the
presentation. Implemented locally on top of the pass, not pushed.
Files: MainActivity.kt, seek_progress.xml, seek_thumb.xml.
Mockup: design/screenshots/ios-now-playing-v2.png (PIL render of the
implemented values, sheet over a dimmed Library strip; not a device
capture).

### What changed
- Background: blurred-photo backdrop and radial ambient wash deleted.
  Whole sheet is a static vertical gradient from the existing cover-color
  extraction (ambientColor): darkened cover color at top (HSV capped
  S 0.72 / V 0.40, 8% theme accent mixed in so the theme still reaches
  the surface), 45% mid stop, near-black, black. No live blur, no
  per-frame work; the scroll-hide/restore dance for the old wash is gone
  because a static gradient costs nothing under scroll. The blurred
  backdrop decode per track change is also gone (one less decode).
- Sheet presentation (inspo 2): panel sits 48dp below the top with 28dp
  rounded top corners on the gradient, previous screen visible above it
  under a black dim at 55% driven by the existing morph progress, so
  drag-dismiss, spring settle and instant paths all move the dim with
  the panel. Grabber and pinned chevron kept; chevron and more icons are
  bare now (glass circles removed).
- True-black fallback (inspo 2): no usable cover color or ambient off
  gives a near-black top (10,10,10 with 10% theme tint) fading to black.
- Controls container-free: glass control zone deleted entirely.
  Transport is shuffle, previous, play/pause, next, repeat as bare
  icons; play is a plain white glyph at 48dp slot (slightly larger than
  prev/next), white disc deleted. Sleep timer moved to the bottom row
  (lyrics, sleep, download, share, queue); privacy row unchanged.
  One accent sparingly: theme accent only on active shuffle/repeat,
  liked heart, buffering/download spinners.
- Artwork: 14dp corners kept, accent glow halo gone, one soft shadow
  from a static offset rounded rect behind the art (no elevation blur
  pass, G95-safe; shadow stays put while the art breathes).
- Lyrics under the title: current line (existing crossfade + glow,
  tap opens full lyrics) directly under title/artist, next line at
  white55, line after at white 35%, fading down like inspo 1. The
  below-fold LYRICS preview card is deleted as a duplicate; no
  LRCLIB/sync labels anywhere.
- Scrubber: track 6dp to 4dp, thumb 14dp to 10dp, elapsed left,
  negative remaining right, tabular figures kept.
- About card below the fold: glass fill replaced with translucent
  black so it sits on the gradient.

### Build verdict
assembleDebug still cannot run in this sandbox (Gradle daemon IPC /
proxy, same as above). kotlinc 2.0.20 against android.jar (API 35):
zero syntax errors, 1768 diagnostics vs 1766 for the v1 pass and 1767
for unmodified HEAD, all missing-classpath fallout from compiling one
file alone (the +2 are the same unresolved-label class on the new lyric
lines). Real assembleDebug still needs Arz's machine or CI.

### Security + bug sweep (v2 diff)
- No manifest change, no new permissions/components/network/storage,
  exported surface unchanged. No source branding, error copy and Retry
  untouched, pull-to-refresh untouched, no new comments in code.
- Contrast: gradient top is hard-capped (V 0.40) before it can reach
  text; worst-case white-on-top contrast across all hues is 6.81:1
  (yellow-green), so bright covers cannot wash out white text. Mid and
  bottom stops only get darker where lyrics/controls sit.
- Handled in-build: dim layer consumes touches so the previous screen
  cannot be tapped through the sheet; gradient swaps without an alpha
  fade (fading would flash the dimmed shell behind); ambient-off now
  forces the lyrics overlay back to the plain background instead of a
  stale palette; drag-dismiss zone test follows the artwork wrapper so
  the shadow wrapper cannot shrink the grabbable band; repeat/sleep
  swap keeps every function reachable and transport state dots intact.
- Named risks for the phone test: 48dp sheet inset leaves the previous
  screen's header visible (by design, inspo 2) but check it does not
  fight the status bar on the Realme 8; artwork shadow is a hard-edged
  offset rect, softness is Arz's eye call; empty next-lyric lines hold
  their height at track end (layout stability over collapse).

### Needs Arz's eye
Sheet inset and dim strength, gradient color on a few real covers
(bright, dark, monochrome), bare play glyph size, lyric fade steps,
shadow softness. Push to main only on his go after assembleDebug.

## Now Playing v3 — hierarchy redo (Arz rejected v2 as crowded)

Arz: "u makin the crowded use dropdown shi and oher stuff and pleas
think like an actual senior developer". Correct call. v2 kept every
control on the surface and just restyled it. v3 sorts by job frequency
and moves everything secondary into one overflow dropdown. Gradient +
sheet presentation from v2 unchanged; the fix is hierarchy, not theme.
Local only, not pushed. Mockups: design/screenshots/ios-now-playing-v3.png
(clean surface) and ios-now-playing-v3-menu.png (dropdown open), PIL
renders of the implemented values, not device captures.

### Primary / secondary sort

Surface (the whole screen): grabber, chevron dismiss, one overflow
button, artwork, title, artist (still tappable to artist page),
scrubber with elapsed / negative remaining, previous / play / next,
and one quiet Lyrics pill that exists only when synced lyrics do.
Conditional status only: playback error line, armed sleep-timer label.
Nothing else renders.

Moved into the overflow dropdown, grouped iOS-style with icons,
52dp rows, state values on the right, toggles update in place without
closing the sheet:
- TRACK: Favorite/Favorited, Add to Playlist, Download / Downloading /
  Remove Download (with On device value), Share.
- PLAYBACK: Shuffle (On/Off), Repeat (Off/All/One), View Queue,
  Play Next, Add to Queue, Sleep Timer (remaining/Off), Equalizer.
- LYRICS: Lyrics (full page), Lyric Sync (offset value).
- MORE: Go to Artist, Start Radio, Hide This Song, Private Session
  (On/Off). Rare/privacy items last.
Menu header carries title, artist, and the "Playing from" context that
used to sit in the top bar.

Decisions, with reasons:
- Shuffle/repeat moved into the dropdown, not kept flanking transport.
  They are set-and-forget state, not per-song actions; keeping them
  made a five-icon row and shrank every thumb target. Transport is now
  three large targets (72dp row, 64dp play) in the lower third.
  State stays legible: accent icon + On/Off/All/One value in the menu,
  toast on change as before.
- Lyrics are a mode, not a stack. Tap artwork or the Lyrics pill and
  the artwork area swaps to synced lyrics in the same frame (previous
  line dim, current 21sp semibold with the existing crossfade/glow,
  next two fading), pill flips to Artwork, tap back returns. Mode
  persists across tracks; a track without synced lyrics shows artwork
  and no pill. Full lyrics page still one tap away in the menu.
- About-the-artist card deleted from the player, along with its lazy
  artist-page fetch (a network call per artist to render below-fold
  content nobody asked for on a player screen). Go to Artist in the
  menu is the same destination, on demand.
- No playback-speed row: the feature does not exist in the app, and
  inventing it for a menu is how dead buttons are born. Equalizer row
  added because the built-in EQ already exists (Settings); it was
  simply unreachable from the player.
- Whitespace is the feature: 22dp above artwork, 26dp to title, 30dp
  to scrubber, 22dp to transport, 20dp to the pill. The screen ends
  there; nothing below the fold.

### Build verdict
assembleDebug still cannot run in this sandbox (Gradle daemon IPC /
proxy, same as above). kotlinc 2.0.20 against android.jar (API 35):
zero syntax errors, 1767 diagnostics, exactly the unmodified-HEAD
count and one fewer than v2, all missing-classpath fallout from
compiling one file alone. Real assembleDebug still needs Arz's
machine or CI.

### Security + bug sweep (v3 diff)
- One file (MainActivity.kt). No manifest change, no new permissions,
  components, network calls, or storage; exported surface unchanged.
  Net network behavior improves: the About-card artist fetch is gone.
  No source branding, error copy and Retry untouched, pull-to-refresh
  untouched, no new comments in shipped code.
- Every moved action re-wired to its existing handler and reachable:
  favorite, playlist, download/remove, share, shuffle, repeat, queue,
  play next, add to queue, sleep, equalizer, lyrics, lyric sync,
  artist, radio, hide song, private session. No dead buttons: the
  only no-op row is Downloading while a download is in flight, which
  is a status, and it keeps the menu open instead of pretending.
- Menu sheet now scrolls (capped at 68% of screen height) because
  grouped rows exceed one screen; the plain showMenu sheets share the
  same scroll container and height fitting. In-place toggles preserve
  scroll position instead of jumping to the top.
- Contrast unchanged from v2 (gradient top capped, worst case
  6.81:1); menu rows are white/accent on the existing sheet fill.
- Handled in-build: lyrics panel sits inside the artwork frame so
  drag-dismiss zone math is unchanged; artwork goes INVISIBLE (not
  GONE) in lyrics mode so layout never shifts; dead surface-state
  helpers (heart/transport/download refresh) reduced to no-ops so
  their many callers stay valid without touching playback wiring.
- Named risks for the phone test: artwork tap vs drag-dismiss
  threshold feel; lyrics mode with very long lines (3-line cap);
  menu scroll + spring entrance together; pill discoverability.

### Needs Arz's eye
Clean surface breathing room, transport target size, Lyrics pill
quietness, dropdown grouping order, toggle-in-place feel. Push to
main only on his go after assembleDebug.

## Now Playing v4 — Spotify copy (Arz: "use spotify as ur main inspo js copy em atp")

Supersedes the inspo 1/2 blend and v3 hierarchy where they conflict;
Spotify's Now Playing structure wins. Local only, not pushed.
Mockups: design/screenshots/ios-now-playing-v4-spotify.png and
ios-now-playing-v4-menu.png (PIL renders of the implemented values,
780x1688, not device captures). Files: MainActivity.kt,
seek_thumb.xml (10dp to 12dp).

### Spotify mapping

| Spotify element | arzxsh implementation |
| --- | --- |
| Chevron-down left, centered context, three dots right | Chevron in the top bar (pinned chevron and grabber deleted); centered two-line context, small-caps "PLAYING FROM {KIND}" over semibold name, fed by the existing setPlayContext callers (Playlist/Album/Artist/Search/Vibe playlist), refreshed on track change; overflow opens the grouped menu |
| Large square artwork, small radius, side margins, soft shadow | Full content width (24dp margins), 8dp corners (was 14), static offset shadow rect kept, edge ring kept |
| Title bold left, artist muted below, like button right | 20sp bold title (2-line cap kept), 15sp muted artist (tap to artist kept), heart right on the title row: outline muted off, filled cover/theme accent on, wired to toggleFavorite, refreshed by updateHeart (was a v3 no-op, now real) |
| Thin scrubber, white fill, small thumb, elapsed / remaining | 4dp white fill kept, thumb 12dp, 11.5sp muted tabular times, elapsed left, negative remaining right |
| Shuffle, previous, big white circle play, next, repeat | Exact row: shuffle and repeat back on the surface, muted off, accent + 4dp dot under the glyph on (repeat-one glyph in mode 2), state rendered by refreshTransportStates (was a v3 no-op, now real; called from toggles, refreshPlaybackUi, and sleep-label changes); play/pause is a 64dp white circle with black glyph, buffering spinner black on the disc |
| Bottom row: devices left, share + queue right | No devices/connect feature exists, so the left slot is the sleep timer (real feature, accent when armed, opens the existing sleep menu) instead of a dead airplay icon; share and queue right, wired to shareTrack / showQueue |
| Cover-color gradient to near-black | Kept from v2: static vertical gradient from existing cover extraction, HSV cap S 0.72 / V 0.40, true-black fallback, no live blur |
| Lyrics card below the fold, tap to expand | Card under the bottom row in cover-accent tint (HSV S cap 0.75, V clamped 0.22-0.42), "Lyrics" header + current synced line at 20sp semibold with the existing crossfade/glow, tap opens the full lyrics page; card exists only when synced lyrics do. Chosen over the v3 tap-artwork mode because it is Spotify's structure and keeps artwork purely artwork; pill, in-frame panel, and prev/next line views deleted |
| Overflow sheet with artwork header + grouped rows | Menu header is now 56dp artwork (6dp corners) + bold title + muted artist + "Playing from" context line; v3 grouped rows unchanged below it; plain showMenu sheets hide the header |
| Full-screen slide-up, drag to dismiss | 48dp sheet inset dropped, gradient corners squared, full-bleed; drag-dismiss + morph + dim behind the panel kept |

Deviations, with reasons:
- Heart instead of Spotify's green check circle: favorite is the app's
  existing semantics (Liked store), accent replaces green, no branding.
- Sleep timer in the devices slot: no connect feature exists; a dead
  icon is worse than a real one in the same slot.
- Negative remaining instead of total duration: kept from v1, task
  allows either, Arz has not objected.
- Context falls back to "PLAYING FROM" + artist when no screen set a
  context, so the top bar never renders empty.
- Shuffle/repeat also remain in the overflow menu with values; Spotify
  keeps them surface-only, but the menu rows cost nothing and keep
  state legible in one place.

### Build verdict
assembleDebug still cannot run in this sandbox (Gradle daemon IPC /
proxy, same as above). kotlinc 2.0.20 against android.jar (API 35),
re-fetched for this pass: zero syntax errors, 1765 diagnostics vs
1767 for v3 and unmodified HEAD, all missing-classpath fallout from
compiling one file alone; zero diagnostics reference any v4 symbol.
Real assembleDebug still needs Arz's machine or CI.

### Security + bug sweep (v4 diff)
- No manifest change (diff is MainActivity.kt + seek_thumb.xml), no
  new permissions/components/network/storage, exported surface
  unchanged, no source branding anywhere in UI (no Spotify/YouTube
  Music/Audius strings added), error copy and Retry untouched,
  pull-to-refresh untouched, no new comments in shipped code.
- Every control wired, no dead buttons: chevron, overflow, heart,
  shuffle, previous, play/pause, next, repeat, sleep, share, queue,
  lyrics card, artist tap, scrubber. The only no-op remains the
  menu's Downloading status row from v3.
- Contrast: gradient top cap unchanged (worst case 6.81:1);
  lyrics-card tint capped at V 0.42, worst-case white-on-tint
  5.60:1 (yellow-green hue), header and line stay readable on
  bright covers. Black glyph on white disc is maximum contrast.
- Handled in-build: updateHeart and refreshTransportStates were v3
  no-ops with live callers; both now render real state, so menu
  toggles, surface toggles, and track changes cannot disagree.
  Context label refreshes from setPlayContext and the
  refreshPlaybackUi funnel. Lyrics card retints from applyAmbient
  and hides when a track has no synced lyrics; full lyrics page
  unchanged. Menu height budget includes the 74dp artwork header;
  plain menus hide the header so other sheets are unchanged.
  Drag-dismiss zone still ends at the artwork bottom, so the top
  bar and artwork drag, controls below do not.
- Named risks for the phone test: full-bleed top padding (44dp)
  vs status bar on the Realme 8; white disc press spring scale;
  shuffle/repeat dot alignment; lyrics card peek below the fold
  inviting scroll vs reading as cut off; heart accent on bright
  gradient tops.

### Needs Arz's eye
Spotify read at a glance, context line wording per source screen,
white disc size, bottom-row sleep slot, lyrics card tint strength.
Push to main only on his go after assembleDebug.

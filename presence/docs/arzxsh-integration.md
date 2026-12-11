# arzxsh integration notes

How each arzxsh client reports track changes to the presence bridge in `presence/`. Wired into arzxsh Android, desktop (Flatpak), and CLI with a Listening presence privacy section in Settings on each: master toggle (off by default), per-service toggles, note audience, private session, hide this song, hide for 1 hour. Now Playing on Android and desktop also has Hide this song and Private session controls. ALL-PLATFORM parity rule applies: the feature ships on Android, desktop, and CLI together, or the gap is named.

## Contract

On every track change, POST to `http://127.0.0.1:8799/now-playing`:

```json
{"type":"playing","title":"...","artist":"...","album":"...","cover_url":"https://...","started_at":1700000000.0,"duration_ms":180000,"source":"desktop"}
```

On pause, POST `{"type":"paused","title":"...","source":"desktop"}`. On stop/quit, `{"type":"stopped","source":"desktop"}`. Fire and forget with a short timeout (500 ms), never block playback, swallow errors silently: presence is decoration, playback is the product. Presence URL and token come from arzxsh settings, default `http://127.0.0.1:8799`, feature off until the user enables it.

## Desktop (Linux, GTK4 + WebKit)

Code: `~/workspace/music-player/linux/app/app.js` (web player UI) inside the Flatpak shell.

- Hook the audio element's `play` and `pause` events and the track-change path that updates `#nowPlaying` (app.js around the nowPlaying element handling). The current track object there already carries title, artist, album, cover, and duration.
- Discord Rich Presence works here because Discord desktop runs on the same machine as the presence server. This is the primary surface.
- Flatpak note: the app needs network access to localhost only, which the sandbox already allows for its local server. No extra portal permissions.

## Android

Code: `~/workspace/music-player/android/app/src/main/java/com/arzx/music/MainActivity.kt`, current track held in the `current` state, Now Playing UI built in `buildNowPlaying()`.

- Hook the Media3 player listener `onMediaItemTransition` and `onIsPlayingChanged`, the same callbacks that drive the media session notification. Build the event from the MediaItem metadata.
- The phone cannot reach a presence server on the laptop's localhost. Options, in order: (1) user sets the presence URL to the laptop's LAN address with a token set on the server, (2) a future hosted relay. v1 is LAN + token. The server already refuses non-localhost binds without a token.
- Discord presence then appears via the laptop's Discord. Instagram Note works from any source since the server holds the session.

## CLI

Code: `~/workspace/music-player/cli/arzxsh_cli/engine.py`, `play_context()` is the playback entry point.

- POST the event at the start of each track inside the playback loop, `source: "cli"`, using `urllib` from the standard library so the CLI gains no dependency.
- On exit (Ctrl+C, queue end), POST `stopped` in a `finally` block.

## Settings UI (all platforms)

One toggle, "Listening presence", plus presence URL and token fields. Off by default. When on, a one-line status from `GET /health` showing which adapters are live. No source branding in the UI beyond the feature name, per arzxsh UI rules.

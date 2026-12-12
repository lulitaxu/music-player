# arzxsh presence bridge

Part of [arzxsh](https://github.com/lulitaxu/music-player), in the `presence/` folder of the main repo.

Show what you are listening to in [arzxsh](https://arzxsh.arafatarzu.me) on Discord and as an Instagram Note, the way Spotify does it. Open source, MIT, anyone can run it for their own player too: anything that can POST JSON can drive it.

## Honest limitations, read first

- **Discord is official.** Rich Presence over Discord's local IPC socket, the same mechanism games and Spotify desktop use. Desktop only, because Discord mobile does not accept Rich Presence from other apps. Your profile shows "Listening to arzxsh" with song, artist, cover art and a progress timer.
- **Instagram is unofficial.** Instagram Notes has no official API. Meta has not opened Notes in the Graph API, and Spotify's real-time "Listening now" Note is a private partnership, not something third-party apps can use. This project uses the unofficial [instagrapi](https://github.com/subzeroid/instagrapi) library to post a native Instagram **music Note**: it searches Instagram's own music catalog for the track and attaches it, so people can tap your Note and hear a 30 second preview. It is not Spotify's private "Listening now" variant (no live-updating attachment, no Add to Spotify), and it updates at most once every few minutes by design. When the catalog has no confident match, it falls back to a text Note like `🎧 Song - Artist` (60 character cap).
- **Instagram ToS risk is real.** Automating Instagram through a private API violates Instagram's Terms of Service. Your account can be restricted, checkpointed, or banned. The adapter is opt-in, dry-run is ON by default, and it only ever uses a session file you create yourself. **Do not point this at a main account you cannot afford to lose.** You run it at your own risk; the authors take no responsibility for account actions.

## Architecture

```
arzxsh Android ──┐
arzxsh desktop ──┼── POST /now-playing ──> presence bridge (127.0.0.1:8799)
arzxsh CLI ──────┘                              │
                                                ├──> Discord Rich Presence (local IPC socket)
                                                ├──> Instagram Note (instagrapi, opt-in, rate limited)
                                                └──> Last.fm scrobble (official API, optional)
```

The receiver is Python standard library only, zero dependencies. Adapters are independent: one failing never blocks the others, and every response reports each adapter's result.

### Event schema

```json
{
  "type": "playing",
  "title": "Song title",
  "artist": "Artist",
  "album": "Album",
  "cover_url": "https://example.com/cover.jpg",
  "started_at": 1700000000.0,
  "duration_ms": 180000,
  "source": "desktop"
}
```

`type` is `playing`, `paused`, or `stopped`. Pause/stop clears the Discord activity and deletes the Instagram Note. `source` is `android`, `desktop`, `cli`, or `unknown`.

## Setup

Requires Python 3.10+.

### Autostart (recommended, laptop/desktop Linux)

Install once, never start it by hand again. The bridge runs as a systemd user service: it starts automatically when you log in, survives reboots, and restarts itself if it crashes. No sudo needed.

```sh
git clone https://github.com/lulitaxu/music-player
cd ~/music-player/presence
./scripts/install-autostart.sh
```

That copies [`systemd/arzxsh-presence.service`](systemd/arzxsh-presence.service) to `~/.config/systemd/user/`, reloads systemd, enables and starts it, and prints its status. Running the installer again is safe; it updates the unit in place and restarts the bridge, so it also picks up bridge updates. It also creates `~/.config/arzxsh-presence/env` with owner-only permissions if that file does not exist yet.

Optional settings (Instagram session file, LAN bind + token, Last.fm keys) go in `~/.config/arzxsh-presence/env`, one `KEY=value` per line (see Configuration below), then `systemctl --user restart arzxsh-presence`.

```sh
systemctl --user status arzxsh-presence    # is it running?
systemctl --user stop arzxsh-presence      # stop for now
systemctl --user disable --now arzxsh-presence  # turn autostart off
journalctl --user -u arzxsh-presence -f    # logs
```

### Manual run (trying it out, or no systemd)

```sh
cd music-player/presence
python3 -m arzxsh_presence.server
```

This runs in the foreground and stops when you close the terminal or press Ctrl+C, so you would have to start it again every time. Fine for a quick test, not for daily use.

### Android-only use

The phone cannot run the bridge itself, and it cannot reach a bridge on your laptop's localhost. The bridge still needs to run somewhere on your LAN, and the laptop autostart above covers that: install autostart once, set `ARZXSH_PRESENCE_HOST=0.0.0.0` and a token in `~/.config/arzxsh-presence/env`, restart the service, and point arzxsh Android at your laptop's `.local` address. As long as the laptop is on and logged in, presence just works; you never start anything per listening session.

Then POST a test event:

```sh
curl -X POST http://127.0.0.1:8799/now-playing \
  -H 'Content-Type: application/json' \
  -d '{"type":"playing","title":"Test Song","artist":"Test Artist","source":"cli"}'
curl http://127.0.0.1:8799/health
```

### Discord

No setup needed: the bridge ships with the official arzxsh Discord application ID as the default, so Rich Presence works out of the box while Discord desktop is running. The name and icon shown after "Listening to" come from that Discord application. To use your own application instead, create one at https://discord.com/developers/applications, name it `arzxsh`, and run with `DISCORD_CLIENT_ID=<your application id>`. Set `DISCORD_CLIENT_ID=` (empty) to disable Discord entirely. `DISCORD_PUBLIC_KEY` is recorded in config for future interactions support; Rich Presence IPC does not use it, and no bot token or client secret is ever needed.
3. Discord desktop must be running on the same machine. The adapter finds the `discord-ipc-0..9` socket, handshakes, and reconnects automatically if Discord restarts.

### Instagram (opt-in, read the warning above)

1. `pip install 'instagrapi>=3.2.13'` (only needed for this adapter; older versions break music Note creation).
2. Create a session file yourself, once, interactively, on your own machine:

```sh
python3 scripts/setup_instagram_session.py
```

It reads your password with hidden input, uses it once to log in, never stores it, and saves only the session file (chmod 600). Never commit or share that file; it is a full login to your account.

If your two-factor login only offers approve-from-device and gives no code, choose option 2 in the script and import an existing session instead:

1. On your own computer, open instagram.com in your browser and log in as the account you want to use.
2. Open developer tools (F12), go to Application (Chrome/Edge/Brave) or Storage (Firefox), then Cookies, then `https://www.instagram.com`.
3. Copy the value of the `sessionid` cookie.
4. Run the setup script, choose `2`, and paste it at the hidden prompt.

The sessionid is a full login credential, same as your password. Paste it only into the script on your own machine, never share it, never commit it, never send it to anyone. The script uses it once, never stores or prints it, and saves only the resulting session file (chmod 600). If it stops working later, log in again in the browser and repeat with a fresh sessionid.

3. Run with `ARZXSH_IG_SESSION_FILE=/path/to/ig-session.json`. Dry-run stays ON until you explicitly set `ARZXSH_IG_DRY_RUN=0`. In dry-run the adapter logs what it would post and touches nothing.
4. Music Notes are on by default (`ARZXSH_IG_MUSIC_NOTES=0` forces text Notes). The bridge searches Instagram's catalog for `title artist`, requires a strong title and artist match (case, punctuation, accents, feat. credits and official-video suffixes normalized; weak matches rejected so the wrong song never posts), and caches results per track in `ig-music-cache.json` next to your session file (chmod 600, no credentials in it) so repeat plays skip the search. No match or any music error falls back to the text Note in the same update.
5. Safety rails, always on: minimum 180 seconds between Notes (configurable via `ARZXSH_IG_MIN_INTERVAL`, floor 60), only on track change, same track never re-posted, 60 character truncation. Fast skipping queues only the latest track; stale tracks are dropped and the queued one posts when the interval passes. Pause/stop clears the queue and deletes the Note immediately, like Discord clears; deletes are never blocked by the interval, and a failed delete retries in the background. Resuming the same track re-posts right away, at most one such restore per interval so rapid pause/play toggling cannot spam Notes. Closing the desktop app sends `stopped`; shutting the bridge down (including systemd stop) deletes the Note, and the posted Note id is kept in `ig-note-state.json` next to your session file (chmod 600) so a leftover Note from a crashed bridge is deleted on the next start. If instagrapi is missing or the session file is missing, unloadable, or rejected, the adapter disables itself cleanly and the bridge keeps running; `GET /health` reports the reason. Notes also expire on their own after 24 hours.

### Android on your LAN

The phone cannot reach a bridge on your laptop's localhost. Run the bridge bound to your LAN with a token (`ARZXSH_PRESENCE_HOST=0.0.0.0 ARZXSH_PRESENCE_TOKEN=<long random>`, or put both lines in `~/.config/arzxsh-presence/env` when using autostart), then set the bridge URL in arzxsh Android settings. Android blocks cleartext HTTP except to `*.local` hostnames and localhost, so use your laptop's mDNS name (for example `http://your-laptop.local:8799`) rather than a raw LAN IP, or put the bridge behind HTTPS. Always set a token for LAN binds; the bridge refuses a non-localhost bind without one.

### Last.fm (optional)

Set `LASTFM_API_KEY`, `LASTFM_API_SECRET`, `LASTFM_SESSION_KEY` from https://www.last.fm/api/account/create. Without them the adapter is disabled. Scrobble signing (MD5 `api_sig`) is implemented per the official API docs.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `ARZXSH_PRESENCE_HOST` | `127.0.0.1` | Bind address. Non-localhost requires a token. |
| `ARZXSH_PRESENCE_PORT` | `8799` | Bind port. |
| `ARZXSH_PRESENCE_TOKEN` | empty | If set, requests need `X-Presence-Token` header. |
| `DISCORD_CLIENT_ID` | arzxsh app ID | Discord application ID. Empty disables Discord. |
| `DISCORD_PUBLIC_KEY` | arzxsh app key | Recorded for future interactions support; unused by Rich Presence. |
| `ARZXSH_IG_AUDIENCE` | `followers` | Note audience: `followers` (mutual followers) or `close_friends`. Clients can override per event with `ig_audience`. |
| `ARZXSH_IG_SESSION_FILE` | empty | Path to your instagrapi session file. |
| `ARZXSH_IG_DRY_RUN` | `1` | `0` enables real Note posting. |
| `ARZXSH_IG_MIN_INTERVAL` | `180` | Minimum seconds between Notes, floor 60. |
| `ARZXSH_IG_MUSIC_NOTES` | `1` | `0` disables playable music Notes, text Notes only. |
| `ARZXSH_IG_MUSIC_CACHE` | next to session file | Path of the track-match cache file. |
| `LASTFM_API_KEY` / `LASTFM_API_SECRET` / `LASTFM_SESSION_KEY` | empty | Last.fm credentials. |

## Privacy controls

Presence is opt-in in arzxsh settings (off by default), with per-service toggles for Discord, Instagram, and Last.fm sent in each event's `services` field. Turning a service off also clears its current activity.

Hide anytime, from Now Playing in arzxsh or directly against the bridge:

```sh
curl -X POST http://127.0.0.1:8799/hide -H 'Content-Type: application/json' \
  -d '{"scope":"song","title":"Song","artist":"Artist"}'
curl -X POST http://127.0.0.1:8799/hide -H 'Content-Type: application/json' -d '{"scope":"hour"}'
curl -X POST http://127.0.0.1:8799/hide -H 'Content-Type: application/json' -d '{"scope":"session"}'
curl -X POST http://127.0.0.1:8799/unhide -H 'Content-Type: application/json' -d '{}'
```

- `song`: that track is never posted; hiding clears Discord activity immediately and deletes the Instagram Note if one was posted. The next different track ends the hide.
- `hour`: nothing is posted for one hour (or `duration_s` seconds, max 24 hours).
- `session`: private session, nothing is posted until `/unhide`.
- Instagram Note audience is `followers` (mutual followers) or `close_friends`, via `ARZXSH_IG_AUDIENCE` or the client's privacy settings. If a Note delete ever fails, the Note expires on its own within 24 hours.
- Last.fm scrobbles already sent cannot be removed by the bridge; hiding suppresses future ones. Delete past scrobbles on last.fm if needed.
- `GET /health` reports the current privacy state.

## Security notes

- Binds localhost by default and refuses a non-localhost bind without a token. When a token is set, every endpoint including `/health` requires it. Without a token, requests must carry a loopback `Host` header, and POSTs must use `Content-Type: application/json`; together those block drive-by web pages from posting to your local bridge.
- Request bodies are capped at 16 KB, events are validated field by field, cover URLs must be http(s).
- No credentials in this repo, ever. Session files and keys come from environment variables and are gitignored.
- The Instagram session file is equivalent to your password. Keep it chmod 600, outside the repo.

## Tests

```sh
python3 -m unittest discover tests -v
```

## License

MIT. See [LICENSE](LICENSE).

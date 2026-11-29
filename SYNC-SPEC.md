# SPEC: arzxsh account sync (v1)

One protocol for Android, desktop (FastAPI backend + web UI) and CLI.
Implemented against this file only; where a platform cannot do
something this file requires, the gap is named in the delivery report,
never silently dropped.

## Goal

A user signs in with Google once per device. From then on their
playlists, liked songs, local library list, playback positions and
settings follow the account: delete and reinstall the app, or sign in
on a second phone or desktop, and the same data appears.

## Non-goals

- No music files, downloads or audio ever leave the device. The
  backend stores metadata only.
- No sharing, public profiles, or social features.
- No conflict-resolution UI. Conflicts resolve by rule (below).

## Backend

Supabase: Postgres + Auth (Google provider) + PostgREST. Clients talk
to PostgREST directly with the anon key plus the signed-in user's
access token (JWT). Row-level security is the isolation boundary:
every table carries `user_id`, and policies restrict each row to
`auth.uid() = user_id` for select, insert, update and delete.

There is no custom sync server. The desktop FastAPI backend proxies
sync for the web UI (so tokens never sit in the browser's
localStorage); Android and CLI call PostgREST from the device.

## Auth flow

Sign-in is Google via Supabase Auth, per platform:

- Desktop: PKCE OAuth. The backend builds
  `{SUPABASE_URL}/auth/v1/authorize?provider=google&redirect_to=http://127.0.0.1:8077/sync/auth/callback`,
  the user approves in their browser, Supabase redirects to the
  backend callback with a code, the backend exchanges it at
  `/auth/v1/token?grant_type=pkce`. The session (access + refresh
  token) is stored server-side in a 0600 file under the XDG state
  dir, never in the web UI.
- CLI: same PKCE flow; the redirect lands on a one-shot local
  listener (`http://127.0.0.1:8765/callback`, registered in the
  Supabase redirect allow-list). If the listener cannot start, the
  CLI falls back to pasting the code from the browser address bar.
  Session stored in a 0600 file next to the CLI state file.
- Android: Google ID token via Credential Manager, exchanged at
  `/auth/v1/token?grant_type=id_token` (`provider=google`). Tokens
  are stored encrypted (Android Keystore AES-GCM) in app-private
  storage.

Access tokens are short-lived; clients refresh with the refresh
token at `/auth/v1/token?grant_type=refresh_token` and retry once on
401. Sign-out deletes the local session and stops sync; local data
is NOT deleted on sign-out.

Config (never hardcoded, never committed): `ARZXSH_SUPABASE_URL` and
`ARZXSH_SUPABASE_ANON_KEY` environment variables on desktop/CLI;
Android reads the same values from `local.properties`-style build
config (`SUPABASE_URL`, `SUPABASE_ANON_KEY` BuildConfig fields,
empty by default). When unset, sync is disabled and every platform
behaves exactly as it did before sync existed. The anon key is a
public client key by design; the service-role key must never appear
in any client.

## Data model

Track object (the unit stored in jsonb everywhere), same shape the
platforms already use:

```json
{
  "id": "dQw4w9WgXcQ",
  "source": "youtube | local | audius",
  "title": "...", "artist": "...", "album": "...",
  "duration_s": 213, "artwork": "https://... or null"
}
```

Tables (all in `public`, all with `user_id uuid not null` referencing
`auth.users`, all with `updated_at timestamptz not null`):

- `profiles` — PK `user_id`. `display_name text`, `settings jsonb`
  (name, theme, accent mode, custom accent, viz, motion, plus
  platform extras kept opaque), one row per user.
- `playlists` — PK `id uuid`. `name text`, `pinned boolean`,
  `cover jsonb null` (`{"kind":"track","artwork":url}` or
  `{"kind":"custom","data":"data:image/..."}` capped at 256 KB),
  `sort_order int`, `created_at`, `deleted_at timestamptz null`.
- `playlist_tracks` — PK (`playlist_id`, `track_id`).
  `position int`, `track jsonb`, `deleted_at`.
- `likes` — PK (`user_id`, `track_id`). `track jsonb`, `created_at`,
  `deleted_at`.
- `library_tracks` — PK (`user_id`, `track_key`). `track jsonb`,
  `deleted_at`. Local files are identified across devices by
  `track_key = sha256(lower(title) | "|" | lower(artist) | "|" |
  duration_s)` because desktop local ids are per-install HMACs and
  Android ids are file-derived; the metadata list is what syncs, a
  device matches entries against its own files by the same key.
- `playback_positions` — PK (`user_id`, `track_id`).
  `position_s double precision`, `track jsonb` (minimal),
  no tombstone: rows are deleted outright (a position is disposable;
  absence just means "start from the beginning").

Deletions of playlists, playlist tracks, likes and library entries
are tombstones: set `deleted_at` and bump `updated_at`. Tombstones
older than 90 days may be hard-deleted by a future cleanup job;
clients must tolerate a tombstone for a record they never saw.

## Sync protocol

Protocol version 1. Each client keeps a local sync state:
`{ "version": 1, "cursors": { "<table>": "<iso8601>" }, "dirty":
{ "<table>": [record keys...] } }` — in practice clients may track
dirtiness with a per-record `synced_at` comparison instead; the wire
behavior below is the contract, the local bookkeeping is not.

### Pull

For each table, newest tombstones included:

```
GET {SUPABASE_URL}/rest/v1/{table}?select=*&user_id=eq.{uid}
    &updated_at=gt.{cursor}&order=updated_at.asc
Headers: apikey: {anon}, Authorization: Bearer {access_token}
```

Apply each returned record locally if its `updated_at` is newer than
the local copy (or the local copy does not exist). A record with
`deleted_at` set removes the local record. Advance the cursor to the
newest `updated_at` seen. `profiles` has no cursor: fetch the single
row whole.

### Push

Upsert local records changed since the last successful push:

```
POST {SUPABASE_URL}/rest/v1/{table}?on_conflict={pk columns}
Headers: ..., Prefer: resolution=merge-duplicates,return=minimal
Body: [ {record, ...} ]   (user_id always the caller's uid)
```

### Conflict rule: last-write-wins, enforced server-side

Every mutation stamps `updated_at` with the client's clock at the
moment of the change. The winner is the record with the greatest
`updated_at`. PostgREST upserts overwrite unconditionally, so the
schema ships a trigger (`arzxsh_lww_guard`) on every synced table:
on update, if `new.updated_at <= old.updated_at`, the old row is
kept. A stale device therefore cannot clobber newer data even if it
pushes late. Clock skew is accepted for v1 (consumer devices are
NTP-synced); the trigger makes the failure mode "newest edit wins",
never data corruption.

Playback positions are the exception in spirit: they churn, so
clients push them throttled (at most every 15 s while playing, and
on pause/track change), and only the latest matters.

### Order of operations per sync run

1. Refresh the access token if expired.
2. Pull all tables, apply.
3. Push local changes.
4. Pull `profiles`, push local settings if newer.

Sync triggers: on sign-in, on app start (if signed in), after any
local mutation (debounced ~5 s), and on a manual "Sync now". Sync
never blocks playback or UI: it runs in the background and failures
are silent except for the status surface.

## Platform surfaces

- Desktop web UI: an account row in Settings showing signed-out
  state with a "Sign in with Google" button, or the account email,
  last-synced time, and "Sync now" / "Sign out" actions. Status and
  errors in plain language with a Retry action. No raw error text,
  no source branding, SVG icons only (per standing UI rules).
  Backend endpoints (all behind the existing local API token auth):
  `GET /sync/status`, `GET /sync/auth/start` (returns the Google
  authorize URL), `GET /sync/auth/callback` (OAuth redirect target),
  `POST /sync/run` (pull+push now), `POST /sync/signout`.
- CLI: `arzxsh sync signin`, `arzxsh sync signout`,
  `arzxsh sync push`, `arzxsh sync pull`, `arzxsh sync status`,
  `arzxsh sync run` (pull then push). CLI playlists gain a stable
  `id` (uuid) on first sync; index-based commands keep working.
- Android: a `sync/` package — `SyncAuth` (token store + refresh),
  `SupabaseClient` (PostgREST over HttpsURLConnection), `SyncEngine`
  (maps Library/Profile state to records, pull/push per this spec),
  wired to run on app start and after library mutations, with a
  settings surface showing account + sync status. Runs on a
  background executor; no work on the main thread.

## Security requirements

- RLS enabled on every table with per-user policies for all four
  verbs; no policy, no table. The schema file is the deliverable and
  is reviewed in the delivery sweep.
- Clients send only their own `user_id`; the database rejects any
  row whose `user_id` is not `auth.uid()` (policy `with check`).
- Tokens: desktop/CLI session files are 0600 in 0700 dirs; Android
  tokens are Keystore-encrypted. No token is ever logged.
- The local desktop API keeps its existing token auth; the sync
  endpoints inherit it (the OAuth callback is the one exception: it
  is reached by the browser redirect, so it is protected by the
  single-use PKCE verifier + state instead, and it only completes a
  sign-in the local user started).
- Cover images: custom covers are capped (256 KB data URL) and
  served back only as data, never rendered as remote HTML.

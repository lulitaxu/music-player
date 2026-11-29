# arzxsh sync: Supabase setup (Arzu does this part)

The code is done. Sync stays off until a Supabase project exists and
the three platforms are pointed at it. This takes about 10 minutes.
Nothing here costs money: Supabase's free tier covers this easily
(it stores playlist metadata, never music files).

## 1. Create the project

1. Go to https://supabase.com and sign in (your Google account is fine).
2. New project. Name: `arzxsh`. Pick the region closest to you
   (Singapore). Set a database password and save it in your password
   manager; the apps never need it, only you do for the dashboard.
3. Wait for the project to finish provisioning (~2 minutes).

## 2. Apply the schema

1. In the project dashboard: **SQL Editor** → **New query**.
2. Paste the entire contents of `sync/schema.sql` from this repo.
3. **Run**. It creates the six tables, the last-write-wins trigger,
   indexes, and the row-level security policies that keep every
   user's data private to that user.
4. Check **Table Editor**: you should see `profiles`, `playlists`,
   `playlist_tracks`, `likes`, `library_tracks`,
   `playback_positions`.

## 3. Turn on Google sign-in

1. In **Google Cloud Console** (console.cloud.google.com), create an
   OAuth 2.0 **Web application** client (APIs & Services →
   Credentials). You can reuse the Cloud project from your other
   apps. Under **Authorized redirect URIs** add the one Supabase
   shows you in the next step.
2. In Supabase: **Authentication → Providers → Google** → enable it,
   paste the Google **Client ID** and **Client Secret**. Supabase
   displays a callback URL like
   `https://<your-project-ref>.supabase.co/auth/v1/callback` — that
   exact URL is what goes into the Google client in step 1.
3. In Supabase: **Authentication → URL Configuration → Redirect
   URLs**, add both of these (the desktop app and the CLI receive
   the sign-in on local loopback addresses):
   - `http://127.0.0.1:8077/sync/auth/callback`
   - `http://127.0.0.1:8765/callback`

## 4. Get the two public values

In Supabase: **Project Settings → API**. You need:

- **Project URL** (`https://<ref>.supabase.co`)
- **anon public key** (long `eyJ...` string)

Only these two. The `service_role` key on that page is a master key:
never put it in any app, repo, or chat.

## 5. Point each platform at it

Desktop (backend) and CLI read environment variables:

```bash
export ARZXSH_SUPABASE_URL="https://<ref>.supabase.co"
export ARZXSH_SUPABASE_ANON_KEY="eyJ..."
```

Put them in the shell profile or the backend's launch environment so
they survive restarts.

Android reads build config. In `android/local.properties` (already
gitignored, never commit it) add:

```
SUPABASE_URL=https://<ref>.supabase.co
SUPABASE_ANON_KEY=eyJ...
```

Then rebuild the APK. Without these lines the app builds and runs
exactly as before, with sync simply absent.

Android Google sign-in also needs an **Android OAuth client** in the
same Google Cloud project: package name `com.arzx.music`, SHA-1 from
the release keystore (`keytool -list -v -keystore <file> -alias
arzxsh`). The Web client from step 3 is what Supabase uses; the
Android client is what lets the phone mint the ID token.

## 6. Turn it on and test

1. Desktop: start the backend, open the app, **Settings → Account →
   Sign in with Google**. Approve in the browser. Create a playlist,
   then **Sync now**.
2. Second device (phone or CLI): sign in with the same Google
   account, run sync (`arzxsh sync run`, or open the Android app).
   The playlist should appear.
3. Delete the playlist on one device, sync both: it disappears on
   the other. That is the whole feature working end to end.

## Notes

- Sync is offline-first: nothing here changes how the app behaves
  without internet or without sign-in. Local data is never deleted
  by signing out.
- If you ever want to wipe your cloud data: Supabase **Table
  Editor**, delete your rows, or delete the whole project.

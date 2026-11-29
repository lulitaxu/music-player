create table if not exists public.profiles (
  user_id uuid primary key references auth.users (id) on delete cascade,
  display_name text,
  settings jsonb not null default '{}'::jsonb,
  updated_at timestamptz not null default now()
);

create table if not exists public.playlists (
  id uuid primary key,
  user_id uuid not null references auth.users (id) on delete cascade,
  name text not null,
  pinned boolean not null default false,
  cover jsonb,
  sort_order int not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  deleted_at timestamptz
);

create table if not exists public.playlist_tracks (
  playlist_id uuid not null references public.playlists (id) on delete cascade,
  user_id uuid not null references auth.users (id) on delete cascade,
  track_id text not null,
  position int not null default 0,
  track jsonb not null,
  updated_at timestamptz not null default now(),
  deleted_at timestamptz,
  primary key (playlist_id, track_id)
);

create table if not exists public.likes (
  user_id uuid not null references auth.users (id) on delete cascade,
  track_id text not null,
  track jsonb not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  deleted_at timestamptz,
  primary key (user_id, track_id)
);

create table if not exists public.library_tracks (
  user_id uuid not null references auth.users (id) on delete cascade,
  track_key text not null,
  track jsonb not null,
  updated_at timestamptz not null default now(),
  deleted_at timestamptz,
  primary key (user_id, track_key)
);

create table if not exists public.playback_positions (
  user_id uuid not null references auth.users (id) on delete cascade,
  track_id text not null,
  position_s double precision not null default 0,
  track jsonb,
  updated_at timestamptz not null default now(),
  primary key (user_id, track_id)
);

create index if not exists playlists_user_updated on public.playlists (user_id, updated_at);
create index if not exists playlist_tracks_user_updated on public.playlist_tracks (user_id, updated_at);
create index if not exists playlist_tracks_playlist on public.playlist_tracks (playlist_id);
create index if not exists likes_user_updated on public.likes (user_id, updated_at);
create index if not exists library_tracks_user_updated on public.library_tracks (user_id, updated_at);
create index if not exists playback_positions_user_updated on public.playback_positions (user_id, updated_at);

create or replace function public.arzxsh_lww_guard()
returns trigger
language plpgsql
as $$
begin
  if new.updated_at <= old.updated_at then
    return null;
  end if;
  return new;
end;
$$;

drop trigger if exists lww_profiles on public.profiles;
create trigger lww_profiles before update on public.profiles
  for each row execute function public.arzxsh_lww_guard();

drop trigger if exists lww_playlists on public.playlists;
create trigger lww_playlists before update on public.playlists
  for each row execute function public.arzxsh_lww_guard();

drop trigger if exists lww_playlist_tracks on public.playlist_tracks;
create trigger lww_playlist_tracks before update on public.playlist_tracks
  for each row execute function public.arzxsh_lww_guard();

drop trigger if exists lww_likes on public.likes;
create trigger lww_likes before update on public.likes
  for each row execute function public.arzxsh_lww_guard();

drop trigger if exists lww_library_tracks on public.library_tracks;
create trigger lww_library_tracks before update on public.library_tracks
  for each row execute function public.arzxsh_lww_guard();

drop trigger if exists lww_playback_positions on public.playback_positions;
create trigger lww_playback_positions before update on public.playback_positions
  for each row execute function public.arzxsh_lww_guard();

alter table public.profiles enable row level security;
alter table public.playlists enable row level security;
alter table public.playlist_tracks enable row level security;
alter table public.likes enable row level security;
alter table public.library_tracks enable row level security;
alter table public.playback_positions enable row level security;

drop policy if exists profiles_select on public.profiles;
create policy profiles_select on public.profiles
  for select using (auth.uid() = user_id);
drop policy if exists profiles_insert on public.profiles;
create policy profiles_insert on public.profiles
  for insert with check (auth.uid() = user_id);
drop policy if exists profiles_update on public.profiles;
create policy profiles_update on public.profiles
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists profiles_delete on public.profiles;
create policy profiles_delete on public.profiles
  for delete using (auth.uid() = user_id);

drop policy if exists playlists_select on public.playlists;
create policy playlists_select on public.playlists
  for select using (auth.uid() = user_id);
drop policy if exists playlists_insert on public.playlists;
create policy playlists_insert on public.playlists
  for insert with check (auth.uid() = user_id);
drop policy if exists playlists_update on public.playlists;
create policy playlists_update on public.playlists
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists playlists_delete on public.playlists;
create policy playlists_delete on public.playlists
  for delete using (auth.uid() = user_id);

drop policy if exists playlist_tracks_select on public.playlist_tracks;
create policy playlist_tracks_select on public.playlist_tracks
  for select using (auth.uid() = user_id);
drop policy if exists playlist_tracks_insert on public.playlist_tracks;
create policy playlist_tracks_insert on public.playlist_tracks
  for insert with check (auth.uid() = user_id);
drop policy if exists playlist_tracks_update on public.playlist_tracks;
create policy playlist_tracks_update on public.playlist_tracks
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists playlist_tracks_delete on public.playlist_tracks;
create policy playlist_tracks_delete on public.playlist_tracks
  for delete using (auth.uid() = user_id);

drop policy if exists likes_select on public.likes;
create policy likes_select on public.likes
  for select using (auth.uid() = user_id);
drop policy if exists likes_insert on public.likes;
create policy likes_insert on public.likes
  for insert with check (auth.uid() = user_id);
drop policy if exists likes_update on public.likes;
create policy likes_update on public.likes
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists likes_delete on public.likes;
create policy likes_delete on public.likes
  for delete using (auth.uid() = user_id);

drop policy if exists library_tracks_select on public.library_tracks;
create policy library_tracks_select on public.library_tracks
  for select using (auth.uid() = user_id);
drop policy if exists library_tracks_insert on public.library_tracks;
create policy library_tracks_insert on public.library_tracks
  for insert with check (auth.uid() = user_id);
drop policy if exists library_tracks_update on public.library_tracks;
create policy library_tracks_update on public.library_tracks
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists library_tracks_delete on public.library_tracks;
create policy library_tracks_delete on public.library_tracks
  for delete using (auth.uid() = user_id);

drop policy if exists playback_positions_select on public.playback_positions;
create policy playback_positions_select on public.playback_positions
  for select using (auth.uid() = user_id);
drop policy if exists playback_positions_insert on public.playback_positions;
create policy playback_positions_insert on public.playback_positions
  for insert with check (auth.uid() = user_id);
drop policy if exists playback_positions_update on public.playback_positions;
create policy playback_positions_update on public.playback_positions
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
drop policy if exists playback_positions_delete on public.playback_positions;
create policy playback_positions_delete on public.playback_positions
  for delete using (auth.uid() = user_id);

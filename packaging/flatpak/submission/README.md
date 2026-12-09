# arzxsh Flathub submission package

This folder is the ready-to-submit Flathub package for
`me.arafatarzu.arzxsh`. It becomes the content of the app's repo in the
flathub GitHub org when the submission PR is opened. Nothing here has
been submitted yet.

## Contents

- `me.arafatarzu.arzxsh.yml` — the submission manifest. Differences from
  the local manifest in the parent folder:
  - Runtime is org.gnome.Platform 50 (the parent manifest targets 47,
    which is end-of-life; Flathub rejects EOL runtimes for new
    submissions).
  - The app module builds from the published GitHub source
    (`type: git`, tag `v0.6.25`, commit pinned) instead of a local
    `type: dir` source.
  - Desktop file, metainfo and icons are carried as `type: file`
    sources next to the manifest, as is normal for a Flathub repo.
  - Raster icons (64/128/256/512 PNG, rendered from the SVG) are
    installed alongside the scalable SVG; Flathub requires the raster
    sizes.
- `python3-backend-deps.json` — same module as the parent folder, except
  the five compiled packages (pydantic-core, httptools, PyYAML, uvloop,
  numpy) point at cp313 manylinux wheels instead of cp312: GNOME 50
  ships Python 3.13, the GNOME 47 runtime shipped 3.12. URLs and sha256
  were taken from PyPI for the exact pinned versions. watchfiles is
  cp310-abi3 and works unchanged on 3.13.
- `me.arafatarzu.arzxsh.metainfo.xml` — updated copy of the metainfo:
  modern `<developer id>` element, three real screenshots with captions,
  a 0.6.25 release entry, and description copy that no longer claims
  there are no accounts (sync exists, opt-in). Validated with
  `appstreamcli validate --pedantic`: clean except the screenshot URLs,
  which resolve only after this repo state is pushed to GitHub (they
  point at the commit that adds the screenshots).
- Screenshots live in `../screenshots/` (home.png, now-playing.png,
  search.png), captured from the real running app at 1280x800.

## Before opening the PR — remaining steps

1. **Bump the source pin.** The manifest pins tag `v0.6.25`
   (909168e). The desktop bug-fix commit on top of it
   (54724b2: Now Playing cover, self-starting playback, auto-skip) is
   not pushed or tagged yet. Push it, tag a new release (0.6.26), and
   update `tag:`/`commit:` in the manifest and the top `<release>` in
   the metainfo before submitting, so the store build contains the
   fixes the 0.6.25 release notes describe.
2. **Verified build on Arch.** Run the submission manifest through a
   full local build and an actual run:
   ```bash
   flatpak remote-add --if-not-exists flathub https://dl.flathub.org/repo/flathub.flatpakrepo
   flatpak install flathub org.gnome.Platform//50 org.gnome.Sdk//50
   flatpak-builder --user --install --force-clean build-dir packaging/flatpak/submission/me.arafatarzu.arzxsh.yml
   flatpak run me.arafatarzu.arzxsh
   ```
   Confirm playback, synced lyrics and a download all work in the
   sandbox. The GNOME 50 runtime bump and the cp313 wheel swap have not
   had a completed verified build yet. (A build attempt in the dev VM
   on 2026-12-09 fetched all sources and started the first module, then
   stopped inside bubblewrap: this VM cannot create the build sandbox's
   network namespace. The failure is the VM, not the manifest, but only
   a real build proves the manifest.)
3. **Lint.** Run flatpak-builder-lint on the manifest and the built
   repo, and fix what it flags:
   ```bash
   flatpak run --command=flatpak-builder-lint org.flatpak.Builder manifest me.arafatarzu.arzxsh.yml
   flatpak run --command=flatpak-builder-lint org.flatpak.Builder repo repo-dir
   ```
4. **Open the PR** to github.com/flathub/flathub adding this folder's
   contents as the new app repo. Expect a review round; likely topics
   are the network permission (inherent to a streaming player), the
   `xdg-music` read-write access (local library + downloads), and how
   the catalog is sourced.

## Policy notes

- The app resolves and streams music from an online catalog on the
  user's device (yt-dlp / ytmusicapi in the bundled backend). The store
  description states this plainly ("Search a large online music
  catalog", "The catalog is resolved on your own device") without
  third-party service branding, matching the in-app rule of no source
  branding in the UI. Be ready for reviewers to ask about the catalog
  source and content licensing; the honest answer is that arzxsh is a
  player front-end and streams are resolved on-device from the public
  catalog, the same model as other accepted streaming front-ends.
- OARS is all "none": the app itself contains no objectionable content,
  but catalog lyrics can be explicit. If reviewers push, the fallback is
  to note the app is a player for external content rather than raising
  ratings pre-emptively.
- `--device=dri` and `--socket=x11` are kept for WebKitGTK rendering
  and the shell's forced X11 backend (see arzxsh.sh); both are standard
  for WebKitGTK apps but reviewers may ask, the answer is WebKit
  compositing reliability.

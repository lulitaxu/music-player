#!/bin/sh
set -e
cd "$(dirname "$0")/../.."
git pull --ff-only
echo "Building arzxsh from $(git rev-parse --short HEAD)"
flatpak kill me.arafatarzu.arzxsh 2>/dev/null || true
flatpak-builder --user --install --force-clean build-dir packaging/flatpak/me.arafatarzu.arzxsh.yml
echo "Expected version: $(grep -o 'release version="[^"]*"' packaging/flatpak/me.arafatarzu.arzxsh.metainfo.xml | head -1 | cut -d'"' -f2) (sidebar footer shows it too)"
echo "Installed:"
flatpak info --user me.arafatarzu.arzxsh | grep -E 'Version|Origin|Commit' || flatpak info me.arafatarzu.arzxsh | grep -E 'Version|Origin|Commit'
echo "If Origin says flathub, remove system copy: flatpak uninstall --system me.arafatarzu.arzxsh"

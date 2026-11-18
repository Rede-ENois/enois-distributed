#!/usr/bin/env bash
# Pinned CI toolchain, installed into the supplied build directory.
set -euo pipefail
if [[ $# != 1 ]]; then printf 'Usage: scripts/setup-kof.sh INSTALL_DIRECTORY\n' >&2; exit 2; fi
if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
    printf 'The pinned build toolchain requires Linux x86_64.\n' >&2; exit 1
fi
mkdir -p "$1"
install_dir=$(cd "$1" && pwd)
archive_dir=$(mktemp -d)
trap 'rm -rf "$archive_dir"' EXIT
archive=kof-0.8.0-linux-x86_64.tar.gz
curl --fail --location --retry 3 --connect-timeout 15 --max-time 300 \
    "https://github.com/KofLang/Kof4j/releases/download/kof-0.8.0-linux-x86_64/$archive" \
    --output "$archive_dir/$archive"
printf '%s  %s\n' '9f4677ed0c46fb20660e32010ebc09ffc4523e37480e4b94c5378fcd6dff871d' "$archive_dir/$archive" | sha256sum --check
tar -xzf "$archive_dir/$archive" -C "$install_dir" --strip-components=1 --no-same-owner
test -x "$install_dir/bin/kof"
printf 'Installed pinned Kof 0.8.0 in %s\n' "$install_dir"

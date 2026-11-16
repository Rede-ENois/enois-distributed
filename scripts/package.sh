#!/usr/bin/env bash
# Archive a completed build. This script never compiles or downloads anything.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
if [[ $# -gt 1 ]]; then printf 'Usage: scripts/package.sh [OUTPUT_DIRECTORY]\n' >&2; exit 2; fi
if [[ ! -x target/enois/runtime/bin/java || ! -f target/enois/VERSION ]]; then
    printf 'Build first with scripts/build.sh.\n' >&2
    exit 1
fi
version=$(cat target/enois/VERSION)
if [[ ! "$version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-dev)?$ ]]; then
    printf 'Invalid built VERSION.\n' >&2; exit 1
fi
if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
    printf 'Executable releases currently target Linux x86_64.\n' >&2; exit 1
fi
output_dir=${1:-dist}
mkdir -p "$output_dir"
output_dir=$(cd "$output_dir" && pwd)
name="enois-distributed-v$version-linux-x86_64"
stage=$(mktemp -d "$PWD/target/.package.XXXXXX")
trap 'rm -rf "$stage"' EXIT
cp -a target/enois "$stage/$name"
cp README.md README.pt-BR.md "$stage/$name/"
cp -R docs/. "$stage/$name/docs/"
tar -czf "$output_dir/$name.tar.gz" -C "$stage" "$name"
(cd "$output_dir" && sha256sum "$name.tar.gz" >"$name.tar.gz.sha256")
printf 'Packaged %s/%s.tar.gz and SHA-256 checksum\n' "$output_dir" "$name"

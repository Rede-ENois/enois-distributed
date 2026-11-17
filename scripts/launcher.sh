#!/usr/bin/env bash
# Copied to each release executable name by build.sh.
set -euo pipefail
app=$(basename "${BASH_SOURCE[0]}")
case "$app" in enois-cp|enois-worker|enoisctl|enois-gateway|enois-example-data|enois-data) ;; *) printf 'Unknown executable name.\n' >&2; exit 2 ;; esac
enois_root=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
if [[ $# = 1 && $1 = --version ]]; then
    printf '%s %s\n' "$app" "$(cat "$enois_root/VERSION")"
    exit 0
fi
exec "$enois_root/runtime/bin/java" --enable-native-access=ALL-UNNAMED -Denois.home="$enois_root" \
    -cp "$enois_root/lib/$app.jar:$enois_root/lib/common.jar:$enois_root/lib/kof.jar:$enois_root/lib/deps/*" \
    Default.Main "$@"

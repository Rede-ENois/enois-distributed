#!/usr/bin/env bash
# Shared runtime discovery; source this file from a launcher in scripts/.
kof_launcher=$(readlink -f "$(command -v "${KOF:-kof}")")
kof_root=${KOF_ROOT:-$(dirname "$(dirname "$kof_launcher")")}
kof_jar="$kof_root/lib/kof.jar"
if [[ ! -f "$kof_jar" ]]; then
    printf 'Cannot find lib/kof.jar; set KOF_ROOT to your Kof installation.\n' >&2
    exit 1
fi
java_cmd=java
if [[ -x "$kof_root/jdk/bin/java" ]]; then java_cmd="$kof_root/jdk/bin/java"; fi

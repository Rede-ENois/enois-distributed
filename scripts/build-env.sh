#!/usr/bin/env bash
# Build/test toolchain discovery. Executable distributions do not source this.
kof_launcher=$(readlink -f "$(command -v "${KOF:-kof}")")
kof_root=${KOF_ROOT:-$(dirname "$(dirname "$kof_launcher")")}
kof_jar="$kof_root/lib/kof.jar"
if [[ ! -f "$kof_jar" ]]; then
    printf 'Cannot find lib/kof.jar; set KOF_ROOT to your Kof installation.\n' >&2
    exit 1
fi
java_cmd=java
if [[ -x "$kof_root/jdk/bin/java" ]]; then java_cmd="$kof_root/jdk/bin/java"; fi
jar_cmd="$kof_root/jdk/bin/jar"
jlink_cmd="$kof_root/jdk/bin/jlink"

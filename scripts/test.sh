#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

./scripts/build.sh
./scripts/test-certificates.sh
"${MVN:-mvn}" -B -q test-compile dependency:build-classpath \
    -Dmdep.includeScope=test -Dmdep.outputFile=target/test-classpath.txt

# Official Kof installations put lib/kof.jar beside bin/kof. Override for dev builds.
kof_launcher=$(readlink -f "$(command -v "${KOF:-kof}")")
kof_root=${KOF_ROOT:-$(dirname "$(dirname "$kof_launcher")")}
kof_jar="$kof_root/lib/kof.jar"
if [[ ! -f "$kof_jar" ]]; then
    printf 'Cannot find lib/kof.jar; set KOF_ROOT to your Kof installation.\n' >&2
    exit 1
fi
java_cmd=java
if [[ -x "$kof_root/jdk/bin/java" ]]; then java_cmd="$kof_root/jdk/bin/java"; fi
classpath="target/classes:target/test-classes:$(cat target/test-classpath.txt)"
rm -rf target/kof-tests
"$java_cmd" -cp "$kof_jar" scripts/CompileTests.java "$classpath"
test -f target/kof-tests/Default/Main.class
"$java_cmd" --enable-native-access=ALL-UNNAMED -Djava.util.logging.config.file=tests/logging.properties -cp "target/kof-tests:$classpath:$kof_jar" Default.Main

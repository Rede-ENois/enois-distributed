#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

./scripts/build.sh
./scripts/test-certificates.sh
"${MVN:-mvn}" -B -q test-compile dependency:build-classpath \
    -Dmdep.includeScope=test -Dmdep.outputFile=target/test-classpath.txt

source scripts/build-env.sh
classpath="target/classes:target/test-classes:$(cat target/test-classpath.txt)"
rm -rf target/kof-tests
"$java_cmd" -cp "$kof_jar" scripts/CompileTests.java "$classpath"
test -f target/kof-tests/Default/Main.class
"$java_cmd" --enable-native-access=ALL-UNNAMED -Djava.util.logging.config.file=tests/logging.properties -cp "target/kof-tests:$classpath:$kof_jar" Default.Main
"$java_cmd" --enable-native-access=ALL-UNNAMED -cp "$classpath" internal.control.coordinator.ServiceProbe "$PWD/target/enois"

python3 scripts/test-application.py

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

"${MVN:-mvn}" -B -q compile dependency:build-classpath \
    -Dmdep.includeScope=runtime -Dmdep.outputFile=target/classpath.txt
rm -rf target/kof target/enois-cp target/enoisctl target/enois-worker
"${KOF:-kof}" build --target jvm --output target/kof \
    --classpath "target/classes:$(cat target/classpath.txt)"
test -f target/kof/engine/grpc/GrpcClient.class
test -f target/kof/engine/grpc/GrpcServer.class
source scripts/runtime.sh
"$java_cmd" -cp "$kof_jar" scripts/CompileApps.java "target/classes:$(cat target/classpath.txt)"
test -f target/enois-cp/Default/Main.class
test -f target/enoisctl/Default/Main.class
test -f target/enois-worker/Default/Main.class
printf 'Built gRPC library, enois-cp, enois-worker and enoisctl in target/\n'

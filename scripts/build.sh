#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

"${MVN:-mvn}" -B -q compile dependency:build-classpath \
    -Dmdep.includeScope=runtime -Dmdep.outputFile=target/classpath.txt
rm -rf target/kof target/box target/client
"${KOF:-kof}" build --target jvm --output target/kof \
    --classpath "target/classes:$(cat target/classpath.txt)"
test -f target/kof/engine/grpc/GrpcClient.class
test -f target/kof/engine/grpc/GrpcServer.class
source scripts/runtime.sh
"$java_cmd" -cp "$kof_jar" scripts/CompileApps.java "target/classes:$(cat target/classpath.txt)"
test -f target/box/Default/Main.class
test -f target/client/Default/Main.class
printf 'Built gRPC library, box and box-client in target/\n'

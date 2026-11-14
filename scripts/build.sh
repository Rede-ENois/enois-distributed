#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

"${MVN:-mvn}" -B -q compile dependency:build-classpath \
    -Dmdep.includeScope=runtime -Dmdep.outputFile=target/classpath.txt
rm -rf target/kof
"${KOF:-kof}" build --target jvm --output target/kof \
    --classpath "target/classes:$(cat target/classpath.txt)"
test -f target/kof/engine/grpc/GrpcClient.class
test -f target/kof/engine/grpc/GrpcServer.class
printf 'Built Kof gRPC client and server in target/kof\n'

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
source scripts/build-env.sh
enois_version=${ENOIS_VERSION:-$(cat VERSION)-dev}
if [[ ! "$enois_version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-dev)?$ ]]; then
    printf 'ENOIS_VERSION must be MAJOR.MINOR.PATCH, optionally followed by -dev.\n' >&2
    exit 1
fi

"${MVN:-mvn}" -B -q compile dependency:build-classpath \
    -Drevision="$enois_version" -Dmdep.includeScope=runtime -Dmdep.outputFile=target/classpath.txt
rm -rf target/kof target/enois-cp target/enoisctl target/enois-worker target/enois-gateway target/enois-example-data target/enois-data
"${KOF:-kof}" build --target jvm --output target/kof \
    --classpath "target/classes:$(cat target/classpath.txt)"
test -f target/kof/engine/grpc/GrpcClient.class
test -f target/kof/engine/grpc/GrpcServer.class
"$java_cmd" -cp "$kof_jar" scripts/CompileApps.java "target/classes:$(cat target/classpath.txt)"
test -f target/enois-cp/Default/Main.class
test -f target/enoisctl/Default/Main.class
test -f target/enois-worker/Default/Main.class

# Assemble a runtime tree with relative classpaths and its own JVM. Execution
# never looks up Maven, Kof, the source tree, or the builder's ~/.m2 paths.
runtime_stage=$(mktemp -d "$PWD/target/.runtime.XXXXXX")
trap 'rm -rf "$runtime_stage"' EXIT
mkdir -p "$runtime_stage/bin" "$runtime_stage/lib/deps"
"$jar_cmd" --create --file "$runtime_stage/lib/common.jar" -C target/classes .
for app in enois-cp enois-worker enoisctl enois-gateway enois-example-data enois-data; do
    "$jar_cmd" --create --file "$runtime_stage/lib/$app.jar" -C "target/$app" .
    install -m 755 scripts/launcher.sh "$runtime_stage/bin/$app"
done
while IFS= read -r dependency || [[ -n "$dependency" ]]; do
    cp "$dependency" "$runtime_stage/lib/deps/"
done < <(tr ':' '\n' <target/classpath.txt)
cp "$kof_jar" "$runtime_stage/lib/kof.jar"
"$jlink_cmd" --add-modules java.se,jdk.unsupported,jdk.crypto.ec,jdk.zipfs,jdk.naming.dns,jdk.httpserver,jdk.net \
    --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output "$runtime_stage/runtime"
printf '%s\n' "$enois_version" >"$runtime_stage/VERSION"
git rev-parse HEAD >"$runtime_stage/COMMIT"
rm -rf target/enois
mv "$runtime_stage" target/enois
trap - EXIT
printf 'Built runnable enois %s in target/enois/bin/\n' "$enois_version"

# Build, release, and run

Updates to `main` trigger the [Release workflow](../.github/workflows/release.yml).
It builds and tests the applications, packages a Linux x86_64 executable archive,
tests that archive, and publishes it as a GitHub Release. You can also rerun it
manually on `main`. Publication uses the repository's `GITHUB_TOKEN` with
`contents: write`; no additional release secret is needed.

## Run a downloaded release

Download the `.tar.gz` archive and matching `.sha256` file from
[GitHub Releases](https://github.com/Rede-ENois/enois-distributed/releases).
For example, for the first release:

```sh
sha256sum --check enois-distributed-v0.1.0-linux-x86_64.tar.gz.sha256
tar -xzf enois-distributed-v0.1.0-linux-x86_64.tar.gz
cd enois-distributed-v0.1.0-linux-x86_64
./bin/enois-cp --version
./bin/enois-worker --version
./bin/enoisctl --version
./bin/enois-gateway --version
./bin/enois-data --version
./bin/enois-example-data --version
```

The archive contains six launchers (`enois-cp`, `enois-worker`, `enoisctl`,
`enois-gateway`, `enois-data`, `enois-example-data`), compiled application/dependency jars,
Kof's runtime library, and its own Java runtime. It runs on Linux x86_64 with
glibc, Bash, and standard core utilities; Java, Maven, Kof, and the repository
are not required on the target machine. The current release runner is Ubuntu
24.04. This pipeline does not yet produce other operating-system/architecture
archives.

Start the first managed CP as root on a systemd host:

```sh
sudo ./bin/enois-cp init
```

This installs and enables a background service and defaults to
`/var/lib/enois/cp-01` for state. The [service guide](services.md) explains root
requirements, process supervision, boot startup, and service management.
For setup, token approval, and additional CP nodes, follow the
[cluster guide](clusters.md), using `bin/enois-cp` and `bin/enoisctl` in place of
the source checkout's `scripts/` launchers. The [worker guide](workers.md)
similarly maps to `bin/enois-worker`. The [application guide](applications.md)
uses `bin/enois-gateway` and `bin/enois-data` for M3. Managed setup still needs GNU tar and HTTPS
access for its verified etcd download, or an explicit preinstalled `ETCD_BIN`.

Launchers preserve the caller's working directory. Relative state paths are
relative to that directory. Keep persistent state separate from the extracted
release so replacing the application does not replace its token or database.

## Build from source

The build machine needs the Kof 0.7.0 JVM distribution, Maven 3.9+, JDK 21+ for
Maven, and the usual Linux build utilities. Tests also require ripgrep (`rg`);
the release workflow installs it explicitly before running tests. Kof's bundled Java 25 `jar` and
`jlink` tools assemble the distribution. The workflow downloads the pinned
official Kof artifact and checks its SHA-256 using `scripts/setup-kof.sh`.

```sh
ENOIS_VERSION=0.1.0 ./scripts/build.sh
./scripts/package.sh
./scripts/test-release.sh dist/enois-distributed-v0.1.0-linux-x86_64.tar.gz
```

`build.sh` compiles into `target/` and assembles the runnable tree at
`target/enois/`. `package.sh` archives that completed tree into `dist/` and writes
its checksum. Packaging never compiles or downloads anything. `test-release.sh`
extracts the archive elsewhere and exercises enrollment and worker heartbeats
with build tools and system Java absent from `PATH`. The release workflow also
runs the M3 process acceptance against the extracted runtime, including the
bundled HTTP module. Python 3, OpenSSL, and systemd tools are test dependencies.

Without `ENOIS_VERSION`, local builds use `VERSION` plus `-dev`. Build-only
configuration uses `KOF`, `MVN`, and `KOF_ROOT`; execution uses the bundled runtime.
The familiar source launchers remain convenient shortcuts:

```sh
./scripts/enois-cp --version
./scripts/enoisctl --version
```

They only execute the existing `target/enois/bin/` application and fail with a
build instruction if it is absent. They never compile or install build tools.

## Automatic versions

`VERSION` starts at `0.1.0` and sets the minimum release version. The workflow
fetches all tags and runs `scripts/next-version.py`:

- With no release tags, publish `v0.1.0`.
- After `v0.1.0`, the next successful update publishes `v0.1.1`, then `v0.1.2`.
- To start a new minor or major line, raise `VERSION`, for example to `0.2.0`.
- A rerun of an already tagged commit reuses its version. Published releases are
  left unchanged; interrupted drafts resume their asset upload. Resuming an older
  draft does not replace a newer version as Latest.
- Non-release and prerelease tags are ignored. Numeric release tags reserve
  versions even when they are on another branch.

Release jobs are queued and serialized, so they do not allocate the same next
version concurrently. While one runs, GitHub retains the latest waiting update;
several rapid pushes can therefore be combined into that next release.
A release is drafted only after build/package tests pass,
tagged at the triggering commit, and published after asset upload. A failed build
does not consume a version. Tags do not trigger this workflow, and the workflow
does not push version-bump commits to `main`.

The archive's `VERSION` and `COMMIT` files identify its version and source commit.
Run `--version` on any of the six executables to inspect the installed version.

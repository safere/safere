# Developer guide

Read [CONTRIBUTING.md](../CONTRIBUTING.md) for contribution requirements and
[AGENTS.md](../AGENTS.md) for project conventions. The
[architecture guide](ARCHITECTURE.md) explains the library; the
[testing guide](TESTING.md) describes validation. Run commands from the repository root.

## Building and testing

Source builds require JDK 26 and Maven 3.9 or newer. The production JDK is
recorded in [.sdkmanrc](../.sdkmanrc). The library's baseline is Java 21.

The `build` job in [ci.yml](../.github/workflows/ci.yml) runs the tests on the
production JDK with the default scanner, plus selected Vector tests. The `build-vector`
job tests the compiled artifacts with the Vector scanner enabled on the supported LTS
releases from JDK 21 on, the current GA release, and the early-access build of the next
release. A non-LTS release leaves that matrix when the next release becomes GA.

On a shared development machine, prefix Maven commands with
`./tools/machine-run --` as below, including Maven commands in later examples.

```bash
# Build and install the core library and its reactor dependencies.
./tools/machine-run -- mvn -pl safere -am install -DskipTests

# Run focused library tests.
./tools/machine-run -- mvn -pl safere -Dtest=MatcherTest test

# Build and install the full reactor.
./tools/machine-run -- mvn install

# Generate library Javadoc.
./tools/machine-run -- mvn -pl safere javadoc:javadoc
```

See the [native benchmark prerequisites](../safere-benchmarks/CROSS_RUNTIME_ENGINES.md#shared-prerequisites)
before running cross-language benchmarks. On Linux x86-64, the full C++ suite
also needs [Hyperscan build dependencies](../safere-benchmarks/CROSS_RUNTIME_ENGINES.md#hyperscan).
Java-only benchmarks and focused RE2 or PCRE2 runs can skip those packages.

## Docker development environment

The [Development image workflow](../.github/workflows/development-image.yml)
builds and tests the Linux x86-64 image on pull requests that change
[Dockerfile.dev](../Dockerfile.dev), the
[profiling smoke test](../.github/scripts/check-dev-profiling.sh), or the
workflow itself. When those changes reach `main` in `safere/safere`, the
workflow publishes the tested image to GHCR.
Manual runs on that branch also publish. Manual runs on other refs or in
forks only build and test the image.

Each publish updates `sha-<full commit SHA>` and updates `latest` if all three
files still match `main`. Rebuilding the same commit can pick up newer
dependencies and move its commit tag. To pin an exact build, use the digest
printed by `docker pull`, as in `ghcr.io/safere/safere-dev@sha256:<digest>`.

GHCR creates private packages by default. While the image is private, you
need read access to the package. Run `docker login ghcr.io -u YOUR_USERNAME`
and enter a classic personal access token with `read:packages` at the password
prompt. Maintainers can make the package public to allow anonymous pulls.

Pull the image and give it the local name used in the examples below.

```bash
docker pull ghcr.io/safere/safere-dev:latest
docker tag ghcr.io/safere/safere-dev:latest safere-dev
```

To build it locally, run this command from the repository root.

```bash
docker build -t safere-dev - < Dockerfile.dev
```

Mount your checkout from the repository root.

```bash
docker run --rm -it --mount "type=bind,source=$PWD,target=/workspace" safere-dev
```

The image runs as the non-root `ubuntu` user (UID and GID 1000). Use a writable
checkout. Start with a clean checkout if a host build left CMake caches with
absolute paths.
The first build needs network access to fetch project dependencies.

The base image includes [Maven](https://github.com/apache/maven) and Eclipse
Temurin. See `/usr/share/maven/{LICENSE,NOTICE}` and `$JAVA_HOME/legal/` for
license terms. `$JAVA_HOME/release` identifies the JDK source revisions.

Ubuntu supplies the C++, Go, and Rust toolchains, plus Boost and OpenSSL
headers and Ragel for Hyperscan on Linux x86-64. Ubuntu also supplies
`gdb`, `linux-tools-generic` (perf), `llvm` (llvm-mca), `numactl`, `strace`,
and the Capstone development package (`libcapstone-dev`) for hsdis. See
`/usr/share/doc/<package>/copyright` for license terms. Find Ubuntu source
packages on Launchpad, for example
[Git](https://launchpad.net/ubuntu/+source/git).

On amd64 and arm64, the image builds
[hsdis](https://github.com/openjdk/jdk/tree/jdk-26-ga/src/utils/hsdis)
from OpenJDK sources. The image retains `hsdis.h` and `hsdis-capstone.c` with
their UPL 1.0 notices in `/usr/local/share/doc/hsdis/`. The Apache 2.0 license
for [async-profiler](https://github.com/async-profiler/async-profiler/tree/v4.6)
is at `/opt/async-profiler/LICENSE` on both architectures.

Docker copies the [.NET 11 SDK and runtime](https://github.com/dotnet/dotnet)
from Microsoft's `mcr.microsoft.com/dotnet/sdk:11.0` image into
`/usr/share/dotnet`. Look there for the .NET license and third-party notices.

The MIT license for [uv](https://github.com/astral-sh/uv) is at
`/usr/local/share/doc/uv/LICENSE-MIT`. The image includes Ubuntu's `python3`
package. Separately, uv installs the default Python 3.13 interpreter from
[python-build-standalone](https://github.com/astral-sh/python-build-standalone).
Its license is at
`/home/ubuntu/.local/share/uv/python/cpython-3.13.*/lib/python3.13/LICENSE.txt`.

To check the bundled benchmark suites and the repo-assist helpers inside
the container, run

```bash
./collect-benchmark-results.sh --smoke --cross-language --skip-openjdk-regex
./run-vector-benchmarks.sh --fastbuild --smoke --end-to-end --trials pair/first/absent/1024/0
skill=.agents/skills/repo-assist
./tools/machine-run -- uv run --project "$skill" --locked pytest "$skill/tests"
```

For the [external OpenJDK suite](../safere-benchmarks/README.md), mount its
writable checkout at `/safere-openjdk-regex-benchmarks` and omit
`--skip-openjdk-regex`.

Live repo-assist runs require an authenticated GitHub CLI with `gh api --slurp`
support. The image omits `gh`. For the example below, set `GH_CLI` to the
absolute path of a Linux `gh` executable for the container's architecture.
Omit that mount if your environment already supplies `gh`.

Run this command from the main checkout. Share the same writable state
directory across sessions so the run lock, checkpoints, reports, and review
worktrees survive container removal.
Keep both paths identical on the host and in the container because Git stores
absolute paths for linked worktrees.

```bash
state="${SAFERE_REPO_ASSIST_ROOT:-$HOME/.codex/safere-pr-review}"
mkdir -p "$state"
docker run --rm -it --workdir "$PWD" \
  --mount "type=bind,source=$GH_CLI,target=/usr/local/bin/gh,readonly" \
  --mount "type=bind,source=$PWD,target=$PWD" \
  --mount "type=bind,source=$state,target=$state" \
  --env "SAFERE_REPO_ASSIST_ROOT=$state" safere-dev
```

If your runner already supplies an authenticated `gh`, skip the login step.
For the standalone command above, run `gh auth login` inside each new
container. The command mounts the repo-assist state directory but leaves
the GitHub CLI configuration in the container, so `--rm` discards it on exit.

Select `$PWD` as the checkout.
Mount any additional linked worktrees that repo-assist needs at their host paths.

Local fuzz tests use Maven's Jazzer dependency. To check packaging with
`safere-fuzz/oss-fuzz/build.sh`, set `OUT` to a fresh output directory and
`JAZZER_JUNIT_PATH` to the `jazzer-junit` JAR resolved by Maven. Run the
generated launchers in the [OSS-Fuzz environment](../safere-fuzz/oss-fuzz/README.md),
which provides the Jazzer driver and agent.

## Exclusive machine access

Tests, builds, profiling, fuzzing, and benchmarks share one exclusive reservation
on a development machine. Agents can investigate, edit, and review concurrently,
then reserve the machine only while executing heavy commands. This avoids both
overlapping measurements and fixed delays between agents.

The [machine runner](../tools/machine-run) requires Python 3.9 or newer and POSIX
file locks and process groups (Linux or macOS). It uses Python's standard-library
`fcntl.flock` and waits in the OS until the running command finishes. Lock
acquisition does not have a time limit or promise FIFO ordering. It preserves
the command's arguments, working directory, standard
streams, and exit status. Reservation messages go to stderr.

```bash
./tools/machine-run --label "field-path tests" -- \
  mvn -pl safere -Dtest=MatcherTest test -q

./tools/machine-run --status

# Keep a prepared comparison together in a single reservation.
./tools/machine-run --label "baseline/candidate comparison" -- bash -c '
  (cd /path/to/baseline && ./run-java-benchmarks.sh "Benchmark.method") &&
  (cd /path/to/candidate && ./run-java-benchmarks.sh "Benchmark.method")
'
```

All root `run-*-benchmarks.sh` scripts, `collect-benchmark-results.sh`,
`materialize-benchmark-inputs.sh`, the branch comparison and benchmark configuration
evaluation tools, and `safere-fuzz/scripts/run-fuzz-test.sh` reserve the machine
automatically, including their build phases.
Supported help options and lightweight argument validation run before acquiring
the reservation. Invoke other commands, including
direct Maven, Java profiling, native builds, and external-project tests, through
the runner explicitly. This is cooperative coordination: commands that bypass
the runner can still interfere with measurements.

The default lock is `/tmp/safere-machine-heavy.lock`, independent of the checkout
and `TMPDIR`. It is created with access restricted to its user. Separate
worktrees and clones using this runner coordinate through that same file. If
`SAFERE_MACHINE_LOCK_FILE` is configured, every participating session must use the
same absolute path on a shared local filesystem. A different path creates an
independent reservation; use that only for isolated tooling tests. Never remove
or replace the lock file to release it: the kernel lock belongs to the open
file, and a replacement would allow overlapping workloads. Old owner metadata
can remain in an idle file; `--status` checks the kernel lock before reporting it.

Nested runners reuse the reservation within the workload's process group,
including calls through Python subprocesses that close inherited descriptors.
`SAFERE_MACHINE_RUN_CONTEXT` is internal state; do not set or copy it manually.
Run foreground commands: do not detach workers, start new sessions, or launch
parallel heavy workloads within a reservation. The runner terminates remaining
workers in its workload's process group when the foreground command exits.
On SIGINT, SIGTERM, or SIGHUP, it forwards the signal to that group, escalating
to SIGKILL after a grace period if needed, before releasing its reservation.
Cancel a waiting runner to withdraw that request without affecting the owner.

Existing worktrees need these changes to reserve automatically. For an older
checkout, invoke the new runner by absolute path with that checkout as the
working directory. Already running sessions also need the updated workflow
instruction; previously launched heavy commands are outside this mechanism.

The runner provides coordination rather than a guarantee of an otherwise idle
machine. Unrelated applications and system activity can still affect measurements.

Verify the coordinator without running Java workloads:

```bash
./tools/machine-run -- python3 -m unittest discover -s tools
```

## GitHub Actions dependencies

All workflows use the generated
[dependency lockfile](../.github/workflows/actions.lock). After adding a workflow
or changing an action reference, regenerate it from the repository root:

```bash
gh extension install github/gh-actions-lock --pin v0.4.1
gh actions-lock
gh actions-lock --verify
```

Commit the workflow changes and lockfile together; do not edit the lockfile by
hand. CI verifies dependency coverage and upstream provenance on every pull
request, including documentation changes. Dependabot updates the lockfile with
its GitHub Actions version updates using the existing configuration.

Review changes to locked commits as dependency updates, and investigate changed
repository or owner IDs. See GitHub's
[lockfile guide](https://docs.github.com/en/actions/how-tos/secure-your-work/lock-workflow-dependencies)
for handling moved references.

## Formatting

SafeRE uses google-java-format through Spotless:

```bash
mvn spotless:apply
mvn spotless:check
```

Enable the formatting hook once per checkout with
`git config core.hooksPath .githooks`. Retain the established source license
headers, including RE2/J attribution on derived code. The hook formats and
stages all modified Java files, so it does not preserve partial Java staging.

## Optional modules and packaging

Normal library use requires no extra JVM flags. The optional Vector scanner
uses the incubating Vector API; its activation and stability contract are in
[Direct UTF-8 matching](UTF8.md#experimental-vector-scanner). Build and test
configuration can add module readability flags internally; these are not
additional application requirements.

Keep the baseline public API expressible in Java 21 types. JDK-specific
implementations must remain internal, with a baseline path available. If a
versioned implementation is added, use the standard multi-release JAR layout:
the baseline classes at the root and replacements under
`META-INF/versions/<version>/`, with `Multi-Release: true` in the manifest.
Classes that link to optional modules must not load eagerly during ordinary use.
See the [library POM](../safere/pom.xml) for the actual packaging configuration.

Verify packaged artifacts as well as classes in the build directory when
changing packaging or JDK-specific implementations:

```bash
mvn -pl safere package -Prelease -DskipTests
jar --list --file safere/target/safere-<version>.jar
jar --describe-module --file safere/target/safere-<version>.jar
jar --validate --file safere/target/safere-<version>.jar
```

Replace `<version>` with the POM version. Check that only intended public
packages are exported, binary JARs do not contain sources, and source JARs
include any versioned sources. Run runtime compatibility checks against the
packaged archive to detect misplaced entries and module-loading problems.

The [Vector benchmark module](../safere-vector-benchmarks/README.md) is outside
the normal reactor. Unicode data regeneration is also an explicit maintenance
operation; see the [generator guide](../safere-unicode/README.md).

## External project validation

When swapping SafeRE into another project, fix each discovered SafeRE bug
before continuing validation. Follow [AGENTS.md](../AGENTS.md): add regression
coverage before investigating engine internals, fix the behavioral class,
and run relevant checks. Reinstall with `mvn install -DskipTests`, rerun the
host project's failing tests, and commit the fix before resuming validation.

Resolve specification contradictions or linear-time compatibility boundaries
under the compatibility policy before proceeding. Record the host revision,
adapter changes, exercised operations, and unresolved differences with the
validation evidence. A local integration does not imply upstream adoption.

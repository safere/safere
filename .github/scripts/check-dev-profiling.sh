#!/usr/bin/env bash
# Copyright (c) 2026 Eddie Aftandilian.
# Licensed under the BSD 3-Clause License (see LICENSE file).
set -euo pipefail

test "$(id -un)" = ubuntu
gdb --version
strace --version
numactl --hardware
llvm-mca --version
objdump --version
perf --version
# Counter access depends on the runner and container policy.
perf stat -e cycles:u,instructions:u -- true || echo "Hardware counters unavailable"

case "$(dpkg --print-architecture)" in
  amd64|arm64) ;;
  *) exit 0 ;;
esac

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
cat > Probe.java <<'JAVA'
class Probe {
  static int step(int x) { return x * 31 + 1; }

  public static void main(String[] args) {
    int x = 1;
    while (true) x = step(x);
  }
}
JAVA
javac Probe.java
java -Xbatch -XX:-TieredCompilation -XX:CompileCommand=print,Probe::step Probe >assembly 2>&1 &
pid=$!
trap 'kill "$pid" || true; rm -rf "$work"' EXIT
# Wait for JVM startup before attaching.
for attempt in {1..100}; do
  if grep -q "Compiled method .*Probe::step" assembly; then break; fi
  kill -0 "$pid" || break
  sleep 0.1
done
grep "Compiled method .*Probe::step" assembly || { cat assembly; exit 1; }
asprof collect -e itimer -d 2 -o collapsed -f samples "$pid"
grep -F Probe.main samples
grep -E '0x[[:xdigit:]]+: +retq?[[:space:]]' assembly

#!/bin/bash
# Copyright (c) 2025 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.
#
# Build and run native C++ RE2, PCRE2 JIT, and Hyperscan benchmarks.
#
# Usage:
#   ./run-cpp-benchmarks.sh --validate     # validate workloads without timing
#   ./run-cpp-benchmarks.sh                    # run all benchmarks
#   ./run-cpp-benchmarks.sh RegexBenchmark     # run matching benchmarks
#   ./run-cpp-benchmarks.sh --engine pcre2-jit RegexBenchmark
#
# Prerequisites: CMake >= 3.22 and a C++17 compiler. Hyperscan also requires
# Boost and OpenSSL headers, Python 3, and Ragel on Linux x86-64.
# Set SAFERE_CPP_UPDATES_DISCONNECTED=OFF once after changing a dependency tag
# to fetch revisions that are not yet available in the existing build directory.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
source "$SCRIPT_DIR/tools/machine-lock.sh"
CPP_DIR="$SCRIPT_DIR/safere-benchmarks/cpp"
BUILD_DIR="$CPP_DIR/build"
MANIFEST_FILE="$SCRIPT_DIR/safere-benchmarks/target/benchmark-corpus/manifest.json"
ENGINE="all"

if [ "${1:-}" = "--engine" ]; then
  if [ $# -lt 2 ]; then
    echo "ERROR: --engine requires all, re2, pcre2-jit, or hyperscan" >&2
    exit 2
  fi
  ENGINE="$2"
  shift 2
fi

case "$ENGINE" in
  all|re2|pcre2-jit|hyperscan) ;;
  *)
    echo "ERROR: unknown native C++ benchmark engine: $ENGINE" >&2
    exit 2
    ;;
esac

safere_reserve_machine

RUN_HYPERSCAN=false
if [ "$ENGINE" = "all" ] || [ "$ENGINE" = "hyperscan" ]; then
  if [ "$(uname -sm)" = "Linux x86_64" ]; then
    RUN_HYPERSCAN=true
  elif [ "$ENGINE" = "hyperscan" ]; then
    echo "ERROR: Hyperscan benchmarks require Linux x86-64" >&2
    exit 1
  else
    echo "Skipping Hyperscan on $(uname -sm) (requires Linux x86-64)" >&2
  fi
fi

echo "=== Materializing shared benchmark inputs ==="
"$SCRIPT_DIR/materialize-benchmark-inputs.sh"
if [[ " $* " == *" --validate "* ]]; then
  MANIFEST_FILE="${MANIFEST_FILE%/*}/validation.json"
fi

echo "=== Building native C++ regex benchmarks ==="
mkdir -p "$BUILD_DIR"
# Reuse already fetched revisions without checking the network for updates.
# Missing dependencies are still downloaded on a fresh build.
cmake -S "$CPP_DIR" -B "$BUILD_DIR" -DCMAKE_BUILD_TYPE=Release \
  -DSAFERE_BUILD_HYPERSCAN="$RUN_HYPERSCAN" \
  -DFETCHCONTENT_UPDATES_DISCONNECTED="${SAFERE_CPP_UPDATES_DISCONNECTED:-ON}" -Wno-dev | tail -3
cat "$BUILD_DIR/compilers.txt"
case "$ENGINE" in
  all) target=(all) ;;
  re2) target=(re2_benchmark re2_memory_benchmark) ;;
  pcre2-jit) target=(pcre2_jit_benchmark) ;;
  hyperscan) target=(hyperscan_benchmark) ;;
esac
cmake --build "$BUILD_DIR" -j8 --target "${target[@]}" | tail -3

if [[ " $* " == *" --validate "* ]]; then
  status=0
  for runner in re2 pcre2_jit hyperscan; do
    if [ "$ENGINE" != all ] && [ "$ENGINE" != "${runner/_/-}" ]; then
      continue
    fi
    if [ "$runner" = hyperscan ] && [ "$RUN_HYPERSCAN" != true ]; then
      continue
    fi
    "$BUILD_DIR/${runner}_benchmark" --manifest "$MANIFEST_FILE" "$@" || status=1
  done
  exit "$status"
fi

if [ "$ENGINE" = "all" ] || [ "$ENGINE" = "re2" ]; then
  "$BUILD_DIR/re2_benchmark" --cold-self-test
fi
if [ "$ENGINE" = "all" ] || [ "$ENGINE" = "pcre2-jit" ]; then
  "$BUILD_DIR/pcre2_jit_benchmark" --cold-self-test
fi
if [ "$RUN_HYPERSCAN" = true ]; then
  build_info="$("$BUILD_DIR/hyperscan_benchmark" --build-info)"
  echo "Hyperscan build: $build_info"
  "$BUILD_DIR/hyperscan_benchmark" --cold-self-test
fi

if [ "$ENGINE" = "all" ] || [ "$ENGINE" = "re2" ]; then
  echo "=== Running C++ RE2 benchmarks ==="
  "$BUILD_DIR/re2_benchmark" --manifest "$MANIFEST_FILE" "$@"
  "$BUILD_DIR/re2_memory_benchmark" --manifest "$MANIFEST_FILE" "$@"
fi

if [ "$ENGINE" = "all" ] || [ "$ENGINE" = "pcre2-jit" ]; then
  echo "=== Running PCRE2 JIT benchmarks ==="
  "$BUILD_DIR/pcre2_jit_benchmark" --manifest "$MANIFEST_FILE" "$@"
fi

if [ "$RUN_HYPERSCAN" = true ]; then
  echo "=== Running Hyperscan benchmarks ==="
  "$BUILD_DIR/hyperscan_benchmark" --manifest "$MANIFEST_FILE" "$@"
fi

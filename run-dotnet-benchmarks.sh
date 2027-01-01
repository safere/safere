#!/bin/bash
# Copyright (c) 2026 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.
#
# Build and run .NET non-backtracking regex benchmarks.
#
# Usage:
#   ./run-dotnet-benchmarks.sh --validate     # validate workloads without timing
#   ./run-dotnet-benchmarks.sh                    # run all benchmarks
#   ./run-dotnet-benchmarks.sh --smoke            # exercise each supported workload once
#   ./run-dotnet-benchmarks.sh --list-exclusions  # explain unsupported workloads
#   ./run-dotnet-benchmarks.sh RegexBenchmark     # run matching benchmarks
#
# Prerequisites: .NET 11 SDK and runtime.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
source "$SCRIPT_DIR/tools/machine-lock.sh"
safere_reserve_machine
DOTNET_DIR="$SCRIPT_DIR/safere-benchmarks/dotnet"
MANIFEST_FILE="$SCRIPT_DIR/safere-benchmarks/target/benchmark-corpus/manifest.json"

echo "=== Materializing shared benchmark inputs ==="
"$SCRIPT_DIR/materialize-benchmark-inputs.sh"
if [[ " $* " == *" --validate "* ]]; then
  MANIFEST_FILE="${MANIFEST_FILE%/*}/validation.json"
fi

echo "=== Building .NET non-backtracking regex benchmarks ==="
echo ".NET SDK: $(dotnet --version)"
dotnet build "$DOTNET_DIR/SafeRE.Benchmarks.csproj" \
  --configuration Release \
  --nologo \
  --verbosity quiet

echo "=== Running .NET non-backtracking regex benchmarks ==="
dotnet run \
  --project "$DOTNET_DIR/SafeRE.Benchmarks.csproj" \
  --configuration Release \
  --no-build \
  -- \
  --manifest "$MANIFEST_FILE" \
  "$@"

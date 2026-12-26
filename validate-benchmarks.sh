#!/bin/bash
# Copyright (c) 2026 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.

# Validate all ordinary benchmark trials using each runner's normal build and setup.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
source "$SCRIPT_DIR/tools/machine-lock.sh"
safere_reserve_machine

status=0
for runner in java cpp go rust dotnet; do
  "$SCRIPT_DIR/run-$runner-benchmarks.sh" --validate || status=1
done
exit "$status"

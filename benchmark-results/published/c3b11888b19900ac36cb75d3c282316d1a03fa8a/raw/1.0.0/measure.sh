#!/usr/bin/env bash
cd '/tmp/rebar-safere-1.0.0.hwVUKi' || exit 1
export LD_LIBRARY_PATH="/home/eaftan/rebar/tmp/hyperscan-5.4.2.1/build/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
/home/eaftan/rebar/target/release/rebar measure \
  -f '^curated/' \
  -e '^safere/(string|utf8|utf8-vector)$' \
  --max-warmup-time 1500ms --max-time 3s \
  --max-warmup-iters 1000000 --max-iters 1000000 \
  --timeout 300s \
  >'/home/eaftan/rebar/tmp/safere-1.0.0-comparison-20261213/measurements.csv' \
  2>'/home/eaftan/rebar/tmp/safere-1.0.0-comparison-20261213/measure.log'
status=$?
printf '%s\n' "$status" >'/home/eaftan/rebar/tmp/safere-1.0.0-comparison-20261213/exit-status.txt'
exit "$status"

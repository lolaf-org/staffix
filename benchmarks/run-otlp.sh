#!/bin/bash
. "$(dirname "$0")/common.sh"
for benchmark in OtlpHttpSenderBenchmark OtlpTracingExportBenchmark OtlpGrpcSenderBenchmark; do
  run_benchmark "$CPUS" "$benchmark" "$benchmark" "$@"
done

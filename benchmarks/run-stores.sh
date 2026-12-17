#!/bin/bash
. "$(dirname "$0")/common.sh"
for benchmark in NoOpMessagesStoreBenchmark MemoryMessagesStoreBenchmark FileMessagesStoreBenchmark; do
  run_benchmark "$CPUS" "$benchmark" "$benchmark" "$@"
done

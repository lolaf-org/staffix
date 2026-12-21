#!/bin/bash
. "$(dirname "$0")/common.sh"
for benchmark in NoOpMessagesStoreBenchmark MemoryMessagesStoreBenchmark FileMessagesStoreBenchmark AsyncMessagesPipelineBenchmark; do
  run_benchmark "$CPUS" "$benchmark" "$benchmark" "$@"
done

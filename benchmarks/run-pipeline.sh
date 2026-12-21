#!/bin/bash
. "$(dirname "$0")/common.sh"
# one thread per processor: the session's, or both ends of the round trip and its caller, then the pipeline's two readers
# and its pretouch thread
for benchmark in RequestAndAnswerStorageBenchmark StoringRoundTripBenchmark; do
  run_benchmark "$RTT_CPUS" "$benchmark" "$benchmark" "$@"
done

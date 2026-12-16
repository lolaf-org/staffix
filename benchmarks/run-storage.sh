#!/bin/bash
. "$(dirname "$0")/common.sh"
# one thread per processor: the session's, or both ends of the round trip and its caller, then up to two readers and two
# pretouch threads for the queues
for benchmark in RequestAndAnswerStorageBenchmark StoringRoundTripBenchmark; do
  run_benchmark "$RTT_CPUS" "$benchmark" "$benchmark" "$@"
done

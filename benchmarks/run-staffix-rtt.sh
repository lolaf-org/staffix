#!/bin/bash
. "$(dirname "$0")/common.sh"
run_benchmark "$RTT_CPUS" FixEngineRTTBenchmark FixEngineRTTBenchmark "$@"

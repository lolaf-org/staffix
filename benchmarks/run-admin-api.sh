#!/bin/bash
. "$(dirname "$0")/common.sh"
run_benchmark "$CPUS" AdminApiStatusBenchmark AdminApiStatusBenchmark "$@"

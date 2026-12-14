#!/bin/bash
. "$(dirname "$0")/common.sh"
for benchmark in FloatSerDeBenchmark IntSerDeBenchmark LongSerDeBenchmark ClockBenchmark IdGenerationBenchmark FixMessageParserBenchmark; do
  run_benchmark "$CPUS" "$benchmark" "$benchmark" "$@"
done

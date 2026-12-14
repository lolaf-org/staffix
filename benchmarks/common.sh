# Sourced by the run-*.sh scripts, not run directly.
cd "$(dirname "${BASH_SOURCE[0]}")" || exit 1
DATE="${BENCHMARK_DATE:-$(date +%Y-%m-%d)}"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
CPUS="${BENCHMARK_CPUS:-6-11}"
RTT_CPUS="${BENCHMARK_RTT_CPUS:-6-11,18-23}"

# run_benchmark <processors> <result name> <JMH arguments...>
run_benchmark() {
  local cpus="$1" result="$2"
  shift 2
  taskset -c "$cpus" "$JAVA" -jar target/benchmarks.jar -rf json -rff "results/jmh-result-${result}-${DATE}.json" -prof gc "$@"
}

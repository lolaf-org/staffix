#!/bin/bash
DATE=$(date +%Y-%m-%d)
if [ -n "$JAVA_HOME" ]; then
  JAVA="$JAVA_HOME/bin/java"
else
  JAVA="java"
fi
CPUS="${BENCHMARK_CPUS:-6-8}"
RTT_CPUS="${BENCHMARK_RTT_CPUS:-6-11,18-23}"
# the OTLP collector and the micrometros consumer. The callback benchmark needs them on the engine's die: from another one,
# the consumer slows down the recordings
HELPER_CPUS="${BENCHMARK_HELPER_CPUS:-9-11}"
RTT_HELPER_CPUS="${BENCHMARK_RTT_HELPER_CPUS:-0-5}"
{
  echo "callback benchmark on processors $CPUS, its helper JVMs on $HELPER_CPUS"
  echo "load benchmark on processors $RTT_CPUS, its helper JVMs on $RTT_HELPER_CPUS"
  uname -srm
  "$JAVA" -version 2>&1
  lscpu
  lscpu --extended
  grep MemTotal /proc/meminfo
  echo "scaling governor: $(cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor 2>/dev/null | sort | uniq -c | xargs)"
  echo "transparent huge pages: $(cat /sys/kernel/mm/transparent_hugepage/enabled)"
} > "results/Monitoring-machine-${DATE}.txt"
BENCHMARK_HELPER_CPUS="$HELPER_CPUS" taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -rff "results/jmh-result-MonitoringCallbackBenchmark-${DATE}.json" MonitoringCallbackBenchmark "$@"
BENCHMARK_HELPER_CPUS="$RTT_HELPER_CPUS" taskset -c "$RTT_CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -rff "results/jmh-result-MonitoringLoadBenchmark-${DATE}.json" -prof org.lolaf.staffix.benchmarks.impl.LoadCostsProfiler MonitoringLoadBenchmark "$@" 2>&1 | tee "results/MonitoringLoadBenchmark-${DATE}.log"

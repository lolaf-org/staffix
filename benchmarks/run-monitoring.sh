#!/bin/bash
DATE=$(date +%Y-%m-%d)
if [ -n "$JAVA_HOME" ]; then
  JAVA="$JAVA_HOME/bin/java"
else
  JAVA="java"
fi
CPUS="${BENCHMARK_CPUS:-6-11}"
RTT_CPUS="${BENCHMARK_RTT_CPUS:-6-11,18-23}"
# the OTLP collector and the micrometros consumer: none of the processors above, nor their hyperthreads
export BENCHMARK_HELPER_CPUS="${BENCHMARK_HELPER_CPUS:-0-5}"
{
  echo "callback benchmark on processors $CPUS, load benchmark on $RTT_CPUS, helper JVMs on $BENCHMARK_HELPER_CPUS"
  uname -srm
  "$JAVA" -version 2>&1
  lscpu
  lscpu --extended
  grep MemTotal /proc/meminfo
  echo "scaling governor: $(cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor 2>/dev/null | sort | uniq -c | xargs)"
  echo "transparent huge pages: $(cat /sys/kernel/mm/transparent_hugepage/enabled)"
} > "results/Monitoring-machine-${DATE}.txt"
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -rff "results/jmh-result-MonitoringCallbackBenchmark-${DATE}.json" MonitoringCallbackBenchmark "$@"
taskset -c "$RTT_CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -rff "results/jmh-result-MonitoringLoadBenchmark-${DATE}.json" -prof org.lolaf.staffix.benchmarks.impl.LoadCostsProfiler MonitoringLoadBenchmark "$@" 2>&1 | tee "results/MonitoringLoadBenchmark-${DATE}.log"

DATE=$(date +%Y-%m-%d)
if [ -n "$JAVA_HOME" ]; then
  JAVA="$JAVA_HOME/bin/java"
else
  JAVA="java"
fi
CPUS="${BENCHMARK_CPUS:-6-11}"
RTT_CPUS="${BENCHMARK_RTT_CPUS:-6-11,18-23}"
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc FloatSerDeBenchmark
mv jmh-result.json "jmh-result-FloatSerDeBenchmark-${DATE}.json"
mv "jmh-result-FloatSerDeBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc IntSerDeBenchmark
mv jmh-result.json "jmh-result-IntSerDeBenchmark-${DATE}.json"
mv "jmh-result-IntSerDeBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc LongSerDeBenchmark
mv jmh-result.json "jmh-result-LongSerDeBenchmark-${DATE}.json"
mv "jmh-result-LongSerDeBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc ClockBenchmark
mv jmh-result.json "jmh-result-ClockBenchmark-${DATE}.json"
mv "jmh-result-ClockBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc IdGenerationBenchmark
mv jmh-result.json "jmh-result-IdGenerationBenchmark-${DATE}.json"
mv "jmh-result-IdGenerationBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc FixMessageParserBenchmark
mv jmh-result.json "jmh-result-FixMessageParserBenchmark-${DATE}.json"
mv "jmh-result-FixMessageParserBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc NoOpMessagesStoreBenchmark
mv jmh-result.json "jmh-result-NoOpMessagesStoreBenchmark-${DATE}.json"
mv "jmh-result-NoOpMessagesStoreBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc MemoryMessagesStoreBenchmark
mv jmh-result.json "jmh-result-MemoryMessagesStoreBenchmark-${DATE}.json"
mv "jmh-result-MemoryMessagesStoreBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc FileMessagesStoreBenchmark
mv jmh-result.json "jmh-result-FileMessagesStoreBenchmark-${DATE}.json"
mv "jmh-result-FileMessagesStoreBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc AsyncMessagesStoreBenchmark
mv jmh-result.json "jmh-result-AsyncMessagesStoreBenchmark-${DATE}.json"
mv "jmh-result-AsyncMessagesStoreBenchmark-${DATE}.json" results
taskset -c "$RTT_CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc FixEngineRTTBenchmark
mv jmh-result.json "jmh-result-FixEngineRTTBenchmark-${DATE}.json"
mv "jmh-result-FixEngineRTTBenchmark-${DATE}.json" results
taskset -c "$RTT_CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc HaRttBenchmark
mv jmh-result.json "jmh-result-HaRttBenchmark-${DATE}.json"
mv "jmh-result-HaRttBenchmark-${DATE}.json" results
taskset -c "$RTT_CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc HaRttBenchmark -p followerStore=FOLLOWER_MEMORY -p replicationWaiting=SENDER_SPIN,SENDER_WAITER_SPIN,ALL_SPIN
mv jmh-result.json "jmh-result-HaRttBenchmark-spinning-${DATE}.json"
mv "jmh-result-HaRttBenchmark-spinning-${DATE}.json" results
taskset -c "$RTT_CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc HaLoadBenchmark 2>&1 | tee "results/HaLoadBenchmark-${DATE}.log"
mv jmh-result.json "jmh-result-HaLoadBenchmark-${DATE}.json"
mv "jmh-result-HaLoadBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc OtlpHttpSenderBenchmark
mv jmh-result.json "jmh-result-OtlpHttpSenderBenchmark-${DATE}.json"
mv "jmh-result-OtlpHttpSenderBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc OtlpTracingExportBenchmark
mv jmh-result.json "jmh-result-OtlpTracingExportBenchmark-${DATE}.json"
mv "jmh-result-OtlpTracingExportBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc OtlpGrpcSenderBenchmark
mv jmh-result.json "jmh-result-OtlpGrpcSenderBenchmark-${DATE}.json"
mv "jmh-result-OtlpGrpcSenderBenchmark-${DATE}.json" results
taskset -c "$CPUS" "$JAVA" -jar target/benchmarks.jar -rf json -prof gc AdminApiStatusBenchmark
mv jmh-result.json "jmh-result-AdminApiStatusBenchmark-${DATE}.json"
mv "jmh-result-AdminApiStatusBenchmark-${DATE}.json" results
./run-monitoring.sh
#"$JAVA" -jar target/benchmarks.jar -rf json -prof gc -prof jfr

#!/bin/bash
. "$(dirname "$0")/common.sh"
JAVA_MAJOR=$("$JAVA" -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version/ {print $2}')
if [ "$JAVA_MAJOR" -lt 17 ]; then
  exit 0
fi
RTT="-p mode=SYNC_APPLIED -p followerStore=FOLLOWER_MEMORY -p busySession=NO_BUSY_SESSION -p replicationWaiting=BACKOFF,ALL_SPIN"
run_benchmark "$RTT_CPUS" HaRttBenchmark-encryption-PROVIDER_JDK HaRttBenchmark $RTT -p encryption=CLEAR,AES_GCM_256,AES_CTR_HMAC_SHA256,CHACHA20_HMAC_SHA256 -p messageEncryption=ENCRYPTED_MESSAGES,UNENCRYPTED_MESSAGES "$@"
run_benchmark "$RTT_CPUS" HaRttBenchmark-encryption-PROVIDER_CORRETTO HaRttBenchmark $RTT -p provider=PROVIDER_CORRETTO -p encryption=AES_GCM_128,AES_GCM_256 "$@"
run_benchmark "$RTT_CPUS" HaLoadBenchmark-encryption HaLoadBenchmark -p sessions=SESSIONS_16 -p mode=SYNC_RECEIVED -p rate=RATE_10000_PER_S,RATE_50000_PER_S,RATE_200000_PER_S -p encryption=CLEAR,AES_GCM_256,AES_CTR_HMAC_SHA256 "$@" 2>&1 | tee "results/HaLoadBenchmark-encryption-${DATE}.log"

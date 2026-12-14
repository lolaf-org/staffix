#!/bin/bash
. "$(dirname "$0")/common.sh"
run_benchmark "$RTT_CPUS" HaRttBenchmark HaRttBenchmark "$@"
run_benchmark "$RTT_CPUS" HaRttBenchmark-spinning HaRttBenchmark -p followerStore=FOLLOWER_MEMORY -p replicationWaiting=SENDER_SPIN,SENDER_WAITER_SPIN,ALL_SPIN "$@"
run_benchmark "$RTT_CPUS" HaLoadBenchmark HaLoadBenchmark "$@" 2>&1 | tee "results/HaLoadBenchmark-${DATE}.log"

#!/bin/bash
cd "$(dirname "$0")" || exit 1
export BENCHMARK_DATE=$(date +%Y-%m-%d)
./run-micro.sh
./run-stores.sh
./run-pipeline.sh
./run-staffix-rtt.sh
./run-ha.sh
./run-otlp.sh
./run-admin-api.sh
./run-monitoring.sh

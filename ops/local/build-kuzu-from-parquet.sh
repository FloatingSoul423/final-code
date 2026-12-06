#!/usr/bin/env bash
# Universal Kuzu build + 5s disk/RAM monitor + query benchmark script.
# Works identically for Oracle Cloud 5M L4 (DATA_DIR=~/data_5m) and Huawei Cloud 100M
# (DATA_DIR=/data/parquet_full) by swapping only environment variables.
set -euo pipefail

DATA_DIR="${DATA_DIR:-$HOME/data_5m}"
SNAPSHOT_ROOT="${SNAPSHOT_ROOT:-$HOME/data_5m_kuzu}"
KUZU_BUFFER_POOL_GB="${KUZU_BUFFER_POOL_GB:-10}"
BUILD_THREADS="${BUILD_THREADS:-4}"
PG_WORK_MEM_MB="${PG_WORK_MEM_MB:-128}"
JVM_XMX="${JVM_XMX:-4g}"
KUZU_FTS_COLUMNS="${KUZU_FTS_COLUMNS:-title,abstract_text}"
KUZU_VECTOR_CACHE_EMBEDDINGS="${KUZU_VECTOR_CACHE_EMBEDDINGS:-false}"
QUERY_JAR="${QUERY_JAR:?Set QUERY_JAR to packaged query-service-0.2.0.jar}"
DISK_LOG="${DISK_LOG:-$SNAPSHOT_ROOT/build_disk.log}"

BUFFER_MIB=$((KUZU_BUFFER_POOL_GB * 1024))
mkdir -p "$SNAPSHOT_ROOT"

echo "=== Kuzu Universal Build Config ==="
echo "DATA_DIR=$DATA_DIR"
echo "SNAPSHOT_ROOT=$SNAPSHOT_ROOT"
echo "KUZU_BUFFER_POOL_GB=$KUZU_BUFFER_POOL_GB (${BUFFER_MIB} MiB)"
echo "BUILD_THREADS=$BUILD_THREADS"
echo "PG_WORK_MEM_MB=$PG_WORK_MEM_MB"
echo "KUZU_FTS_COLUMNS=$KUZU_FTS_COLUMNS"
echo "KUZU_VECTOR_CACHE_EMBEDDINGS=$KUZU_VECTOR_CACHE_EMBEDDINGS"
echo "QUERY_JAR=$QUERY_JAR"
echo "DISK_LOG=$DISK_LOG"

BASE_USED_MB=$(df -BM --output=used "$SNAPSHOT_ROOT" | tail -n 1 | tr -dc '0-9')
BASE_AVAIL_MB=$(df -BM --output=avail "$SNAPSHOT_ROOT" | tail -n 1 | tr -dc '0-9')
echo "timestamp,root_used_MB,root_avail_MB,snapshot_dir_MB,mem_used_MB,swap_used_MB" > "$DISK_LOG"

monitor_disk() {
  while true; do
    ts=$(date +%H:%M:%S)
    used=$(df -BM --output=used "$SNAPSHOT_ROOT" | tail -n 1 | tr -dc '0-9')
    avail=$(df -BM --output=avail "$SNAPSHOT_ROOT" | tail -n 1 | tr -dc '0-9')
    sdir=$(du -sm "$SNAPSHOT_ROOT" 2>/dev/null | awk '{print $1}')
    mem=$(free -m | awk '/^Mem:/{print $3}')
    swp=$(free -m | awk '/^Swap:/{print $3}')
    echo "${ts},${used},${avail},${sdir:-0},${mem:-0},${swp:-0}" >> "$DISK_LOG"
    sleep 5
  done
}

monitor_disk &
MON_PID=$!
trap 'kill "$MON_PID" 2>/dev/null || true' EXIT

echo "=== Phase 1: KuzuSnapshotBuilder build ==="
T0=$(date +%s)
SNAPSHOT_ID=$(java "-Xmx${JVM_XMX}" \
  "-Dkuzu.fts.columns=${KUZU_FTS_COLUMNS}" \
  "-Dkuzu.vector.cacheEmbeddings=${KUZU_VECTOR_CACHE_EMBEDDINGS}" \
  -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp "$QUERY_JAR" org.springframework.boot.loader.launch.PropertiesLauncher \
  build "$SNAPSHOT_ROOT" "$DATA_DIR" "$BUFFER_MIB" "$BUILD_THREADS")
T1=$(date +%s)
echo "SNAPSHOT_ID=$SNAPSHOT_ID (build elapsed $((T1 - T0))s)"

echo "=== Phase 2: KuzuSnapshotBuilder publish ==="
java "-Xmx${JVM_XMX}" \
  -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp "$QUERY_JAR" org.springframework.boot.loader.launch.PropertiesLauncher \
  publish "$SNAPSHOT_ROOT" "$SNAPSHOT_ID" "$BUFFER_MIB"
T2=$(date +%s)
echo "Published active snapshot in $((T2 - T1))s"

kill "$MON_PID" 2>/dev/null || true
wait "$MON_PID" 2>/dev/null || true

STEADY_KB=$(du -sk "$SNAPSHOT_ROOT/$SNAPSHOT_ID" | awk '{print $1}')
STEADY_GB=$(awk "BEGIN{printf \"%.4f\", $STEADY_KB / 1048576}")
PEAK_USED_MB=$(awk -F, 'NR>1 && $2>m {m=$2} END{print m+0}' "$DISK_LOG")
PEAK_SDIR_MB=$(awk -F, 'NR>1 && $4>m {m=$4} END{print m+0}' "$DISK_LOG")
PEAK_MEM_MB=$(awk -F, 'NR>1 && $5>m {m=$5} END{print m+0}' "$DISK_LOG")
PEAK_DELTA_MB=$((PEAK_USED_MB - BASE_USED_MB))
if [ "$PEAK_DELTA_MB" -lt 0 ]; then PEAK_DELTA_MB=0; fi
PEAK_DELTA_GB=$(awk "BEGIN{printf \"%.4f\", $PEAK_DELTA_MB / 1024}")

echo "=== Phase 3: Read-only 5M/100M query latency benchmark ==="
java "-Xmx${JVM_XMX}" \
  -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp "$QUERY_JAR" org.springframework.boot.loader.launch.PropertiesLauncher \
  bench "$SNAPSHOT_ROOT" "$BUFFER_MIB"

echo "=== Disk & Memory Summary ==="
echo "BASE_USED_MB=$BASE_USED_MB"
echo "BASE_AVAIL_MB=$BASE_AVAIL_MB"
echo "STEADY_SNAPSHOT_GB=$STEADY_GB"
echo "PEAK_ROOT_USED_MB=$PEAK_USED_MB"
echo "PEAK_DISK_DELTA_MB=$PEAK_DELTA_MB (${PEAK_DELTA_GB} GB)"
echo "PEAK_SNAPSHOT_DIR_MB=$PEAK_SDIR_MB"
echo "PEAK_MEM_USED_MB=$PEAK_MEM_MB"
echo "TOTAL_BUILD_SECONDS=$((T1 - T0))"
echo "TOTAL_PUBLISH_SECONDS=$((T2 - T1))"

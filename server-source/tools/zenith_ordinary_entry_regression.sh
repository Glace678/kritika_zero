#!/usr/bin/env bash
# 【模块职责】用本轮构建和授权静态数据验证正常入场及重开。
# 【上游入口与下游输出】读取指定 JDK、JAR、静态库和投影，输出逐轮本机日志。
# 【线程模型与不变量】串行验证，每轮新建一份合成测试库，不打开真实玩家库。
# 【安全修改指南】只删除本脚本刚创建、用完并已核实的独立测试 DB。
set -euo pipefail
if [[ $# -ne 9 ]]; then
  printf 'Usage: %s java-home server-jar server-jar-sha256 dependency-dir trusted-seed static-resource projected-runtime work expected-legacy-monitor\n' "$0" >&2
  exit 64
fi
D=$(cd -- "$(dirname -- "$0")" && pwd)
J=$(realpath "$1")/bin
B=$(realpath "$2")
PIN=$3
LIB=$(realpath "$4")
SEED=$(realpath "$5")
ORIGINAL=$(realpath "$6")
RUNTIME=$(realpath "$7")
WORK=$(realpath "$8")
LEGACY=$9
[[ $LEGACY = true || $LEGACY = false ]]
[[ $(sha256sum "$B" | cut -d ' ' -f 1) = "$PIN" ]]
[[ $(sha256sum "$SEED" | cut -d ' ' -f 1) = 704d90b306d3142684ec462769dac47a301d222a715934aa9ca1499dc8ac0b07 ]]
[[ "$WORK/" != "$ORIGINAL/"* && "$WORK/" != "$RUNTIME/"* ]]
R=$(mktemp -d "$WORK/ordinary-entry-cold-XXXXXX")
mkdir -p "$R/classes" "$R/tmp" "$R/logs"
SRC="$D/../src/test/java/org/jfzr/data/OrdinaryRoomRestartOwnerRegression.java"
CP="$B:$LIB/*"
{
  sha256sum "$SRC" "$B" "$SEED"
  find "$LIB" -maxdepth 1 -type f -name '*.jar' -print0 | sort -z | xargs -0 -r sha256sum
} > "$R/logs/build-input-sha256.txt"
"$J/javac" -J-Xmx512m --release 21 -encoding UTF-8 -cp "$CP" -d "$R/classes" "$SRC" > "$R/logs/compile.log" 2>&1
for run in 1 2 3; do
  S=$(mktemp -d "$R/owned-loop-XXXXXX")
  "$J/java" -Xms256m -Xmx768m -XX:-UsePerfData -XX:ActiveProcessorCount=2 \
    "-Djava.io.tmpdir=$R/tmp" "-Djfzr.log.dir=$R/logs" "-Dfixture.entryLegacy=$LEGACY" \
    -cp "$R/classes:$CP" org.jfzr.data.OrdinaryRoomRestartOwnerRegression \
    "$SEED" "$S" "$ORIGINAL" "$RUNTIME" > "$R/logs/run-$run.log" 2>&1
  sha256sum "$S/test-only.db" >> "$R/logs/generated-db-sha256.txt"
  # A successful closed scratch database is a fully reproducible disposable copy.
  [[ $(find "$S" -mindepth 1 -maxdepth 1 -type f -printf '%f\n') = test-only.db ]]
  rm -- "$S/test-only.db"
  rmdir -- "$S"
done
printf '%s\n' "$R/logs"

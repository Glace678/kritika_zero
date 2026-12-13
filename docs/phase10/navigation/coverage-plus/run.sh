#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 4 ]; then
    printf '%s\n' 'Usage: run.sh SERVER_ROOT WATER_ZONES_JSON PREVIOUS_JSON OUTPUT_DIR' >&2
    exit 2
fi

server=$(realpath "$1")
zones=$(realpath "$2")
previous=$(realpath "$3")
mkdir "$4"
output=$(realpath "$4")
here=$(cd "$(dirname "$0")" && pwd)
phys="$server/server-source/src/main/java/org/jfzr/physics"
mkdir -p "$output/classes"
"${JAVAC:-javac}" --release 21 -Xlint:all -Werror -d "$output/classes" \
    "$phys"/{Vec,FluidDragModel,WaterZoneInteractionService}.java \
    "$phys"/fluid/*.java "$phys"/navigation/*.java "$here/CoveragePlus.java"
"${JAVA:-java}" -Xmx384m -XX:ActiveProcessorCount=1 \
    -cp "$output/classes" CoveragePlus "$zones" > "$output/raw.txt"
"${PYTHON:-python3}" "$here/verify.py" \
    --zones "$zones" --previous "$previous" --raw "$output/raw.txt" --result "$output/result.json"

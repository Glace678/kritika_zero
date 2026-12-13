#!/usr/bin/env bash
# Compiles and runs the engine, real-input adapter, native parity, Decimal oracle and plots.
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
work=
output=
nav=
require_complete=false
forks=5
while (($#)); do
    case "$1" in
        --nav)
            nav=$2
            shift 2
            ;;
        --work)
            work=$2
            shift 2
            ;;
        --output)
            output=$2
            shift 2
            ;;
        --forks)
            forks=$2
            shift 2
            ;;
        --require-complete)
            require_complete=true
            shift
            ;;
        *)
            echo "Unexpected fluid verification argument: $1" >&2
            exit 2
            ;;
    esac
done
if [[ $require_complete == true && -z $nav ]]; then
    echo "--require-complete needs the original water_zones_nav.json path" >&2
    exit 2
fi
if [[ ! $forks =~ ^[1-9][0-9]*$ || $forks -gt 20 ]]; then
    echo "Expected between one and twenty benchmark forks" >&2
    exit 2
fi
if [[ -z $work ]]; then
    work=$(mktemp -d "${TMPDIR:-/tmp}/phase10-fluid.XXXXXXXX")
fi
if [[ -z $output ]]; then
    output="$work/output"
fi
mkdir -p "$work/classes" "$work/csv" "$output"
main="$repo/server-source/src/main/java/org/jfzr/physics"
tests="$repo/server-source/src/test/java"
javac --release 21 -Xlint:all -Werror -d "$work/classes" \
    "$main/Vec.java" "$main/FluidDragModel.java" "$main/WaterZoneInteractionService.java" \
    "$main"/fluid/*.java "$tests"/Phase10Fluid*.java
java -version > "$work/java.version" 2>&1
"${CXX:-g++}" --version > "$work/cpp.version"
"${CXX:-g++}" -std=c++20 -O3 -Wall -Wextra -Werror -ffp-contract=off -fno-fast-math \
    "$repo/physics_kernel/fluid/parity.cpp" -o "$work/parity"

jvm=(java -XX:+PerfDisableSharedMem -Xmx384m -cp "$work/classes")
"${jvm[@]}" Phase10FluidRegression "$work/csv" > "$work/regression.jsonl"
"${jvm[@]}" Phase10FluidLiveRegression > "$work/live.jsonl"
"${jvm[@]}" Phase10FluidParity > "$work/java.bin"
"$work/parity" > "$work/cpp.bin"
cmp "$work/java.bin" "$work/cpp.bin"

bench_jvm=("${jvm[@]}")
if [[ -n ${FLUID_PIN_CPU:-} ]]; then
    bench_jvm=(taskset -c "$FLUID_PIN_CPU" "${jvm[@]}")
fi
: > "$work/benchmark.jsonl"
for ((fork=0; fork<forks; fork++)); do
    "${bench_jvm[@]}" Phase10FluidRegression bench >> "$work/benchmark.jsonl"
done
"${bench_jvm[@]}" Phase10FluidRegression bench-frame >> "$work/benchmark.jsonl"

report_nav=()
if [[ -n $nav ]]; then
    strict_nav=()
    if [[ $require_complete == true ]]; then
        strict_nav=(23 18606)
    fi
    "${jvm[@]}" Phase10FluidNavRegression "$nav" "${strict_nav[@]}" > "$work/nav.jsonl"
    report_nav=(--nav "$nav")
fi

export MPLCONFIGDIR="$work/matplotlib"
export PYTHONDONTWRITEBYTECODE=1
python3 "$repo/tools/p10_fluid_results.py" "$work" "$output/benchmarks.json" "${report_nav[@]}"
python3 "$repo/tools/p10_fluid_plots.py" "$work/csv" "$output"
printf 'Raw simulations and logs: %s\n' "$work"

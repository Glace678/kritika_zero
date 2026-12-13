#!/usr/bin/env bash
# Offline verification. Java must be 21+ and C++20 must support strict binary64 operations.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ $# -ne 1 ]]; then
    printf 'usage: %s result-directory\n' "$0" >&2
    exit 2
fi
out="$1"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
scratch="$(mktemp -d "${TMPDIR:-/tmp}/p10-geometry.XXXXXXXX")"
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$scratch/classes"

java_bin="${JAVA:-java}"
javac_bin="${JAVAC:-javac}"
cxx_bin="${CXX:-g++}"

sources="$root/server-source/src/main/java/org/jfzr/physics"
tests="$root/server-source/src/test/java"
native="$root/physics_kernel/geometry"
"$javac_bin" -J-Xmx384m --release 21 -Xlint:all -Werror -d "$scratch/classes" \
    "$sources/Vec.java" "$sources/SweptColliderCCD.java" "$sources"/geometry/*.java "$tests"/Phase10Geometry*.java
flags=(-std=c++20 -O2 -ffp-contract=off -Wall -Wextra -Werror -pedantic)
"$cxx_bin" "${flags[@]}" "$native"/{geometry,epa,orient3,cases}.cpp -o "$scratch/geometry-cases"
"$cxx_bin" "${flags[@]}" "$native"/{geometry,bvh,orient3,bvh_bench}.cpp -o "$scratch/bvh-bench"

basic_java=("$java_bin" -XX:+PerfDisableSharedMem -Xmx384m -cp "$scratch/classes")
"${basic_java[@]}" Phase10GeometryLegacyRegression
"${basic_java[@]}" Phase10GeometrySceneRegression
"${basic_java[@]}" Phase10GeometryLayoutRegression > "$out/layout_parity.json"
python3 "$root/tools/p10_geometry_orient.py" --java "$java_bin" --classes "$scratch/classes" \
    --native "$scratch/geometry-cases" --output "$out/orientation_oracle.json"
python3 "$root/tools/p10_geometry_cases.py" --java "$java_bin" --classes "$scratch/classes" \
    --native "$scratch/geometry-cases" --output "$out/adversarial.json"

# Compile benchmark hot paths synchronously to keep compilation out of per-query wall tails.
bench_vm=(-XX:ActiveProcessorCount=2 -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500)
for workload in local long; do
    "${basic_java[@]}" "${bench_vm[@]}" Phase10GeometryBvhBench "$workload" \
        > "$out/bvh-java-${workload}-wall.csv"
    "$scratch/bvh-bench" "$workload" > "$out/bvh-cpp-${workload}-wall.csv"
    "${basic_java[@]}" "${bench_vm[@]}" Phase10GeometryBvhBench "$workload" cpu \
        > "$out/bvh-java-${workload}-cpu.csv"
    "$scratch/bvh-bench" "$workload" cpu > "$out/bvh-cpp-${workload}-cpu.csv"
done
python3 "$root/tools/p10_geometry_bench_report.py" "$out"

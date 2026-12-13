#!/usr/bin/env bash
# Requires JDK 21/25, Python 3.11+ with NumPy, SciPy and Matplotlib.
set -eu
if [ "$#" != 3 ]; then
    echo "usage: $0 /path/to/Resource /path/to/fresh-work /path/to/reports" >&2
    exit 2
fi
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
resource=$(realpath "$1")
mkdir "$2"
work=$(realpath "$2")
mkdir -p "$3"
reports=$(realpath "$3")
export MPLCONFIGDIR="$work/plot-config"
export PYTHONDONTWRITEBYTECODE=1
export OPENBLAS_NUM_THREADS=1
export OMP_NUM_THREADS=1
cd "$root"
python3 tools/p10_telemetry_profiles.py "$resource" "$work"
python3 server-source/test.py --skip-probes --build-dir "$work/reference"
classpath="$work/reference/server.jar:app/lib/*"
javac --release 21 -encoding UTF-8 -cp "$classpath" -d "$work" server-source/src/test/java/Phase10Telemetry*.java
java -Xmx512m -cp "$work:$classpath" -ea Phase10TelemetryRegression "$work/profiles.tsv" "$work"
python3 tools/p10_telemetry_verify.py "$work" "$reports"

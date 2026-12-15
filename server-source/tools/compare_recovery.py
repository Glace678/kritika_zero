# 【模块职责】编译结果与原始 18 个未改探针双向比对；空集不是通过。
# 【上游入口与下游输出】test.py → 经哈希校验的独立原始归档与新构建 → 每项比较回执。
# 【线程模型与不变量】单进程串行运行；仅接受固定原始归档，临时类目录完全隔离。
# 【安全修改指南（供人类与轻量 AI 阅读）】设置 JFZR_ORIGINAL_PROBE_JAR 和 JFZR_PROBE_JAVA 后运行 test.py --require-probes。
"""Run original, unmodified binary probes against original and source-built classes."""

import argparse
import hashlib
import tempfile
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SER = ROOT.parent


ORIGINAL_SHA256 = "71172101d3b7cbc3ed80f2ca027c09e87a8b3e0f1d29aa7926a08ad48f2b34dd"


def original_probes():
    """Bind both halves of the comparison to the same unmodified historical reference."""
    reference = Path(os.environ.get("JFZR_ORIGINAL_PROBE_JAR", SER / "app/server.jar")).resolve()
    if not reference.is_file():
        raise SystemExit("Missing reference; set JFZR_ORIGINAL_PROBE_JAR to the original T*.class JAR")
    with reference.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    if digest != ORIGINAL_SHA256:
        raise SystemExit(
            f"Reference SHA-256 {digest} is not the original 18-probe archive. "
            "Set JFZR_ORIGINAL_PROBE_JAR; never overwrite app/server.jar for this check."
        )
    return reference


def extract_probes(reference, output):
    with zipfile.ZipFile(reference) as archive:
        names = [
            n for n in archive.namelist() if "/" not in n and n.startswith("T") and n.endswith(".class")
        ]
        if len(names) != 18 or len(set(names)) != 18:
            raise SystemExit("The original 18 distinct probe classes are required")
        for name in names:
            (output / name).write_bytes(archive.read(name))
    return names


def find_java():
    override = os.environ.get("JFZR_PROBE_JAVA")
    if override:
        if not Path(override).is_file():
            raise SystemExit(
                "JFZR_PROBE_JAVA must name the Java executable (25+ for the imported probes)"
            )
        return override
    if os.name == "nt":
        bundled = SER / "runtime/bin/java.exe"
        if bundled.is_file():
            return str(bundled)
    jdk = os.environ.get("JAVA_HOME")
    if jdk:
        exe = Path(jdk) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if exe.is_file():
            return str(exe)
    java = shutil.which("java")
    if not java:
        raise SystemExit("Java 21+ runtime required")
    return java


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--jar", default=str(ROOT / "build/server.jar"))
    args = ap.parse_args()

    java = find_java()
    new_jar = Path(args.jar).resolve()
    reference = original_probes()
    scratch = tempfile.TemporaryDirectory(prefix="golden-probes-", dir=new_jar.parent)
    probes_dir = Path(scratch.name)
    test_run = ROOT / "test-run"
    test_run.mkdir(parents=True, exist_ok=True)

    names = extract_probes(reference, probes_dir)

    # Identical VM linkage failures are not successful compatibility probes.
    required = max(int.from_bytes((probes_dir / n).read_bytes()[6:8], "big") for n in names) - 44
    version = subprocess.run(
        [java, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=True
    )
    match = re.search(r'version "(?:1\.)?(\d+)', version.stdout)
    if not match or int(match.group(1)) < required:
        raise SystemExit(
            f"Original probes require Java {required}+; set JFZR_PROBE_JAVA (the build may still target Java 21)."
        )
    lib_jars = [str(p) for p in sorted((SER / "app/lib").glob("*.jar"))]
    results = []
    for name in names:
        outputs = []
        for jar in [reference, new_jar]:
            cp = os.pathsep.join([str(probes_dir), str(jar)] + lib_jars)
            result = subprocess.run(
                [java, "-Xmx256m", "-Dsingleplayer.rebalance.enabled=false", "-cp", cp, name[:-6]],
                cwd=test_run,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=15,
            )
            # Stack line numbers differ between source recovery and the old binary.
            text = result.stdout.decode("utf-8", errors="replace")
            text = re.sub(r"(?m)^\d{2}:\d{2}:\d{2}\.\d{3} ", "", text)
            text = re.sub(r"\((\w+\.java):\d+\)", r"(\1)", text)
            outputs.append((result.returncode, text))
        expected = 1 if name == "TA.class" else 0
        no_linkage_error = all(
            not any(
                err in output
                for err in ("UnsupportedClassVersionError", "NoClassDefFoundError", "LinkageError")
            )
            for _, output in outputs
        )
        equal = outputs[0] == outputs[1] and outputs[0][0] == expected and no_linkage_error
        results.append(
            {
                "probe": name[:-6],
                "equal": equal,
                "original_exit": outputs[0][0],
                "new_exit": outputs[1][0],
            }
        )
        if not equal:
            for label, output in zip(["original", "new"], outputs):
                (new_jar.parent / f"{name[:-6]}-{label}.txt").write_text(output[1], encoding="utf-8")
    scratch.cleanup()
    print(json.dumps(results, indent=2))
    (test_run / "recovery-comparison.json").write_text(json.dumps(results, indent=2), encoding="utf-8")
    raise SystemExit(0 if all(r["equal"] for r in results) else 1)


if __name__ == "__main__":
    main()

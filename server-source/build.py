"""Build all server classes from source; no original server.jar on classpath.

Supports Windows and Linux:
- Uses JDK 21+ javac/jar when available (JAVA_HOME or PATH).
- Falls back to Eclipse ECJ (ECJ_JAR env or tools/ecj*.jar) + Python zipfile
  so JRE-only Linux environments (e.g. Debian OpenJDK 21 JRE) can compile too.
"""

import argparse
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
SER = ROOT.parent


def find_java():
    if os.name == "nt":
        bundled = SER / "runtime/bin/java.exe"
        if bundled.is_file():
            return str(bundled)
    jdk = os.environ.get("JAVA_HOME")
    if jdk:
        exe = Path(jdk) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if exe.is_file():
            return str(exe)
    return shutil.which("java")


def find_javac():
    jdk = os.environ.get("JAVA_HOME")
    if jdk:
        exe = Path(jdk) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
        if exe.is_file():
            return str(exe)
    return shutil.which("javac")


def find_jar(javac_path):
    if javac_path:
        sibling = Path(javac_path).with_name("jar.exe" if os.name == "nt" else "jar")
        if sibling.is_file():
            return str(sibling)
    return shutil.which("jar")


def find_ecj():
    env_ecj = os.environ.get("ECJ_JAR")
    if env_ecj and Path(env_ecj).is_file():
        return str(Path(env_ecj).resolve())
    for pattern in ("tools/ecj*.jar", "../app/lib/ecj*.jar"):
        matches = sorted(ROOT.glob(pattern))
        if matches:
            return str(matches[0].resolve())
    return None


def lib_classpath():
    jars = sorted((SER / "app/lib").glob("*.jar"))
    return os.pathsep.join(str(p) for p in jars)


def pack_jar_python(out_dir: Path, target: Path, main_class: str):
    manifest = f"Manifest-Version: 1.0\r\nMain-Class: {main_class}\r\n\r\n".encode("utf-8")
    with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("META-INF/MANIFEST.MF", manifest)
        for p in sorted(out_dir.rglob("*")):
            if p.is_file():
                rel = p.relative_to(out_dir).as_posix()
                if rel.upper() == "META-INF/MANIFEST.MF":
                    continue
                zf.write(p, rel)


def publish_jar(classes: Path, resources: Path, target: Path, jar_bin):
    """Package this compile and the current resource tree; leave the previous JAR intact on failure."""
    with tempfile.TemporaryDirectory(prefix=".jar-stage-", dir=target.parent) as work:
        stage = Path(work) / "entries"
        shutil.copytree(resources, stage)
        for cls in classes.rglob("*.class"):
            dest = stage / cls.relative_to(classes)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(cls, dest)
        candidate = Path(work) / "candidate.jar"
        if jar_bin:
            subprocess.run(
                [
                    jar_bin,
                    "--create",
                    "--file",
                    str(candidate),
                    "--main-class",
                    "org.jfzr.ServerEntry",
                    "-C",
                    str(stage),
                    ".",
                ],
                check=True,
            )
        else:
            pack_jar_python(stage, candidate, "org.jfzr.ServerEntry")
        os.replace(candidate, target)


def prepare_compile_inputs(build_dir):
    out = build_dir / "classes"
    out.mkdir(parents=True, exist_ok=True)
    # Clean only generated class files inside this build directory.
    for old in out.rglob("*.class"):
        old.unlink()

    files = sorted((ROOT / "src/main/java").rglob("*.java"))
    args_file = build_dir / "sources.args"
    args_file.write_text(
        "\n".join('"' + str(p).replace("\\", "/") + '"' for p in files), encoding="utf-8"
    )
    return out, files, args_file


def compiler_command(out, args_file):
    cp = lib_classpath()
    javac = find_javac()
    ecj = None if javac else find_ecj()

    if javac:
        cmd = [
            javac,
            "-J-Duser.language=en",
            "-J-Duser.country=US",
            "-J-Dfile.encoding=UTF-8",
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-Xmaxerrs",
            "5000",
            "-cp",
            cp,
            "-d",
            str(out),
            "@" + str(args_file),
        ]
    elif ecj:
        java = find_java()
        if not java:
            raise SystemExit("Java 21+ runtime required to run ECJ compiler")
        cmd = [
            java,
            "-Xmx1024m",
            "-Dfile.encoding=UTF-8",
            "-jar",
            ecj,
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-nowarn",
            "-cp",
            cp,
            "-d",
            str(out),
            "@" + str(args_file),
        ]
    else:
        raise SystemExit(
            "JDK 21+ javac or ECJ jar required: install JDK 21 (JAVA_HOME / PATH), "
            "or place Eclipse ecj.jar at server-source/tools/ecj.jar (or set ECJ_JAR)."
        )
    return cmd, javac


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument(
        "--build-dir",
        default=str(ROOT / "build"),
        help="Output directory for classes, compile.log, and server.jar",
    )
    cli = ap.parse_args()

    build_dir = Path(cli.build_dir).resolve()
    out, files, args_file = prepare_compile_inputs(build_dir)
    cmd, javac = compiler_command(out, args_file)
    result = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    log = result.stdout.decode("utf-8", errors="replace")
    (build_dir / "compile.log").write_text(log, encoding="utf-8")
    if result.returncode:
        sys.stdout.buffer.write(result.stdout)
        return result.returncode

    resources = ROOT / "src/main/resources"
    target = build_dir / "server.jar"
    publish_jar(out, resources, target, find_jar(javac))
    # Keep the loose classpath for local tooling. It is not the source of packaged resources.
    shutil.copytree(resources, out, dirs_exist_ok=True)

    print(f"BUILD OK: {len(files)} sources, {len(list(out.rglob('*.class')))} classes")
    print(str(target))
    return 0


if __name__ == "__main__":
    sys.exit(main())

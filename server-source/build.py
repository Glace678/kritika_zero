"""【模块职责】编译独立服务端源码并原子发布 JAR，显式固定时基时按稳定顺序写归档。
【上游入口与下游输出】命令行或冷演练传入构建目录；输出日志、类文件与可运行包，不链接原版 server.jar。
【线程模型与不变量】单次调用拥有独立构建目录；所有成员写好后才替换目标，不支持多进程共用目录。
【安全修改指南（供人类与轻量 AI 阅读）】保留原模式和无 JDK 的 ECJ 路径；同时测试资源删除、写入中断和跨时间构建。

Build all server classes from source; no original server.jar on classpath.

Supports Windows and Linux:
- Uses JDK 21+ javac/jar when available (JAVA_HOME or PATH).
- Falls back to Eclipse ECJ (ECJ_JAR env or tools/ecj*.jar) + Python zipfile
  so JRE-only Linux environments (e.g. Debian OpenJDK 21 JRE) can compile too.
- An explicit SOURCE_DATE_EPOCH packages the same inputs with portable ZIP metadata.
  Leaving it unset preserves both legacy backends and their checks.
"""

import argparse
from contextlib import closing
import hashlib
import sqlite3
from datetime import datetime, timedelta, timezone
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
            if not p.is_file():
                continue
            rel = p.relative_to(out_dir).as_posix()
            if rel.upper() != "META-INF/MANIFEST.MF":
                zf.write(p, rel)


def release_stamp(value):
    """Use UTC, clip pre-1980 inputs to ZIP's epoch, encode the DOS format's two-second resolution."""
    if value is None:
        return None
    if not 1 <= len(value) <= 10 or not value.isascii() or not value.isdecimal():
        raise ValueError("SOURCE_DATE_EPOCH must contain decimal Unix seconds")
    seconds = int(value)
    if seconds > 4_354_819_199:
        raise ValueError("SOURCE_DATE_EPOCH outside ZIP timestamp range")
    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
    moment = epoch + timedelta(seconds=max(seconds, 315_532_800) & ~1)
    return moment.timetuple()[:6]


def zip_identity(name, stamp, directory):
    entry = zipfile.ZipInfo(name, date_time=stamp)
    entry.create_system = 3
    if directory:
        entry.external_attr = (0o40755 << 16) | 0x10
    else:
        entry.external_attr = 0o100644 << 16
        entry.compress_type = zipfile.ZIP_DEFLATED
    return entry


def stamped_members(stage, classes):
    """Map final archive names to their sources; .class output wins over a resource file."""
    members = {path.relative_to(stage): path for path in stage.rglob("*")}
    directories = {name: name for name, path in members.items() if path.is_dir()}
    directories[Path(".")] = Path(".")
    for cls in classes.rglob("*.class"):
        relative = cls.relative_to(classes)
        parent = Path(".")
        for part in relative.parts[:-1]:
            name = parent / part
            if name not in directories:
                if name in members:
                    raise NotADirectoryError(stage / name)
                directories[name] = name
                members[name] = None
            parent = directories[name]
        name = parent / relative.name
        if name in directories or cls.is_dir():
            raise IsADirectoryError(cls)
        members[name] = cls
    return members


def stable_jar(stage, classes, candidate, stamp):
    """Same payload bytes, Python and zlib yield one compressed JAR regardless of host mtimes or umask."""
    main = b"Manifest-Version: 1.0\r\nMain-Class: org.jfzr.ServerEntry\r\n\r\n"
    with zipfile.ZipFile(candidate, "x") as archive:
        archive.writestr(zip_identity("META-INF/", stamp, True), b"")
        archive.writestr(zip_identity("META-INF/MANIFEST.MF", stamp, False), main)
        members = stamped_members(stage, classes)
        for relative in sorted(members, key=lambda name: name.as_posix()):
            name = relative.as_posix()
            path = members[relative]
            if name.upper() in {"META-INF", "META-INF/MANIFEST.MF"}:
                continue
            if path is None or path.is_dir():
                archive.writestr(zip_identity(name + "/", stamp, True), b"")
                continue
            with path.open("rb") as source, archive.open(zip_identity(name, stamp, False), "w") as output:
                shutil.copyfileobj(source, output, length=1 << 20)


def key_rows(connection, table, fields):
    names = ",".join(fields)
    quoted = ",".join(f"quote({name})" for name in fields)
    rows = connection.execute(f"SELECT {quoted} FROM {table} ORDER BY {names}")
    values = ",".join("(" + ",".join(row) + ")" for row in rows)
    if values:
        return "VALUES " + values
    return "SELECT " + ",".join("NULL" for _ in fields) + " WHERE 0"


def write_purchase_seed_key_index(directory):
    """Derive a small exact key-only integrity query from the authored SQL, never from a player's DB."""
    seed = directory / "direct_purchase_business_defaults.sql"
    if not seed.is_file():
        return
    raw = seed.read_bytes()
    with closing(sqlite3.connect(":memory:")) as connection:
        connection.executescript(raw.decode("utf-8"))
        connection.executescript(
            """
            CREATE TABLE products(oid_product INTEGER PRIMARY KEY);
            INSERT INTO products SELECT oid_product FROM authored_direct_purchase_product;
            CREATE TABLE entries(ordinal INTEGER PRIMARY KEY);
            INSERT INTO entries SELECT ordinal FROM authored_direct_purchase_catalog_entry;
            CREATE TABLE relations(parent_oid_product INTEGER NOT NULL,ordinal INTEGER NOT NULL,
                                   PRIMARY KEY(parent_oid_product,ordinal));
            INSERT INTO relations SELECT parent_oid_product,ordinal FROM authored_direct_purchase_relation;
            CREATE TABLE seed_source(source_sha256 TEXT PRIMARY KEY, source_body_sha256 TEXT,
                                     entry_count INTEGER,product_count INTEGER);
            INSERT INTO seed_source SELECT * FROM authored_direct_purchase_seed_source;
            """
        )
        expected = connection.execute("""
            SELECT entry_count,product_count FROM seed_source
            WHERE entry_count=(SELECT count(*) FROM entries) AND product_count=(SELECT count(*) FROM products)
            """).fetchall()
        if len(expected) != 1 or connection.execute("SELECT count(*) FROM seed_source").fetchone() != (1,):
            raise ValueError("Authored direct-purchase seed counts disagree with its key index")
        products = key_rows(connection, "products", ("oid_product",))
        entries = key_rows(connection, "entries", ("ordinal",))
        relations = key_rows(connection, "relations", ("parent_oid_product", "ordinal"))
        marker = key_rows(connection, "seed_source",
                          ("source_sha256", "source_body_sha256", "entry_count", "product_count"))
    index = purchase_seed_query(raw, products, entries, relations, marker)
    (directory / "direct_purchase_seed_key_index.sql").write_bytes(index.encode("utf-8"))


def purchase_seed_query(raw, products, entries, relations, marker):
    return f"""-- direct-purchase-source-sha256 {hashlib.sha256(raw).hexdigest()}
WITH expected_product(oid_product) AS ({products}),
     expected_entry(ordinal) AS ({entries}),
     expected_relation(parent_oid_product,ordinal) AS ({relations}),
     expected_source(source_sha256,source_body_sha256,entry_count,product_count) AS ({marker})
SELECT EXISTS(SELECT 1 FROM direct_purchase_seed_source),
       EXISTS(SELECT 1 FROM expected_source authored JOIN direct_purchase_seed_source actual USING(source_sha256)),
       EXISTS(SELECT 1 FROM expected_source authored JOIN direct_purchase_seed_source actual USING(source_sha256)
              WHERE actual.source_body_sha256=authored.source_body_sha256
                AND actual.entry_count=authored.entry_count AND actual.product_count=authored.product_count),
       NOT EXISTS(SELECT 1 FROM expected_product authored WHERE NOT EXISTS(
                    SELECT 1 FROM direct_purchase_product actual WHERE actual.oid_product=authored.oid_product))
       AND NOT EXISTS(SELECT 1 FROM expected_entry authored WHERE NOT EXISTS(
                    SELECT 1 FROM direct_purchase_catalog_entry actual WHERE actual.ordinal=authored.ordinal))
       AND NOT EXISTS(SELECT 1 FROM expected_relation authored WHERE NOT EXISTS(
                    SELECT 1 FROM direct_purchase_relation actual WHERE actual.parent_oid_product=authored.parent_oid_product
                      AND actual.ordinal=authored.ordinal));
"""


def jar_class_members(classes: Path, stage: Path, ledger: Path):
    """Only new compiler outputs enter the JAR, never stale loose resources in classes/."""
    members = sorted(path.relative_to(classes) for path in classes.rglob("*.class"))
    directories = {member.parent for member in members}
    for directory in directories:
        (stage / directory).mkdir(parents=True, exist_ok=True)
    resources = {path.relative_to(stage) for path in stage.rglob("*.class")}
    for relative in resources.intersection(members):
        (stage / relative).unlink()  # The freshly compiled class wins this collision.
    names = [member.as_posix().replace("\\", "\\\\").replace('"', '\\"') for member in members]
    ledger.write_text("".join(f'"{name}"\n' for name in names), encoding="utf-8")


def publish_jar(classes: Path, resources: Path, target: Path, jar_bin, stamp=None):
    """Package this compile and the current resource tree; leave the previous JAR intact on failure."""
    with (
        tempfile.TemporaryDirectory(prefix="jf-") as work,
        tempfile.TemporaryDirectory(prefix=".jar-stage-", dir=target.parent) as publication,
    ):
        stage = Path(work) / "e"
        shutil.copytree(resources, stage)
        write_purchase_seed_key_index(stage)
        candidate = Path(publication).resolve() / "candidate.jar"
        if stamp is None and jar_bin:
            # jar reads the class files in place; the stage supplies resources and package directories.
            members = candidate.with_name("members.args")
            jar_class_members(classes, stage, members)
            subprocess.run(
                [jar_bin, "--create", "--file", str(candidate), "--main-class", "org.jfzr.ServerEntry",
                 "-C", str(stage), ".", "@" + str(members)],
                cwd=classes, check=True,
            )
        elif stamp is not None:
            stable_jar(stage, classes, candidate, stamp)
        else:
            for cls in classes.rglob("*.class"):
                dest = stage / cls.relative_to(classes)
                dest.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(cls, dest)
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

    stamp = release_stamp(os.environ.get("SOURCE_DATE_EPOCH"))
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
    publish_jar(out, resources, target, find_jar(javac), stamp)
    # Keep the loose classpath for local tooling. It is not the source of packaged resources.
    shutil.copytree(resources, out, dirs_exist_ok=True)
    write_purchase_seed_key_index(out)

    print(f"BUILD OK: {len(files)} sources, {len(list(out.rglob('*.class')))} classes")
    print(str(target))
    return 0


if __name__ == "__main__":
    sys.exit(main())

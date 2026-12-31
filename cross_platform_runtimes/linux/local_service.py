# 【模块职责】为已锁定的本地 Java 包生成独立的 Linux 启动计划。
# 【上游入口与下游输出】显式输入 OpenJDK 21、同版包、全新专用目录和三端口，输出预检或启动。
# 【线程模型与不变量】单进程、仅回环；不接受外部配置、存档、JVM 选项或网络控制接口。
# 【安全修改指南】不得跳过 Java 预检、导入/播种或默认目录全新校验；受控复用须验标记与权限，拒绝未知发行文件。

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import zipfile


SAFE_PATH = re.compile(r"/[A-Za-z0-9_./-]+")
JAVA_MAJOR = re.compile(r'JAVA_VERSION="21(?:\.[0-9]+)*(?:\+[^"]+)?"')
PORTS = ("worldstatus", "gateway", "game")
LOOPBACK = "127.0.0.1"
ENTRY = "org.jfzr.ServerEntry"
HISTORICAL_JAR = "358d8a47b5a53f92a80acfa1d5288c0b35218824e82f47f93c15f7a771f875d7"
CATALOG_BYTES = 907415552
CATALOG_SHA256 = "d13e909aef8f0268fdb70b418277a69def660258d987b052b2e43fc4dfe9a02a"
SOURCE_JAR = "server-source/build/server.jar"
BUNDLE_SHA256 = {
    "app/lib/logback-classic-1.6.3.jar":
        "beebede8db065fe1b72909ecc66bb49acda618901635d86c25fce14a5915e37e",
    "app/lib/logback-core-1.6.3.jar":
        "a6967a28c8b086dee75a694d2f6fb8830c71153539866d7d8af065c9b6df91e0",
    "app/lib/netty-buffer-4.2.5.Final.jar":
        "dd747c293bf682eafb2c39b1ef88661d03aed542d8408a69e78f7c06ce9bd57b",
    "app/lib/netty-common-4.2.5.Final.jar":
        "4b04c6f906908ea7100117d7529e055ba4e8facf626d3925295a2da223b13a4d",
    "app/lib/netty-resolver-4.2.5.Final.jar":
        "7fe46823602bb7e4e966f5d3097d499e639fb260ac6c2101ee000ba999561275",
    "app/lib/netty-transport-4.2.5.Final.jar":
        "02b4e9aace1260b10d00d7816fb42ea23fb05686ed7b7fb8e6ad4ecf3da61fff",
    "app/lib/slf4j-api-2.0.13.jar":
        "e7c2a48e8515ba1f49fa637d57b4e2f590b3f5bd97407ac699c3aa5efb1204a9",
    "app/lib/sqlite-jdbc-3.46.0.0.jar":
        "e697df15be3f95219d80773c5f1002030e33e932adda186c1c86fd51df6691a9",
    "app/lib/xz-1.12.jar":
        "3e158a87bd73d8afb4b6e8239c013b7d049c48563f45860ce99cd2e448cf4a6b",
    "resource-minimal/Common/Database/DBList.xml":
        "bd0e3253bed923ef36f300893a4c492b436a1ba4a37e9f96c6b30c4caa7fa088",
    "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml":
        "d8ddb45caf4b8d9d6a8e8452c59d5b49a58c5a01df94ca99d5fcafc5976d4e04",
    "resource-minimal/Common/Script/Formula/Enhance.lua":
        "f65babb33151137f8b69f90ad3735d05f474183af62a0cc3b10ec47ee051a810",
    "resource-minimal/Common/Script/Formula/GetBackAttackDamageRate.lua":
        "3fe28121a364d9fea99205c3229fd4913a3c0da3e0438e583a3b3b4660d977ce",
    "resource-minimal/Common/Script/Formula/GetCriticalDamageRate.lua":
        "21d3d3f837e466af7b66b50da9e0eeb68ed034bd4a735dc5549d679e2ccfd00f",
    "resource-minimal/Common/Script/Formula/GetDamage.lua":
        "e8a1be9b8e7a1e8f8a5bb8db5708d4793606a0fe5846a5f8b1766ffb3733da04",
    "resource-minimal/Common/Script/Formula/GetDeltaPvpPoint.lua":
        "87ecf241bc5cba63d6347e19e29a3b9f7d87cad938f246744bdd727acc978e59",
    "resource-minimal/Common/Script/Formula/GetDisassembleFee.lua":
        "7de82e535e824297850ccf03676cfae9cf079798c6ecaf80942471d792757c6f",
    "resource-minimal/Common/Script/Formula/GetDisassembleOutputId.lua":
        "a4cc746b72d2104c5d6b36e1e70a5c4357a671220f4a427f56f72906dbc15981",
    "resource-minimal/Common/Script/Formula/GetPartyExp.lua":
        "f2a8e43e4d7bc4766c92bec50e5b9ef2697535ac02c0aa811d5092edeff4c4d1",
    "resource-minimal/Common/Script/Formula/GetPrice.lua":
        "3f28ee869bb79e1bf44973ffb05da334434833f4c02d8d9f17655b3c164cbd66",
    "resource-minimal/Common/Script/Formula/HowMuchGold.lua":
        "ce9b6e934e65f11189344717f84e1856d50d65660b25dac40faa90b07622bdd8",
    "resource-minimal/Common/Script/Formula/NpcStatus.lua":
        "101cae4edf3b1d68a159e41d7aece6a0336ce49360b6e6a49b84fe339cee03c8",
    "resource-minimal/Common/Script/Formula/PlayerStatus.lua":
        "e67d027a291fa1a70161323aae710536544254dc9262fd599911e7d29c9f2d60",
    "resource-minimal/Common/Script/Formula/PriceTable.lua":
        "d38be88db77c642c6baebfc148b961fafa4e73a3fa10e4700373ad70af6cb322",
    "resource-minimal/Common/Script/Formula/QuestScript.lua":
        "a7cb17b5af38dcea4c1a80cb4d109ec3aa3e481c19a8b01f0cebdac17df370e4",
    "resource-minimal/Common/Script/Formula/RequiredValueTable.lua":
        "de691111ec49b52f308aba2c34b073dbbd3aeb16f6bc9e16755f53c0bbb9f032",
    "resource-minimal/Common/Script/Formula/ScoreFomula.lua":
        "5f13ee116b8f8d811b74b20b734df07526304ffda83f19bd2172faff0db53cbc",
    "resource-minimal/Common/Script/Formula/TutorialScript.lua":
        "6c7f4f652a8eb8544d21469b926a7f0efedc1aa5b860f52c7796d6b5bab9c477",
    "resource-minimal/Common/Script/Formula/UpdateStatus.lua":
        "2f901cced3f178241814636d9a045924570987faab844f4399160f7c1772651a",
    "resource-minimal/Common/Script/Formula/VerifyHit.lua":
        "b280a2f529ca46d73b93a04b61246940cca56187198d2234fea5ac768b7211b4",
}
MANAGED_MARKER = ".kritika-managed-work-root"
BUNDLE_DIGEST = hashlib.sha256(
    "".join(f"{name}:{digest}\n" for name, digest in sorted(BUNDLE_SHA256.items())).encode("utf-8")
).hexdigest()
MARKER_CONTENT = f"version=1\nbundle_sha256={BUNDLE_DIGEST}\ncatalog_sha256={CATALOG_SHA256}\n"


def clean_path(text):
    path = Path(text)
    if not SAFE_PATH.fullmatch(text) or str(path) != text or ".." in path.parts:
        raise ValueError("use an absolute canonical path without spaces or escapes")
    return path


def existing(path):
    if path.resolve(strict=True) != path:
        raise ValueError("symlink components are not accepted")
    return path


def verify_bundle(root):
    existing(root)
    found = set()
    for branch in (root / "app/lib", root / "resource-minimal"):
        if not branch.is_dir():
            raise ValueError("distribution branch missing")
        existing(branch)
        for path in branch.rglob("*"):
            if path.is_symlink():
                raise ValueError("distribution contains a symlink")
            if path.is_dir():
                continue
            relative = path.relative_to(root).as_posix()
            if not path.is_file() or relative not in BUNDLE_SHA256:
                raise ValueError("unexpected distribution entry")
            with path.open("rb") as file:
                digest = hashlib.file_digest(file, "sha256").hexdigest()
            if digest != BUNDLE_SHA256[relative]:
                raise ValueError("distribution byte mismatch")
            found.add(relative)
    if found != BUNDLE_SHA256.keys():
        raise ValueError("distribution entry missing")


def verify_source_jar(path, expected):
    existing(path)
    if path.name != "server.jar" or path.parent.name != "build":
        raise ValueError("use the source build's build/server.jar")
    if not re.fullmatch(r"[a-f0-9]{64}", expected) or expected == HISTORICAL_JAR:
        raise ValueError("a trusted source-build SHA-256 is required, not the historical app jar")
    with path.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != expected:
        raise ValueError("source-build JAR checksum mismatch")
    try:
        with zipfile.ZipFile(path) as archive:
            meta = archive.getinfo("META-INF/MANIFEST.MF")
            if meta.file_size > 4096 or not archive.read(meta).splitlines().count(
                b"Main-Class: org.jfzr.ServerEntry"
            ) == 1:
                raise ValueError("unexpected source-build entrypoint")
            if "org/jfzr/Bootstrap.class" not in archive.namelist():
                raise ValueError("source-build Bootstrap missing")
    except (KeyError, zipfile.BadZipFile) as error:
        raise ValueError("malformed source-build JAR") from error


def verify_jdk(home):
    existing(home)
    release_file = existing(home / "release")
    with release_file.open(encoding="utf-8") as stream:
        release = stream.read(65537)
    version = [line for line in release.splitlines() if line.startswith("JAVA_VERSION=")]
    if len(release) > 65536 or len(version) != 1 or not JAVA_MAJOR.fullmatch(version[0]):
        raise ValueError("an OpenJDK 21 distribution is required")
    java = existing(home / "bin/java")
    if not java.is_file() or not os.access(java, os.X_OK):
        raise ValueError("JDK executable missing")
    return java


def reject_game_tree(parent):
    markers = ("Common/Database/DBList.xml", "app/server.jar", "data/jfzr.db", "kritika_test")
    for anchor in (parent, *parent.parents):
        if any((anchor / item).exists() for item in markers):
            raise ValueError("work location is inside a game or server tree")


def verify_private_dir(path, label):
    if path.is_symlink():
        raise ValueError(f"{label} cannot be a symlink")
    existing(path)
    meta = path.lstat()
    if not stat.S_ISDIR(meta.st_mode) or meta.st_uid != os.getuid():
        raise ValueError(f"{label} must be a user-owned directory")
    if stat.S_IMODE(meta.st_mode) != 0o700:
        raise ValueError(f"{label} must be private (0700)")
    return path


def verify_managed_workspace(work):
    verify_private_dir(work, "managed working directory")
    marker = work / MANAGED_MARKER
    if marker.is_symlink() or not marker.exists():
        raise ValueError("managed workspace marker missing")
    existing(marker)
    meta = marker.lstat()
    if not stat.S_ISREG(meta.st_mode) or meta.st_uid != os.getuid() or stat.S_IMODE(meta.st_mode) != 0o400:
        raise ValueError("managed workspace marker must be a user-owned read-only (0400) file")
    if marker.read_text(encoding="utf-8") != MARKER_CONTENT:
        raise ValueError("managed workspace marker digest mismatch")


def validate_workspace(work, bundle, java_home, reuse_managed=False):
    if work == bundle or work.is_relative_to(bundle) or bundle.is_relative_to(work):
        raise ValueError("work directory must be independent of the bundle")
    if work == java_home or work.is_relative_to(java_home) or java_home.is_relative_to(work):
        raise ValueError("work directory must be independent of the JDK")
    reusing = work.exists() or work.is_symlink()
    if reusing:
        if not reuse_managed:
            raise ValueError("working directory must be new")
        verify_managed_workspace(work)
    reject_game_tree(verify_private_dir(work.parent, "working parent"))
    return reusing


def port_values(values):
    if len(set(values)) != len(PORTS) or any(port < 1024 or port > 65535 for port in values):
        raise ValueError("three distinct unprivileged ports are required")
    return values


def properties(ports, root):
    rows = {
        "bind.address": LOOPBACK, "gateway.advertise.host": LOOPBACK,
        "db.path": "state/local.sqlite", "resource.root": str(root),
        "frame.mode": "framed", "keepalive.enabled": "false",
        "worldstatus.reply.enabled": "false", "handshake.reply.enabled": "false",
        "loginbatch.replay.enabled": "false", "gateway.auto.advance": "false",
        "singleplayer.rebalance.enabled": "false",
    }
    for label, port in zip(PORTS, ports, strict=True):
        rows["port." + label] = str(port)
    return "".join(f"{name}={value}\n" for name, value in sorted(rows.items()))


def resource_paths(root):
    existing(root)
    pending = [root]
    files = {}
    directory_count = 0
    while pending:
        folder = pending.pop()
        directory_count += 1
        if directory_count > 90:
            raise ValueError("resource tree has extra directories")
        for entry in folder.iterdir():
            if entry.is_symlink():
                raise ValueError("resource link not allowed")
            if entry.is_dir():
                pending.append(entry)
            else:
                add_resource(files, root, entry)
    if len(files) != 1392 or directory_count != 90:
        raise ValueError("incomplete read-only resource set")
    return files


def add_resource(files, root, entry):
    name = entry.relative_to(root).as_posix()
    if any(code in name for code in ("\n", "\r", "\\")):
        raise ValueError("ambiguous resource path")
    if entry.suffix not in (".xml", ".lua", ".txt") or not entry.is_file():
        raise ValueError("unexpected resource type")
    status = entry.stat()
    if status.st_mode & 0o222 or status.st_size > 36 << 20:
        raise ValueError("input must be the unmodified read-only resource tree")
    if len(files) >= 1392 or name in files:
        raise ValueError("unexpected resource member")
    files[name] = entry


def verify_resources(root, work):
    if work.is_relative_to(root) or root.is_relative_to(work):
        raise ValueError("work and resource roots must be independent")
    members = resource_paths(root)
    expected = "262e4405f4157df3feb2fb343e15abada4088e8aebffe8a4e93a1430be117487"
    manifest = hashlib.sha256()
    total = 0
    for key, path in sorted(members.items()):
        total += path.stat().st_size
        if total > 482097665:
            raise ValueError("resource size mismatch")
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        manifest.update((digest + "  " + key + "\n").encode("utf-8"))
    if total != 482097665 or manifest.hexdigest() != expected:
        raise ValueError("resource digest mismatch")
    return root


def read_seed(path):
    if path.name != "static-only.db":
        raise ValueError("only the approved static catalog is accepted")
    existing(path)
    status = path.stat()
    if not stat.S_ISREG(status.st_mode) or status.st_size != CATALOG_BYTES:
        raise ValueError("unrecognized static catalog size or type")
    if status.st_mode & 0o222:
        raise ValueError("catalog must be read-only")
    for extension in ("-wal", "-shm", "-journal"):
        suffix = Path(str(path) + extension)
        if suffix.exists() or suffix.is_symlink():
            raise ValueError("standalone, closed catalog required")
    with path.open("rb") as source:
        if hashlib.file_digest(source, "sha256").hexdigest() != CATALOG_SHA256:
            raise ValueError("unrecognized static catalog digest")
    return path


def check_capacity(free_bytes):
    if free_bytes < CATALOG_BYTES + (512 << 20):
        raise ValueError("insufficient space for a catalog copy and its working journal")


def staging_capacity(parent):
    check_capacity(shutil.disk_usage(parent).free)


def write_catalog(seed, destination, size, digest):
    checksum = hashlib.sha256()
    with seed.open("rb") as source, destination.open("xb") as target:
        remaining = size
        while remaining:
            block = source.read(min(1 << 20, remaining))
            if not block:
                raise ValueError("static catalog shortened")
            remaining -= len(block)
            target.write(block)
            checksum.update(block)
        if source.read(1) or checksum.hexdigest() != digest:
            raise ValueError("static catalog changed while preparing the working copy")
        target.flush()
        os.fsync(target.fileno())
    with destination.open("rb") as copy:
        if hashlib.file_digest(copy, "sha256").hexdigest() != digest:
            raise ValueError("catalog was not copied intact")


def install_seed(seed, destination):
    staging_capacity(destination.parent)
    write_catalog(seed, destination, CATALOG_BYTES, CATALOG_SHA256)


def make_plan(args):
    root = clean_path(args.bundle)
    home = clean_path(args.java_home)
    work = clean_path(args.work_root)
    ports = port_values((args.worldstatus_port, args.gateway_port, args.game_port))
    reuse_managed = getattr(args, "reuse_managed_work_root", False)
    reusing = validate_workspace(work, root, home, reuse_managed=reuse_managed)
    java = verify_jdk(home)
    verify_bundle(root)
    jar = root / SOURCE_JAR
    if args.jar is not None:
        jar = clean_path(args.jar)
    if jar.is_relative_to(work):
        raise ValueError("source artifact cannot be placed in the new work directory")
    verify_source_jar(jar, args.jar_sha256)
    seed = read_seed(clean_path(args.seed))
    if not reusing:
        staging_capacity(work.parent)
    resources = verify_resources(clean_path(args.resources), work)
    return java, root, jar, work, ports, seed, resources


def restart_policy(args):
    if not getattr(args, "restart_on_failure", False):
        return (), ("Restart=no",)
    restart_sec = getattr(args, "restart_sec", 5)
    burst = getattr(args, "start_limit_burst", 5)
    interval = getattr(args, "start_limit_interval_sec", 300)
    if not 1 <= restart_sec <= 60:
        raise ValueError("restart-sec must be within 1..60")
    if not 1 <= burst <= 20:
        raise ValueError("start-limit-burst must be within 1..20")
    if not 30 <= interval <= 3600:
        raise ValueError("start-limit-interval-sec must be within 30..3600")
    return (
        f"StartLimitIntervalSec={interval}",
        f"StartLimitBurst={burst}",
    ), (
        "Restart=on-failure",
        f"RestartSec={restart_sec}",
    )


def unit(args):
    script = clean_path(str(Path(__file__).resolve()))
    python = clean_path(str(Path(sys.executable).resolve()))
    command = [str(python), "-IB", str(script), "serve", "--bundle", args.bundle,
               "--java-home", args.java_home, "--work-root", args.work_root,
               "--worldstatus-port", str(args.worldstatus_port), "--gateway-port", str(args.gateway_port),
               "--game-port", str(args.game_port), "--jar-sha256", args.jar_sha256, "--seed", args.seed]
    command.extend(("--resources", args.resources))
    if args.jar is not None:
        command.extend(("--jar", args.jar))
    if getattr(args, "restart_on_failure", False) or getattr(args, "reuse_managed_work_root", False):
        command.append("--reuse-managed-work-root")
    unit_extra, service_restart = restart_policy(args)
    lines = ("[Unit]", "Description=Isolated loopback Java practice service", *unit_extra, "",
             "[Service]", "Type=exec", *service_restart, "UMask=0077", "KillSignal=SIGTERM",
             "NoNewPrivileges=yes", "ExecStart=" + " ".join(command), "")
    return "\n".join(lines)


def jvm_plan(mode, java, root, jar, work):
    jars = [str(jar)]
    jars.extend(str(root / name) for name in BUNDLE_SHA256 if name.endswith(".jar"))
    command = [str(java), "-Xms32m", "-Xmx256m", "-XX:ActiveProcessorCount=1",
               "-Djava.io.tmpdir=tmp", "-Duser.home=" + str(work / "home"),
               "-Djfzr.config=local.properties", "-Djfzr.log.dir=logs",
               "-cp", os.pathsep.join(jars), ENTRY]
    if mode == "schema":
        command.append("--schema-only")
    environment = {"PATH": "/usr/bin:/bin", "LC_ALL": "C.UTF-8",
                   "HOME": str(work / "home"), "TMPDIR": str(work / "tmp")}
    return command, environment


def write_properties(work, ports, resources, overwrite=False):
    config = work / "local.properties"
    if not overwrite and (config.exists() or config.is_symlink()):
        raise ValueError("config file already exists")
    if config.is_symlink() or (config.exists() and not config.is_file()):
        raise ValueError("managed config cannot be a symlink or directory")
    temp = work / ".local.properties.tmp"
    if temp.is_symlink():
        raise ValueError("managed temp config cannot be a symlink")
    temp.unlink(missing_ok=True)
    with temp.open("x", encoding="utf-8") as output:
        output.write(properties(ports, resources))
        output.flush()
        os.fsync(output.fileno())
    os.replace(temp, config)


def init_work_dir(work, seed, ports, resources):
    for name in ("state", "home", "tmp", "logs"):
        (work / name).mkdir(mode=0o700)
    install_seed(seed, work / "state/local.sqlite")
    write_properties(work, ports, resources, overwrite=False)
    marker = work / MANAGED_MARKER
    with marker.open("x", encoding="utf-8") as output:
        output.write(MARKER_CONTENT)
    marker.chmod(0o400)


def reuse_work_dir(work, ports, resources):
    for name in ("state", "home", "tmp", "logs"):
        folder = work / name
        if not folder.exists() and not folder.is_symlink():
            folder.mkdir(mode=0o700)
        else:
            verify_private_dir(folder, "managed subdirectory")
    db_path = work / "state/local.sqlite"
    if db_path.is_symlink() or not db_path.is_file():
        raise ValueError("managed database missing or invalid")
    existing(db_path)
    write_properties(work, ports, resources, overwrite=True)


def launch(mode, plan, reuse_managed=False):
    java, root, jar, work, ports, seed, resources = plan
    os.umask(0o077)
    previous_cwd = os.getcwd()
    created = not (reuse_managed and (work.exists() or work.is_symlink()))
    if created:
        work.mkdir(mode=0o700)
    else:
        verify_managed_workspace(work)
    try:
        if created:
            init_work_dir(work, seed, ports, resources)
        else:
            reuse_work_dir(work, ports, resources)
        command, environment = jvm_plan(mode, java, root, jar, work)
        os.chdir(work)
        os.execve(java, command, environment)
    except BaseException:
        os.chdir(previous_cwd)
        if created:
            shutil.rmtree(work, ignore_errors=True)
        raise


def main(argv):
    parser = argparse.ArgumentParser(allow_abbrev=False, description="Isolated Linux practice launcher")
    parser.add_argument("mode", choices=("check", "schema", "serve", "unit"))
    for name in ("bundle", "java-home", "work-root", "seed", "resources"):
        parser.add_argument("--" + name, required=True)
    for label in PORTS:
        parser.add_argument("--" + label + "-port", type=int, required=True)
    parser.add_argument("--jar")
    parser.add_argument("--jar-sha256", required=True)
    parser.add_argument("--restart-on-failure", action="store_true")
    parser.add_argument("--reuse-managed-work-root", action="store_true")
    parser.add_argument("--restart-sec", type=int, default=5)
    parser.add_argument("--start-limit-burst", type=int, default=5)
    parser.add_argument("--start-limit-interval-sec", type=int, default=300)
    args = parser.parse_args(argv)
    try:
        if args.mode != "unit" and args.restart_on_failure:
            raise ValueError("--restart-on-failure is only valid in unit mode")
        plan = make_plan(args)
        if args.mode == "unit":
            print(unit(args), end="")
        elif args.mode == "check":
            print("Local preflight passed (no Java process or socket started).")
        else:
            launch(args.mode, plan, reuse_managed=args.reuse_managed_work_root)
    except (OSError, ValueError) as error:
        parser.exit(2, f"Local preflight failed: {error}\n")


if __name__ == "__main__":
    main(sys.argv[1:])

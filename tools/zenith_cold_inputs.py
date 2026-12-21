"""【模块职责】建立只含本工程编译源码的演练投影；不把原资产、存档和依赖归档分发。
【上游入口与下游输出】VERIFY_ZENITH_DELIVERY 选取两棵已核对工作树，记录逐文件来源与还原散列。
【线程模型与不变量】单进程，白名单在压缩前由可信工作树确定；解包逐字节复核且只写空的新目录。
【安全修改指南（供人类与轻量 AI 阅读）】此投影不是替换包。变更输入边界须更新测试和编译闭包。
"""
from hashlib import file_digest
from pathlib import Path
import shutil
import stat
import zipfile

from zenith_stock_rollback import relative


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(path):
    with path.open("rb") as handle:
        return file_digest(handle, "sha256").hexdigest()


def original(path):
    require(path.is_file() and path.resolve(strict=True) == path, "expected a real project file")
    return {"size": path.stat().st_size, "sha256": digest(path)}


def checked_file(root, name):
    path = root / name
    require(path.is_relative_to(root) and path.resolve(strict=True) == path, "input path")
    require(path.is_file(), "input file")
    return path


def gather(root, folder, patterns):
    directory = root / folder
    require(directory.resolve(strict=True) == directory and directory.is_dir(), "input directory")
    files = {}
    for pattern in patterns:
        for path in directory.glob(pattern):
            name = path.relative_to(root).as_posix()
            files[name] = checked_file(root, name)
    require(files, "no selected files in " + folder)
    return files


def managed_sources(manifest):
    """Manifest entries select source files only; never interpret them as compiler options."""
    root = manifest.parent
    entry = manifest.with_suffix(".cs").name
    folder = {"KritikaLauncher.cs": "Launcher", "KritikaGM.cs": "GM"}[entry]
    files = manifest.read_text(encoding="ascii").splitlines()
    require(files and files[0] == entry and len(files) == len(set(files)), "managed source list")
    for name in files[1:]:
        item = Path(name)
        require(item.parent == Path(folder) and item.suffix == ".cs", "managed source path")
        require(item.stem.isascii() and item.stem.isidentifier(), "managed source name")
    return [checked_file(root, name) for name in files]


def recipe(roots):
    server = roots["server"]
    client = roots["client"]
    only = {"server-source/build.py": checked_file(server, "server-source/build.py")}
    only.update(gather(server, "server-source/src/main/java", ["**/*.java"]))
    shared = ["*.h", "*.hpp", "*.cpp", "*.def"]
    local = gather(client, "engine_physics_next", shared)
    local.update(gather(client, "zenith/physics", ["*.hpp", "*.h"]))
    local.update(gather(client, "zenith/optics", ["*.hlsl", "gles_pixels.py"]))
    local.update(gather(client, "native_runtime_bridge/camera_director", [*shared, "*.hlsl"]))
    for name in ("kritika_test/tools/KritikaLauncher.sources", "gm_app/KritikaGM.sources"):
        local[name] = checked_file(client, name)
        for path in managed_sources(local[name]):
            local[path.relative_to(client).as_posix()] = path
    picked = {"server/" + k: p for k, p in only.items()}
    picked.update({"client/" + k: p for k, p in local.items()})
    return picked


def external_inputs(server):
    """仅在本机独立复制本地依赖与应用资源；不进入源码归档。"""
    items = gather(server, "app/lib", ["*.jar"])
    folder = "server-source/src/main/resources"
    for path in (server / folder).rglob("*"):
        require(not path.is_symlink(), "resource link")
        if not path.is_file():
            continue
        name = path.relative_to(server).as_posix()
        require(path.suffix.lower() not in {".db", ".class", ".dll", ".exe", ".jar"}, "resource type")
        items[name] = checked_file(server, name)
    require(any(name.startswith(folder + "/") for name in items), "missing application resources")
    return {"server/" + k: p for k, p in items.items()}


def manifest(files):
    names = set()
    result = {}
    for name, path in sorted(files.items()):
        key = relative(name)
        require(not Path(name).is_absolute() and ".." not in Path(name).parts, "portable path")
        require(name == Path(name).as_posix() and "\\" not in name and ":" not in name, "noncanonical path")
        require(key not in names, "duplicate project file")
        names.add(key)
        result[name] = original(path)
    return result


def reserve(folder):
    require(folder.parent.resolve(strict=True) == folder.parent, "parent alias")
    folder.mkdir(mode=0o700)
    require(folder.resolve(strict=True) == folder and not any(folder.iterdir()), "directory not empty")


def write_projection(files, path):
    with zipfile.ZipFile(path, "x", zipfile.ZIP_DEFLATED, compresslevel=5) as archive:
        for name, source in sorted(files.items()):
            entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = (stat.S_IFREG | 0o600) << 16
            entry.compress_type = zipfile.ZIP_DEFLATED
            with source.open("rb") as inp, archive.open(entry, "w") as out:
                shutil.copyfileobj(inp, out, 1 << 19)


def check_table(archive, expected):
    require(archive.namelist() == sorted(expected), "member names, duplicates or order")
    require(not archive.comment, "unexpected archive comment")
    for info in archive.infolist():
        relative(info.filename)
        require(info.filename == info.orig_filename, "embedded terminator")
        require(stat.S_ISREG(info.external_attr >> 16), "member type")
        require(info.compress_type == zipfile.ZIP_DEFLATED and not info.flag_bits & 1, "member flags")
        require(info.file_size == expected[info.filename]["size"], "member length")


def copy_local(inp, target, claim):
    target.parent.mkdir(parents=True, exist_ok=True)
    require(target.parent.resolve(strict=True) == target.parent, "destination path")
    with target.open("xb") as out:
        shutil.copyfileobj(inp, out, 1 << 19)
    require(original(target) == claim, "content differs: " + target.name)


def unpack(archive_path, expected, target):
    with zipfile.ZipFile(archive_path) as archive:
        check_table(archive, expected)
        reserve(target)
        for name, info in expected.items():
            with archive.open(name) as inp:
                copy_local(inp, target / name, info)


def materialize(work, source, local):
    archive = work / "source-rehearsal.zip"
    cold = work / "cold"
    sources = manifest(source)
    dependencies = manifest(local)
    require(not sources.keys() & dependencies.keys(), "overlapping input roles")
    write_projection(source, archive)
    reserve(cold)
    staged = cold / archive.name
    pinned = original(archive)
    with archive.open("rb") as inp:
        copy_local(inp, staged, pinned)
    inputs = cold / "input"
    unpack(staged, sources, inputs)
    for name, path in local.items():
        with path.open("rb") as inp:
            copy_local(inp, inputs / name, dependencies[name])
    return pinned, sources, dependencies


def confirm(inputs, files, expected):
    require(manifest(files) == expected, "source changed during cold build")
    for name, claim in expected.items():
        require(original(inputs / name) == claim, "frozen input drift: " + name)

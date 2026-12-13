"""Offline content-addressed P9 patch store for explicitly staged, owner-made overlay data.
Only publishes into a dedicated local version store; never writes into the original game tree.
The signing key is an environment-only shared owner key, NOT a public download credential.
"""

import argparse, hashlib, hmac, json, os, re, secrets, tempfile
from pathlib import Path, PurePosixPath
import zstandard as zstd

BLOCK = 262144
MAX_FILE = 512 * 1024 * 1024
MAX_TOTAL = 32 * 1024**3
EXT = {
    ".json",
    ".xml",
    ".ini",
    ".txt",
    ".dds",
    ".mesh",
    ".fx",
    ".hlsl",
    ".lua",
    ".exportedmap",
    ".anim",
    ".glb",
}
INDEX = "p9_patch_manifest.json"


def require(ok, what):
    if not ok:
        raise ValueError(what)


def canonical(data):
    return json.dumps(
        data, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False
    ).encode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def key():
    raw = bytes.fromhex(os.environ.get("P9_PATCH_KEY", ""))
    require(len(raw) == 32, "A 32-byte hexadecimal P9_PATCH_KEY is required")
    return raw


def atomic(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=path.parent, prefix=".p9-")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(name, path)
    finally:
        Path(name).unlink(missing_ok=True)


def clean(name):
    p = PurePosixPath(name)
    require(name and p.as_posix() == name and not p.is_absolute() and len(name) < 244, "path")
    for part in p.parts:
        require(not any(ord(c) < 32 or c in '\\:|?*<>"/' for c in part), "path character")
        require(
            part not in {".", ".."} and part == part.rstrip(" .") and not part.startswith("."),
            "path segment",
        )
        require(
            not re.fullmatch(r"(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])", part.split(".")[0], re.I), "device"
        )
    require(p.suffix.lower() in EXT and name.lower() != INDEX, "unsupported overlay type")
    return name


def inside(root, name):
    p = root / name
    require(not root.is_symlink() and p.resolve().is_relative_to(root.resolve()), "store isolation")
    q = p
    while q != root:
        require(not q.is_symlink(), "link in store")
        q = q.parent
    return p


def blob(root, sha):
    require(isinstance(sha, str) and re.fullmatch("[a-f0-9]{64}", sha), "chunk digest")
    return inside(root, "blocks/" + sha[:2] + "/" + sha + ".zst")


def decode(root, sha):
    src = blob(root, sha)
    require(src.stat().st_size <= BLOCK + 4096, "oversize compressed block")
    data = src.read_bytes()
    require(0 < zstd.frame_content_size(data) <= BLOCK, "frame size")
    raw = zstd.ZstdDecompressor().decompress(data, max_output_size=BLOCK, allow_extra_data=False)
    require(digest(raw) == sha, "block mismatch")
    return raw


def pack(source, store, secret):
    require(not source.is_symlink() and source.is_dir(), "source directory")
    require(
        not store.resolve().is_relative_to(source.resolve())
        and not source.resolve().is_relative_to(store.resolve()),
        "source and store overlap",
    )
    index = {"format": "p9.zst.v1", "block": BLOCK, "files": []}
    total = added = reused = 0
    compressor = zstd.ZstdCompressor(level=8, write_checksum=True)
    seen = set()
    for f in sorted(source.rglob("*")):
        require(not f.is_symlink(), "source link")
        if f.is_dir():
            continue
        name = clean(f.relative_to(source).as_posix())
        require(
            f.is_file() and name.casefold() not in seen and f.stat().st_size <= MAX_FILE,
            "size or duplicate",
        )
        seen.add(name.casefold())
        sha = hashlib.sha256()
        chunks = []
        length = 0
        with f.open("rb") as stream:
            while data := stream.read(BLOCK):
                total += len(data)
                length += len(data)
                require(length <= MAX_FILE and total <= MAX_TOTAL, "size limit")
                sha.update(data)
                identifier = digest(data)
                path = blob(store, identifier)
                chunks.append(identifier)
                if path.exists():
                    decode(store, identifier)
                    reused += 1
                else:
                    atomic(path, compressor.compress(data))
                    decode(store, identifier)
                    added += 1
        index["files"].append(dict(path=name, bytes=length, sha256=sha.hexdigest(), chunks=chunks))
    require(seen and len(seen) <= 100000, "empty or too many files")
    doc = {"index": index, "hmac_sha256": hmac.digest(secret, canonical(index), "sha256").hex()}
    require(len(canonical(doc)) <= 16 * 1024 * 1024, "manifest too large")
    atomic(inside(store, INDEX), canonical(doc))
    return dict(
        files=len(seen), bytes=total, added=added, reused=reused, manifest=digest(canonical(doc))
    )


def load(store, secret):
    path = inside(store, INDEX)
    require(path.stat().st_size <= 16 * 1024 * 1024, "manifest too large")
    doc = json.loads(path.read_bytes())
    index = doc["index"]
    expected = hmac.digest(secret, canonical(index), "sha256").hex()
    require(hmac.compare_digest(doc["hmac_sha256"], expected), "invalid signature")
    require(index["format"] == "p9.zst.v1" and index["block"] == BLOCK, "format")
    require(1 <= len(index["files"]) <= 100000, "file count")
    return index, digest(canonical(doc))


def verify_version(folder, files):
    for item in files:
        f = inside(folder, clean(item["path"]))
        require(f.is_file() and f.stat().st_size == item["bytes"], "length")
        with f.open("rb") as stream:
            require(hashlib.file_digest(stream, "sha256").hexdigest() == item["sha256"], "file hash")


def state(directory):
    p = inside(directory, "active.json")
    if not p.exists():
        return {"version": None, "previous": None}
    result = json.loads(p.read_bytes())
    for k in ["version", "previous"]:
        v = result[k]
        require(v is None or re.fullmatch("[a-f0-9]{64}", v), "pointer")
    return result


def activate(store, dest, secret):
    index, version = load(store, secret)
    require(
        not store.resolve().is_relative_to(dest.resolve())
        and not dest.resolve().is_relative_to(store.resolve()),
        "store and versions overlap",
    )
    dest.mkdir(parents=True, exist_ok=True)
    old = state(dest)
    target = inside(dest, "versions/" + version)
    total = 0
    used = set()
    with tempfile.TemporaryDirectory(dir=dest, prefix="p9-stage-") as tmp:
        fresh = Path(tmp) / "data"
        fresh.mkdir()
        for entry in index["files"]:
            name = clean(entry["path"])
            require(name.casefold() not in used, "duplicate file")
            used.add(name.casefold())
            size = entry["bytes"]
            total += size
            require(
                0 <= size <= MAX_FILE
                and total <= MAX_TOTAL
                and len(entry["chunks"]) == (size + BLOCK - 1) // BLOCK,
                "budget",
            )
            out = inside(fresh, name)
            out.parent.mkdir(parents=True, exist_ok=True)
            with out.open("xb") as stream:
                remaining = size
                for identifier in entry["chunks"]:
                    data = decode(store, identifier)
                    require(len(data) == min(BLOCK, remaining), "bad chunk size")
                    stream.write(data)
                    remaining -= len(data)
        verify_version(fresh, index["files"])
        atomic(fresh / INDEX, inside(store, INDEX).read_bytes())
        require(load(fresh, secret)[1] == version, "manifest changed")
        target.parent.mkdir(exist_ok=True)
        if not target.exists():
            os.replace(fresh, target)
    verify_version(target, index["files"])
    require(load(target, secret)[1] == version, "immutable version")
    if old["version"] != version:
        atomic(dest / "active.json", canonical(dict(version=version, previous=old["version"])))
    return state(dest)


def rollback(dest, secret):
    old = state(dest)
    require(old["previous"], "no previous version")
    target = inside(dest, "versions/" + old["previous"])
    index, version = load(target, secret)
    require(version == old["previous"], "version identity")
    verify_version(target, index["files"])
    atomic(dest / "active.json", canonical(dict(version=version, previous=old["version"])))
    return state(dest)


def self_test():
    with tempfile.TemporaryDirectory() as d:
        root = Path(d)
        source = root / "input"
        store = root / "store"
        dest = root / "managed"
        source.mkdir()
        secret = secrets.token_bytes(32)
        f = source / "sample.txt"
        f.write_bytes(b"K" * BLOCK + b"A")
        a = pack(source, store, secret)
        assert a["added"] == 2 and activate(store, dest, secret)["version"] == a["manifest"]
        f.write_bytes(b"K" * BLOCK + b"B")
        b = pack(source, store, secret)
        assert b["added"] == 1 and b["reused"] == 1
        assert activate(store, dest, secret)["version"] == b["manifest"]
        assert rollback(dest, secret)["version"] == a["manifest"]
        for bad in ("../no.xml", "/root.xml", "con.txt", "foo/bar.exe", "a\\b.xml", "foo/.tmp/none.txt"):
            try:
                clean(bad)
                raise AssertionError(bad)
            except ValueError:
                pass
        for part in (blob(store, digest(b"B")), store / INDEX):
            old = part.read_bytes()
            part.write_bytes(old[:-1] + b"x")
            try:
                activate(store, dest, secret)
                raise AssertionError("corrupted input accepted")
            except Exception as exc:
                if isinstance(exc, AssertionError):
                    raise
            assert state(dest)["version"] == a["manifest"]
            part.write_bytes(old)
        return {
            "versions": 2,
            "added": b["added"],
            "reused": b["reused"],
            "rollback": True,
            "invalidPaths": 6,
            "integrityFailuresRejected": 2,
        }


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode", choices=["pack", "activate", "rollback", "self-test"])
    p.add_argument("source", type=Path, nargs="?")
    p.add_argument("target", type=Path, nargs="?")
    a = p.parse_args()
    if a.mode == "self-test":
        return self_test()
    if a.source is None:
        p.error("a directory is required")
    if a.mode == "rollback":
        return rollback(a.source, key())
    if a.target is None:
        p.error("target is required")
    return (pack if a.mode == "pack" else activate)(a.source, a.target, key())


if __name__ == "__main__":
    print(json.dumps(main(), indent=2))

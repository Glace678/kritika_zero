"""【模块职责】将已知 SHA-256 的私有断点中的前序回执和允许的证据恢复到一个新目录。
【上游入口与下游输出】传断点、独立获得的摘要和新输出目录；不切换 Git 分支，不改游戏数据。
【线程模型与不变量】先核对整包，按白名单流式读；临时目录全部核验后才原子发布。
【安全修改指南】不展开任意 tar 路径，不覆盖旧结果，不接受链接、重名、额外证据或自报摘要。
"""

import argparse
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile

from p18_backup_evidence import ALLOWED, IMAGE_LIMIT, evidence_bytes, receipt_line

HISTORY = "P18_BACKUP_HISTORY.jsonl"
EVIDENCE = "P18_EVIDENCE.tar"
ORDINARY = {"P18_STATE.json", "WORKLOG.md", "server.bundle", "client.bundle"}


def members(archive, expected):
    found = {}
    for item in archive:
        if not item.isreg() or item.name in found or item.name not in expected:
            raise ValueError("unexpected member or duplicate: " + item.name)
        limit = expected[item.name]
        if limit is None:
            found[item.name] = None
            continue
        if not 0 < item.size <= limit:
            raise ValueError("invalid member length: " + item.name)
        data = archive.extractfile(item).read()
        if len(data) != item.size:
            raise ValueError("truncated member: " + item.name)
        found[item.name] = data
    return found


def outer(archive):
    expected = {name: None for name in ORDINARY}
    expected.update({HISTORY: IMAGE_LIMIT, EVIDENCE: IMAGE_LIMIT * (len(ALLOWED) + 1)})
    with subprocess.Popen(["zstd", "-qdc", "--", str(archive)], stdout=subprocess.PIPE) as proc:
        with tarfile.open(fileobj=proc.stdout, mode="r|") as stream:
            values = members(stream, expected)
        while proc.stdout.read(65536):
            pass
        if proc.wait():
            raise ValueError("zstd could not read the complete archive")
    if HISTORY not in values or EVIDENCE not in values:
        raise ValueError("this checkpoint predates the archived evidence and history")
    return values


def write_evidence(folder, packed):
    expected = dict.fromkeys(ALLOWED, IMAGE_LIMIT)
    expected["SHA256.json"] = IMAGE_LIMIT
    with tarfile.open(fileobj=io.BytesIO(packed), mode="r:") as archive:
        raw = members(archive, expected)
    hashes = json.loads(raw.pop("SHA256.json"))
    if not raw or set(hashes) != set(raw):
        raise ValueError("evidence member list differs from its index")
    for name, data in raw.items():
        actual = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        if actual != hashes[name]:
            raise ValueError("evidence checksum mismatch: " + name)
        (folder / name).write_bytes(data)
    for name in raw:
        evidence_bytes(folder, name)
    return len(raw)


def restore(archive, sha256, output):
    if output.exists() or output.is_symlink():
        raise ValueError("choose a new output directory")
    with archive.open("rb") as compressed:
        if hashlib.file_digest(compressed, "sha256").hexdigest() != sha256:
            raise ValueError("archive does not match independent SHA-256")
    values = outer(archive)
    lines = values[HISTORY].decode("utf-8").splitlines()
    normalized = [receipt_line(json.loads(line)) for line in lines]
    names = [json.loads(line)["archive"] for line in normalized]
    if not normalized or len(set(names)) != len(normalized):
        raise ValueError("incomplete or duplicate prior receipts")
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        target = Path(temporary) / "restored"
        proof = target / "evidence"
        proof.mkdir(parents=True, mode=0o700)
        count = write_evidence(proof, values[EVIDENCE])
        (target / HISTORY).write_text("\n".join(normalized) + "\n", encoding="utf-8")
        if output.exists() or output.is_symlink():
            raise ValueError("output directory was created during verification")
        target.rename(output)
    return {
        "evidence_files": count,
        "prior_receipts": len(normalized),
        "source_repos_changed": False,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("archive", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(restore(args.archive, args.sha256, args.output)))


if __name__ == "__main__":
    main()

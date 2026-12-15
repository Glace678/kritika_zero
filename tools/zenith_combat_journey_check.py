# 【模块职责】对同一 JAR 与 QA 任务验收脚本附加可选的收尾审计，只在最终重登后半关本机关联连接。
# 【上游入口与下游输出】仅接受隔离构建序号、门禁号和新尝试号。保留原始 journey.json，另存清单和诊断。
# 【线程模型与不变量】单进程、单角色、临时回环服务。接收尾帧有全局时限、字节和帧数上限，残帧不能算正常 EOF。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得连接在用端口或既有库。仅替换本 QA 进程最后的 close，不得吞错。

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import socket
import struct
import sys
import time

from zenith_combat_catalog import file_hash, require
from zenith_combat_loopback import cleanup, clone, headroom, qa, read_log, save


class BoundedTail:
    """Discard final application bytes, checking the same length/stream header as QA Peer.read()."""

    def __init__(self, client, limit=262144, frames=512, timeout=4.0):
        require(6 <= limit <= 262144 and 0 < frames <= 512 and 0 < timeout <= 4, "invalid tail limits")
        self.client = client
        self.limit = limit
        self.max_frames = frames
        self.budget = timeout
        self.started = time.monotonic()
        self.bytes = 0
        self.frames = 0

    def remaining(self):
        left = self.budget - (time.monotonic() - self.started)
        if left <= 0:
            raise TimeoutError("QA close deadline")
        self.client.settimeout(left)

    def drain_bytes(self, amount):
        require(self.bytes + amount <= self.limit, "tail byte limit")
        chunk = bytearray(min(amount, 4096))
        while amount:
            self.remaining()
            count = self.client.recv_into(chunk, min(amount, len(chunk)))
            require(count > 0, "incomplete tail frame")
            self.bytes += count
            amount -= count

    def finish(self):
        self.client.shutdown(socket.SHUT_WR)
        while True:
            self.remaining()
            if self.client.recv(1, socket.MSG_PEEK) == b"":
                break
            require(self.frames < self.max_frames, "tail frame limit")
            # A header must be received intact even when split across kernel reads.
            header = bytearray()
            while len(header) < 4:
                need = 4 - len(header)
                require(self.bytes + need <= self.limit, "tail byte limit")
                self.remaining()
                raw = self.client.recv(need)
                require(raw, "partial tail header")
                header.extend(raw)
                self.bytes += len(raw)
            size, stream = struct.unpack("<HH", header)
            require(size >= 6 and stream in (21984, 29662, 64682), "invalid QA frame")
            self.drain_bytes(size - 4)
            self.frames += 1
        elapsed = time.monotonic() - self.started
        require(elapsed <= self.budget, "late EOF")
        return dict(eof=True, bytes=self.bytes, frames=self.frames, seconds=elapsed,
                    limit=self.limit, max_frames=self.max_frames, budget=self.budget)


def check_tail():
    frame = struct.pack("<HHH", 6, 21984, 0)
    outcomes = {}
    cases = [
        ("empty", b"", {}, None),
        ("normal", frame * 2, {}, None),
        ("exact_limit", frame * 2, dict(limit=12, frames=2), None),
        ("byte_limit", frame * 2, dict(limit=11), "tail byte limit"),
        ("frame_limit", frame * 2, dict(frames=1), "tail frame limit"),
        ("partial_header", frame[:3], {}, "partial tail header"),
        ("partial_payload", frame[:-1], {}, "incomplete tail frame"),
        ("invalid_header", bytes(6), {}, "invalid QA frame"),
        ("invalid_budget", b"", dict(timeout=0), "invalid tail limits")
    ]
    for key, data, options, error in cases:
        client, sender = socket.socketpair()
        with client, sender:
            sender.sendall(data)
            sender.shutdown(socket.SHUT_WR)
            try:
                result = BoundedTail(client, **options).finish()
            except ValueError as exc:
                if str(exc) != error:
                    raise
                outcomes[key] = error
            else:
                require(error is None and result["eof"] and result["bytes"] == len(data), "missing error")
                require(result["frames"] == len(data) // len(frame), "frame mismatch")
                outcomes[key] = result
    client, sender = socket.socketpair()
    with client, sender:
        sender.sendall(frame[:2])
        try:
            BoundedTail(client, timeout=0.05).finish()
        except TimeoutError:
            outcomes["open_peer_timeout"] = "timeout"
        else:
            raise ValueError("treated timeout as EOF")
    return outcomes


@contextmanager
def final_close(driver, enabled, report):
    if not enabled:
        yield
        return
    original = driver.Journey

    class GracefulJourney(original):
        def close(self):
            if self.g is None:
                return
            channel = self.g.sock
            try:
                require(self.s.proc.poll() is None and channel.getpeername() == ("127.0.0.1", self.s.ports[2]),
                        "not the test game connection")
                report.append(BoundedTail(channel).finish())
            finally:
                channel.close()

    driver.Journey = GracefulJourney
    try:
        yield
    finally:
        driver.Journey = original


def only_new_private_copy(work, seed, expected, metadata):
    def sqlite_copy(source, target):
        require(source == seed and target == work / "native/test-only.db", "out of scope")
        metadata["copy"] = clone(source, target, expected)
        save(work / "inputs.json", metadata)

    return sqlite_copy


def configured(root, base, build, gate):
    location = root / "checks" / gate
    jar = base / build / "social.jar"
    reference = location / "build/server.jar"
    decoder = location / "tests/ZenithJourneyItems.class"
    manifest = jar.with_name("jar.sha256")
    for path in (jar, reference, decoder, manifest):
        require(path.resolve(strict=True) == path and path.is_file(), "unverified build input")
    digest = file_hash(jar)
    require(file_hash(reference) == digest and manifest.read_text().strip() == digest + "  social.jar",
            "different JAR")
    return jar, decoder


def execute(root, work, jar, decoder, enabled):
    native = work / "native"
    require(not native.exists(), "fresh output required")
    seed = root / "runs/static-only.db"
    expected = file_hash(seed)
    qa(root, work)
    import local_qa
    import zenith_native_journey as journey

    tools = root / "server/server-source/tools"
    require(Path(journey.__file__) == tools / "zenith_native_journey.py", "unexpected journey")
    modules = ("zenith_native_journey", "single_journey_e2e", "gameplay_e2e", "p4_feature_completion_e2e",
               "local_qa", "concurrency_e2e")
    meta = dict(headroom=headroom(work), runner=file_hash(Path(__file__)), decoder=file_hash(decoder),
                jar=file_hash(jar), inputs={k: file_hash(tools / (k + ".py")) for k in modules},
                qa_copy=file_hash(Path(local_qa.__file__)), ordered=enabled, closes=[], controls=check_tail())
    save(work / "inputs.json", meta)
    old_copy, previous = local_qa.backup_sqlite, sys.argv
    local_qa.backup_sqlite = only_new_private_copy(work, seed, expected, meta)
    sys.argv = [journey.__file__, "--jar", str(jar), "--db", str(seed),
                "--resource-root", str(root / "runtime/Resource"), "--work-dir", str(native),
                "--classes", str(decoder.parent)]
    try:
        with final_close(journey, enabled, meta["closes"]):
            journey.main()
        require(len(meta["closes"]) == int(enabled), "missing final close")
        journal = native / "journey.json"
        result = json.loads(journal.read_text())
        verify(result, meta)
        require(expected == file_hash(seed), "source changed")
        meta.update(journal_sha256=file_hash(journal), pid=result["pid"], seed_unchanged=True)
        inspect_logs(work, meta)
        save(work / "verified.json", meta)
    finally:
        local_qa.backup_sqlite, sys.argv = old_copy, previous
        if "copy" in meta:
            cleanup(native, native / "test-only.db")


def inspect_logs(work, meta):
    [console] = (work / "native").glob("log-*/console.log")
    logs = {}
    for path in (console, console.with_name("server.log")):
        review = read_log(path)
        logs[path.name] = dict(alerts=review["alerts"], sha256=review["log_sha"])
    meta.update(alerts=logs["console.log"]["alerts"], log_sha=logs["console.log"]["sha256"], streams=logs)
    save(work / "observed.json", meta)
    for name, info in logs.items():
        require(not any(n for k, n in info["alerts"].items() if k != " WARN "), "unclean log: " + name)


def verify(result, meta):
    require(result["jar_sha256"] == meta["jar"] and result["zero_server_errors"], "wrong journal")
    require(result["pid"] > 0 and result["transfer_tails"] == result["doors"] == 4, "route mismatch")
    quest = result["quest"]
    require([quest[k]["rejection"] for k in ("wrong", "accepted", "retry")] == [5, 0, 3], "decision flow")
    require(quest["accepted"]["after"] == result["persisted"], "reconnect drift")


def main():
    args = argparse.ArgumentParser(description="Native QA quest with optional orderly final disconnect.")
    args.add_argument("--orderly-close", action="store_true")
    args.add_argument("--check-tail", action="store_true", help="run local stream controls only")
    args.add_argument("--gate")
    args.add_argument("--build")
    args.add_argument("--tag")
    options = args.parse_args()
    if options.check_tail:
        print(json.dumps(check_tail(), ensure_ascii=False, allow_nan=False))
        return
    require(re.fullmatch(r"gate\d{2}", options.gate or "") and
            re.fullmatch(r"combat-build-\d{2}", options.build or "") and
            re.fullmatch(r"gate\d{2}-journey\d{2}", options.tag or "") and
            options.tag.startswith(options.gate + "-"), "invalid QA paths")
    require(__debug__, "QA assertions required")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    require(root / "server/tools" == Path(__file__).resolve().parent and base.resolve(strict=True) == base,
            "unexpected work area")
    os.umask(0o077)
    jar, decoder = configured(root, base, options.build, options.gate)
    work = base / options.tag
    work.mkdir(mode=0o700)
    os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Xmx512m"
    execute(root, work, jar, decoder, options.orderly_close)


if __name__ == "__main__":
    main()

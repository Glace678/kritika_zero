"""【模块职责】复查真实本机 PK 终局自动导出的最后 300 帧与两个独立重演路径。
【上游入口与下游输出】绑定终局/退出/短局的公开 CLI 持久化输出、原始 DLR1 与 Java/KPU 帧。
【线程模型与不变量】固定三批，读取原始有界证据，不执行证物、不接触线上比赛。
【安全修改指南】本实现的完整性校验不是安全凭据，不推断真实网络、手游或 D3D9。
"""
from base64 import b64decode
from binascii import crc32
from hashlib import sha256
from math import isfinite
from pathlib import Path
from struct import Struct

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES, window
from zenith_cold_inputs import digest, original, require


CODE = "GV-120"
CAPTURE_PIN = "37c16447c65d3dbab3df878b1c5de47961cca477b8230c10c623fc0d7cb9309a"
JAVA_PIN = "0386607ab1a717b6cb3bb4383b09daf8f59588150874110c3113f1f9af34a42b"
ROOT = "clean/duel-gv120/"
INDEX = "clean/requirements.json"
TRACE = ROOT + "runs.json"
CAPTURE = ROOT + "capture.py"
JAVA = ROOT + "DuelDecisionProbe.java"
SERVER_LOG = "clean/cold/logs/server"
JAR = "clean/cold/compiled/classes/server.jar"
SERVER_JAR = JAR
NATIVE_FILES = COLD_FILES
COLD_FILES = (*NATIVE_FILES, JAR, SERVER_LOG + ".json", SERVER_LOG + ".out", SERVER_LOG + ".err")
MIDWAY = 500
FOLDERS = tuple(ROOT + f"run-{slot}/" for slot in range(3))
JOBS = ("duel", "replay", "java", "midway", "early")
JSON_JOBS = ("duel", "replay", "midway", "early")
FILES = ("capture.json", "decision.dlr", "tape.bin", "native.clip.frames", "java.full.frames")
JSON_FILES = tuple(f"{job}.{phase}.json" for job in JSON_JOBS for phase in ("in", "out"))
RAW = tuple(folder + name for folder in FOLDERS for name in (*FILES, *JSON_FILES))
EVIDENCE = (*RAW, INDEX, TRACE, CAPTURE, JAVA, JAR, SERVER_LOG + ".json",
            NATIVE_FILES[0], NATIVE_FILES[1], NATIVE_FILES[-1])
RAW_EVIDENCE = (*EVIDENCE, SERVER_LOG + ".out", SERVER_LOG + ".err", *NATIVE_FILES[2:4])
SIZE = 304
CLIP = Struct("<4s7I")
RECORD = Struct("<IIIQ")
UIDS = Struct("<2Q")
INPUT = Struct("<2I")
FRAME = Struct("<4sQ9I")
ACTOR = Struct("<Q6d18I")
JAVA_FILES = ("DuelTimeline", "DuelFrame", "DuelMotion")
CLIENT_FILES = (
    "tools/zenith_physics.py", "tools/zenith_physics_duel.py", "tools/zenith_physics_replay.py",
    "engine_physics_next/zenith_arena.cpp", "zenith/physics/duel_recorder.hpp", "zenith/physics/duel_playback.hpp",
)


def challenge_for(context):
    return normalized({"purpose": "zenith-gv120-decision-clip-v1", "source": context.source,
                       "cold": context.proof[COLD_FILES[0]],
                       "contract": authentic(context.read(INDEX))[CODE]["sha256"]})


def model(roots):
    branch = "server-source/src/main/java/org/jfzr/pvp/arena/"
    server = tuple(branch + name + ".java" for name in JAVA_FILES)
    return {side: {name: original(roots[side] / name) for name in names}
            for side, names in (("server", server), ("client", CLIENT_FILES))}


def snapshot(raw, tick, owners, words):
    require(len(raw) == SIZE and FRAME.unpack_from(raw)[:2] == (b"DUL1", tick), "invalid Java DUL1 clock")
    actors = tuple(ACTOR.unpack_from(raw, offset) for offset in (48, 176))
    for index, actor in enumerate(actors):
        require(actor[0] == owners[index] and actor[-1] == words[index], "wrong practice word or owner")
        require(all(isfinite(value) for value in actor[1:7]), "nonfinite practice state")
    return tuple(actor[7] for actor in actors)


def rows(binary):
    require(len(binary) % SIZE == 0 and len(binary) // SIZE <= 2400, "truncated or excessive raw replay")
    return [binary[at:at + SIZE] for at in range(0, len(binary), SIZE)]


def hashes(frames):
    return [sha256(part).hexdigest() for part in frames]


def terminal(frames, owners, words):
    require(len(frames) >= 1 and len(frames) <= len(words), "invalid natural end")
    for i, frame in enumerate(frames, 1):
        state = snapshot(frame, i, owners, words[i - 1])
        require((min(state) == 0) == (i == len(frames)), "not the first actual terminal frame")
    return state


def window300(packet):
    require(CLIP.size <= len(packet) <= 15652, "invalid decision packet size")
    magic, size, last, count, base, history, warm, checksum = CLIP.unpack_from(packet)
    require(magic == b"DLR1" and size == len(packet), "invalid decision packet")
    require(count == 300 and last >= count, "not a complete terminal 300-frame clip")
    require(base >= 0 and base % 30 == 0 and history == 10 and 0 <= warm < 30, "invalid replay checkpoint")
    require(base + history - 1 + warm + count == last, "invalid decision bounds")
    require(crc32(packet[:28] + packet[32:]) == checksum, "bad recording checksum")
    return last, base, history, warm, count


def align(packet, frames, words):
    last, base, history, warm, count = window300(packet)
    body = CLIP.size + SIZE * history
    require(len(packet) == body + RECORD.size * (warm + count), "wrong replay record length")
    require(last == len(frames) and base >= 1, "clip does not end at first Java terminal")
    require(packet[CLIP.size:body] == b"".join(frames[base - 1:base + history - 1]), "wrong clip checkpoint")
    for i, (a, b, checksum, _) in enumerate(RECORD.iter_unpack(packet[body:]), base + history - 1):
        require([a, b] == words[i] and crc32(frames[i]) == checksum, "different legal replay input or frame")
    return frames[-count:]


def stamped(context, prefix, job, nonce, operator):
    input_name = prefix + job + ".in.json"
    source = context.read(input_name)
    output = context.read(prefix + job + ".out.json")
    require(source["capture_challenge"] == nonce, "old decision challenge")
    require(output["operator"] == operator and output["input_sha256"] == context.proof[input_name],
            "public CLI did not consume bound input")
    return source, output


def controls(context, prefix, nonce, initial):
    mid_src, mid = stamped(context, prefix, "midway", nonce, "duel")
    require(mid_src["frames"] == initial["frames"][:MIDWAY] and mid["archive"]["decision"] is None,
            "midway room falsely emitted a terminal clip")
    _, short = stamped(context, prefix, "early", nonce, "duel")
    early = short["archive"]["decision"]
    require(early["ticks"] == 265 and early["first"] == 1, "short terminal clip was padded or lost")
    require(min(actor["fields"]["hp"] for actor in short["last"]["actors"]) == 0, "short match did not end")
    try:
        window300(b64decode(early["payload"], validate=True))
    except ValueError as error:
        require(str(error) == "not a complete terminal 300-frame clip", "wrong short rejection")
    else:
        raise ValueError("short clip accepted")
    return {"midway_no_decision": True, "short": early["ticks"]}


def verify_run(context, prefix, nonce):
    for name in (*FILES, *JSON_FILES):
        require(context.bound(prefix + name).stat().st_size < 500_000, "decision witness size limit")
    initial, duel = stamped(context, prefix, "duel", nonce, "duel")
    replay_in, replay = stamped(context, prefix, "replay", nonce, "replay")
    archive = duel["archive"]["decision"]
    require(archive is not None and replay_in["payload"] == archive["payload"], "published clip was not replayed")
    packet = context.bound(prefix + "decision.dlr").read_bytes()
    require(packet == b64decode(archive["payload"], validate=True), "CLI archive extraction changed")
    frames = rows(context.bound(prefix + "java.full.frames").read_bytes())
    words = initial["frames"]
    owner = tuple(initial["uids"])
    tape = context.bound(prefix + "tape.bin").read_bytes()
    require(UIDS.unpack_from(tape) == owner and len(owner) == 2 and owner[0] != owner[1], "wrong drill identities")
    require([list(pair) for pair in INPUT.iter_unpack(tape[UIDS.size:])] == words, "Java saw different tape")
    require(duel["sha256_by_tick"][:len(frames)] == hashes(frames), "native duel and full Java timeline differ")
    health = terminal(frames, owner, words)
    ending = align(packet, frames, words)
    require(ending == rows(context.bound(prefix + "native.clip.frames").read_bytes()), "native playback diverged")
    require(replay["sha256_by_tick"] == hashes(ending), "public replay diverged within its 300 frames")
    require(replay["states_sha256"] == sha256(b"".join(ending)).hexdigest(), "wrong terminal clip replay hash")
    return dict(controls(context, prefix, nonce, initial), terminal_hp=health, ticks=len(ending),
                first=len(frames) - len(ending) + 1, last=len(frames), bytes=len(packet),
                decoded_sha256=replay["states_sha256"])


def server_product(context):
    shown = context.read(SERVER_LOG + ".json")
    expected = context.read(COLD_FILES[0])["steps"]["server"]
    require(same(shown, expected) and shown["exit"] == 0, "unrelated cold decision JAR")
    for ext, role in ((".out", "stdout"), (".err", "stderr")):
        require(same(shown[role], original(context.bound(SERVER_LOG + ext))), "server compiler log drift")
    receipt = original(context.bound(JAR))
    require(same(shown["product"], receipt), "wrong cold decision JAR")
    return receipt, shown["end_ns"]


def observed_run(context, prefix, nonce, native, jar, prior, seen):
    process = context.read(prefix + "capture.json")
    require(process["challenge"] == nonce and same(process["library"], native)
            and same(process["jar"], jar), "old decision challenge or unrelated binary")
    for job in JOBS:
        path = context.bound(prefix + (job + ".out.json" if job != "java" else "java.full.frames"))
        prior = window(process["processes"][job], path, prior, seen)
    return prior, verify_run(context, prefix, nonce)


def evaluate(context):
    native, end_native = cold_product(context)
    jar, end_java = server_product(context)
    nonce = challenge_for(context)
    trace = context.read(TRACE)
    require(trace["challenge"] == nonce and same(trace["model"], model(context.roots)), "old decision source")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "wrong decision verifier")
    require(digest(context.bound(CAPTURE)) == CAPTURE_PIN and digest(context.bound(JAVA)) == JAVA_PIN,
            "wrong decision capture implementation")
    timings = max(end_native, end_java)
    seen, parents, results = set(), set(), []
    require(len(trace["runs"]) == len(FOLDERS), "missing decision collectors")
    for prefix, row in zip(FOLDERS, trace["runs"], strict=True):
        parent = context.bound(prefix + "capture.json")
        end = window(row, parent, timings, parents)
        require(context.read(prefix + "capture.json")["pid"] == row["pid"], "wrong decision collector")
        latest, result = observed_run(context, prefix, nonce, native, jar, row["start_ns"], seen)
        require(latest <= end, "child outside decision collector")
        results.append(result)
        timings = end
    require(len(seen) == 15 and all(result == results[0] for result in results), "nonrepeatable decision tracks")
    return {**results[0], "runs": len(results), "formal_acceptance": False,
            "scope": "Linux standalone local practice; not game client or TCP"}


def collect(context, compiler):
    from zenith_duel_decision_cold_capture import collect_decision

    return collect_decision(context, compiler)


def capture_window(context, row):
    runs = context.read(TRACE)["runs"]
    require(len(runs) == len(FOLDERS) and row["pid"] == runs[0]["pid"], "wrong scoped capture process")
    require(row["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= row["end_ns"],
            "outside scoped capture process window")

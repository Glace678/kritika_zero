"""【模块职责】只读复算 Linux 本机 SDL 扳机/摇杆及逐帧 DUL1 证物。
【上游入口与下游输出】冷矩阵供给三份 SDL/原生记录，独立校验预定日程、动作和发布的状态散列。
【线程模型与不变量】验证器不导入客户端脚本、不运行二进制；每个证物有界且绑定冷构建。
【安全修改指南（供人类与轻量 AI 阅读）】虚拟设备和独立练习不是 Steam Deck 真机或原版游戏；不得扩大验收口径。
"""
from hashlib import sha256
import math
from pathlib import Path
import struct

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES, window
from zenith_cold_inputs import original, require


CODE = "GV-54"
ROOT = "clean/pad-linux/"
INDEX = "clean/requirements.json"
TRACE = ROOT + "runs.json"
PROBE = ROOT + "capture.py"
RUNS = tuple(ROOT + f"run-{i}.json" for i in range(3))
EVIDENCE = (INDEX, TRACE, PROBE, *RUNS, COLD_FILES[0], COLD_FILES[1], COLD_FILES[-1])
RAW_EVIDENCE = (INDEX, TRACE, PROBE, *RUNS, *COLD_FILES)
SOURCES = tuple(f"tools/{name}.py" for name in (
    "zenith_pad", "zenith_pad_command", "zenith_pad_sdl", "zenith_pad_window",
    "zenith_pad_practice", "zenith_physics", "zenith_physics_duel",
))
SDL_LIBRARY = "ee3ccdd9b5fead3ea6b55622df02b962ef7f0afd6dc193139e5b9c088f56a43f"
PROBE_SHA = "8360d158f8c1421d9aa0bca8935a7036371964a3018539726e4f60085b985f50"
KEYS = ("x", "y", "a", "b", "up", "right", "down", "left")
BUTTONS = (2, 3, 0, 1, 11, 14, 12, 13)
STICKS = ((0, 0), (5898, 0), (5899, 0), (6000, 0), (12000, 0), (30000, 0),
          (8000, -8000), (16000, -16000), (0, 0))
TICKS = 80


def challenge_for(context):
    contract = authentic(context.read(INDEX))[CODE]["sha256"]
    return normalized({"purpose": "zenith-pad-linux-v1", "code": CODE, "contract": contract,
                       "roots": context.source, "cold": context.proof[COLD_FILES[0]]})


def event_fields(item):
    require(isinstance(item, str) and len(item) == 40, "bad SDL event extent")
    raw = bytes.fromhex(item)
    kind, stamp, owner, key, state = struct.unpack_from("<IIiBB", raw)
    value, = struct.unpack_from("<h", raw, 16)
    require(kind in (0x200, 0x650, 0x651, 0x652, 0x654), "bad recorded SDL event type")
    return kind, stamp, owner, key, state, value


def events(rows):
    require(len(rows) == TICKS, "missing SDL frames")
    decoded = []
    for row in rows:
        require(len(row["sdl"]) <= 40 and len(row["batch"]) <= 20, "overlong SDL trace")
        decoded.append([event_fields(raw) for raw in row["sdl"]])
    stamps = []
    for row in decoded:
        stamps.extend(event[1] for event in row)
    require(stamps == sorted(stamps) and stamps[-1] - stamps[0] >= 1000, "nonphysical SDL clock")
    return decoded


def sdl_check(rows, source):
    decoded = events(rows)
    own, foreign, viewport = (source[key] for key in ("identity", "foreign", "window_id"))
    require(own != foreign and own >= 0 and foreign >= 0 and viewport > 0, "invalid SDL source ownership")
    for index, key in enumerate(BUTTONS * 2):
        down = 3 + 3 * (index % 8) + 26 * (index // 8)
        for tick, kind, state in ((down, 0x651, 1), (down + 2, 0x652, 0)):
            require(any(r[:1] == (kind,) and r[2:5] == (own, key, state) for r in decoded[tick - 1]),
                    "physical SDL button diff")
            require(rows[tick - 1]["batch"] == [["button", KEYS[index % 8], bool(state)]],
                    "wrong selected SDL button")
        require(not rows[down]["batch"] and not decoded[down], "repeated physical state emitted")
    for t, kind in ((54, 0x651), (55, 0x652)):
        require(any(r[0] == kind and r[2:4] == (foreign, 2) for r in decoded[t - 1]), "missing foreign SDL edge")
        require(not rows[t - 1]["batch"], "foreign SDL button reached practice")
    require(any(r[0] == 0x200 and r[2:4] == (viewport, 13) for r in decoded[61]), "missing SDL focus loss")
    require(any(r[0] == 0x200 and r[2:4] == (viewport, 12) for r in decoded[63]), "missing SDL focus regain")
    require(rows[61]["batch"] == [["focus", False]] and rows[79]["batch"] == [["focus", False]],
            "missing focus barrier or disconnect cleanup")
    require(rows[63]["batch"][0] == ["focus", False] and rows[63]["batch"][-1] == ["focus", True],
            "held buttons were not resynchronized")
    active = dict.fromkeys((4, 5), 0)
    stick = dict.fromkeys((0, 1), 0)
    for i, packet in enumerate(decoded):
        for kind, _, owner, key, _, level in packet:
            if kind == 0x650 and owner == own and key in stick:
                stick[key] = level
            if kind == 0x650 and owner == own and key in active:
                active[key] = level
        if i == 55:
            require(tuple(active.values()) == (32767, 32767), "missing physical overlap")
        if 66 <= i < 75:
            require(tuple(stick.values()) == STICKS[i - 66], "SDL stick schedule drift")


def radial(x, y):
    a, b = x / 32767, -y / 32768
    length = math.hypot(a, b)
    if length <= .18:
        return 0., 0.
    unit = (length - .18) / .82
    scale = (3. - 2. * unit) * unit**2 / length
    return a * scale, b * scale


def edges(run):
    observations = run["observations"]
    require(len(observations) == TICKS, "missing practice ticks")
    actual = []
    for row in observations:
        actual.extend(row["events"])
    expected = []
    for i, key in enumerate(KEYS * 2, 1):
        expected.extend((("down", i, key, i), ("up", i, key, i)))
    expected.extend((("down", 17, "x", 1), ("cancel", 17, "x", 1), ("down", 18, "b", 4), ("up", 18, "b", 4)))
    observed = [(event["phase"], event["serial"], event["key"], event["slot"]) for event in actual]
    require(observed == expected, "wrong slot ownership, repeat, or missing focus release")
    require(all(e["action"] == "skill" and e["skill"] == 4000 + e["slot"] for e in actual), "wrong skill")
    require(not any(row["armed"] for row in observations[61:65]) and observations[65]["armed"],
            "neutral focus rearm failed")
    require(not observations[79]["armed"], "disconnected device remains armed")
    require(run["simultaneous_trigger_rejections"] == run["inactive_rejections"] == 1, "wrong rejection counts")
    require(not run["unprojected_at_end"] and not run["unbound_rejections"], "practice discarded live slots")
    return observations


def frame_words(obs, run):
    words = []
    require(len(run["frames"]) == TICKS, "missing practice words")
    for tick, item in enumerate(obs, 1):
        x, z = ((0., 0.) if not 67 <= tick <= 75 else radial(*STICKS[tick - 67]))
        actual = (item["view"]["x"], item["view"]["z"])
        require(item["tick"] == tick and math.dist(actual, (x, z)) < 1e-12, "radial dead-zone drift")
        x_bit = 1 if x >= .25 else 0
        bit = x_bit | (4 if z >= .25 else 0)
        if item["projected_request"] is not None:
            bit |= 16
        words.append([bit, 0])
    requests = [row["projected_request"] for row in obs if row["projected_request"] is not None]
    require(requests == list(range(1, 19)) and words == run["frames"], "wrong native command schedule")
    return words


def dul1(states, words, hashes):
    require(len(states) == TICKS + 1 and len(hashes) == TICKS, "missing DUL1 history")
    for tick, (item, input_word) in enumerate(zip(states, [[0, 0], *words], strict=True)):
        require(isinstance(item, str) and len(item) == 608, "truncated DUL1 state")
        frame = bytes.fromhex(item)
        require(struct.unpack_from("<4sQ", frame) == (b"DUL1", tick), "wrong native phase")
        for slot, offset in enumerate((48, 176)):
            identity, = struct.unpack_from("<Q", frame, offset)
            value, = struct.unpack_from("<I", frame, offset + 124)
            require(identity == 101 + slot and value == input_word[slot], "native control word not consumed")
        require(tick == 0 or sha256(frame).hexdigest() == hashes[tick - 1], "native history digest mismatched")
    return hashes[-1]


def recompute(document, challenge, library, pid):
    source = document["source"]
    require(document["pid"] == pid and document["challenge"] == challenge, "wrong SDL process or challenge")
    require(document["nativeSha256"] == library["sha256"], "wrong SDL native library")
    require(source["source"] == "sdl2" and source["version"] == [2, 32, 4], "wrong SDL interface")
    require(source["stopped"] == "controller-disconnected-or-remapped", "missing detach")
    sdl_check(document["polls"], source)
    run = document["run"]
    words = frame_words(edges(run), run)
    return dul1(document["states"], words, run["sha256_by_tick"])


def evaluate(context):
    native, recent = cold_product(context)
    nonce = challenge_for(context)
    trace = context.read(TRACE)
    require(trace["challenge"] == nonce and same(trace["native"], native), "wrong SDL capture context")
    require(trace["sdl_sha256"] == SDL_LIBRARY and same(trace["probe"], original(context.bound(PROBE))),
            "wrong SDL capture tool or library")
    require(trace["probe"]["sha256"] == PROBE_SHA, "untrusted SDL capture source")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "wrong SDL verifier")
    for name in SOURCES:
        path = context.roots["client"] / name
        require(same(trace["sources"][name], original(path)), "SDL client source drift")
    rows = trace["runs"]
    require(len(rows) == 3, "missing SDL processes")
    end_states = []
    seen = set()
    for name, row in zip(RUNS, rows, strict=True):
        path = context.bound(name)
        require(path.stat().st_size < 256000, "oversized SDL evidence")
        recent = window(row, path, recent, seen)
        end_states.append(recompute(context.read(name), nonce, native, row["pid"]))
    require(len(set(end_states)) == 1, "nonrepeatable SDL drill")
    return {"scope": "Linux SDL2 virtual joystick + native standalone practice; no Steam Deck or live game",
            "ticks_per_run": TICKS, "unique_chord_slots": 16, "zero_cross_key": True,
            "native_end_sha256": end_states[0], "runs": len(seen)}

def capture_window(context, outer):
    rows = context.read(TRACE)["runs"]
    require(outer["pid"] == rows[0]["pid"], "different SDL capture process")
    require(outer["start_ns"] <= rows[0]["start_ns"], "SDL capture before designated window")
    require(rows[-1]["end_ns"] <= outer["end_ns"], "SDL capture outside designated window")

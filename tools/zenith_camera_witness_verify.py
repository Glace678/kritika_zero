"""【模块职责】独立复算 GV-22 原生屏幕相机弹簧的四通道数值证物。
【上游入口与下游输出】读取可信本轮挑战、输入哈希、三个进程轨迹；不执行库或其他产物。
【线程模型与不变量】逻辑时钟固定，绝对误差从零时刻的驱动方程求得，不依赖采集器的递推。
【安全修改指南】本程序仅认证视觉算子子件，不证明 Windows 游戏渲染流程或完整 GV-22。
"""

import argparse
from hashlib import sha256
import json
import math
from pathlib import Path
import struct

from zenith_cold_audit import claim
from zenith_cold_inputs import digest, require

FPS = (30, 60, 144, 240)
EVENTS = (37, 113, 271, 601)
SHARED_TICKS = tuple(sorted(set(range(120, 721, 120)) | set(EVENTS)))
CHANNELS = ("x_m", "y_m", "z_m", "fov_rad")
LIMIT = 1.e-5
FREQUENCY = 38.
DECAY = .58 * FREQUENCY
BETA = math.sqrt(FREQUENCY * FREQUENCY - DECAY * DECAY)
HEADER = struct.Struct("<8s32s32s32sBI")
SAMPLE = struct.Struct("<4H12d")


def file_at(root, suffix):
    path = root / suffix
    require(path.is_file() and path.resolve(strict=True) == path, "indirect witness: " + suffix)
    return path


def normalized(book):
    raw = json.dumps(book, sort_keys=True, separators=(",", ":")).encode("ascii")
    return sha256(raw).hexdigest()


def check_build(source, root):
    meta = claim(file_at(root, "build.json"))
    book = meta["inputs"]
    names = set()
    for folder in ("engine_physics_next", "zenith/physics", "native_runtime_bridge/camera_director"):
        for path in (source / folder).rglob("*"):
            if path.is_file() and (path.suffix in (".h", ".hpp", ".cpp") or path.name == "Makefile"):
                names.add(path.relative_to(source).as_posix())
    names.update(("tools/zenith_physics.py", "tools/zenith_physics_motion.py",
                  "tools/zenith_camera_witness_capture.py"))
    require(set(book) == names, "source inventory")
    for name in sorted(names):
        require(digest(file_at(source, name)) == book[name], "changed source: " + name)
    require(normalized(book) == meta["source_sha256"], "wrong source fingerprint")
    library = file_at(root, "compiled/libkritika_physics_next.so")
    require(digest(library) == meta["library_sha256"], "wrong binary fingerprint")
    require(digest(file_at(root, "build.log")) == meta["build_log_sha256"], "wrong build log")
    command = meta["command"]
    require(len(command) == 6 and command[:3] == ["make", "-j1", "-C"], "unexpected build recipe")
    require(Path(command[3]).is_absolute() and Path(command[3]).name == "engine_physics_next",
            "wrong native source role")
    require(command[4] == "ultra" and command[5].startswith("OUT="), "wrong native target")
    output = Path(command[5][4:])
    require(output.is_absolute() and output.name == "compiled", "wrong native output role")
    require(0 < meta["build_start_ns"] < meta["build_end_ns"], "invalid build times")
    return meta


def schedule(nonce, lane, trial, axis):
    dimensions = ((.12, .18, .15, .044), (2.8, 2.2, 1.6, .65))

    def value(block):
        key = bytes([lane, trial, block])
        sequence = sha256(nonce + key).digest()
        a, b = sequence[2 * axis:2 * axis + 2]
        fraction = (a + b * 256) / 65535.
        unit = dimensions[block != 0][axis]
        return math.copysign(unit * (.22 + .78 * fraction), (-1) ** (trial + axis + block))

    impulses = [(tick / 720., value(index + 2)) for index, tick in enumerate(EVENTS)]
    return value(0), value(1), impulses


def green(position, velocity, elapsed):
    angle = BETA * elapsed
    sine = math.sin(angle)
    cosine = math.cos(angle)
    scale = math.exp(-DECAY * elapsed)
    coefficient = (velocity + DECAY * position) / BETA
    displacement = position * cosine + coefficient * sine
    derivative = BETA * (coefficient * cosine - position * sine)
    return displacement * scale, (derivative - DECAY * displacement) * scale


def solution(scenario, when, include_now=False):
    position, velocity, impulse = scenario
    x, speed = green(position, velocity, when)
    for instant, strength in impulse:
        if instant < when or (include_now and instant == when):
            added_x, added_v = green(0., strength, when - instant)
            x += added_x
            speed += added_v
    return x, speed


def envelope(position, velocity):
    return math.hypot(position, (velocity + DECAY * position) / BETA)


def interval_peak(scenario, start, end, finish):
    first, first_speed = solution(scenario, start, include_now=True)
    last, last_speed = finish
    low = start
    high = end
    candidate = max((first, last), key=abs)
    if first_speed * last_speed < 0:
        # Within one substep, the harmonic derivative has at most one root.
        for _ in range(36):
            mid = (low + high) / 2
            _, derivative = solution(scenario, mid)
            if derivative * first_speed > 0:
                low = mid
            else:
                high = mid
        extremum, _ = solution(scenario, (low + high) / 2)
        return max((candidate, extremum), key=abs), abs(extremum) > abs(candidate)
    return candidate, False


def empty_axis():
    keys = ("position", "velocity", "envelope", "true_peak", "missing_frame_peak")
    return {key: 0. for key in keys}


def inspect_axis(axis, values, fixture, begin, end, summary):
    point = values[axis]
    speed = values[axis + 4]
    peak = values[axis + 8]
    finish = solution(fixture, end)
    expected_peak, interior = interval_peak(fixture, begin, end, finish)
    amplitude = envelope(point, speed)
    crosschecks = {"position": abs(point - finish[0]), "velocity": abs(speed - finish[1]),
                   "envelope": abs(amplitude - envelope(*finish)), "true_peak": abs(peak - expected_peak),
                   "missing_frame_peak": abs(abs(point) - abs(expected_peak))}
    for key, error in crosschecks.items():
        summary[key] = max(summary[key], error)
    for key in ("position", "velocity", "envelope", "true_peak"):
        require(crosschecks[key] < LIMIT, f"{CHANNELS[axis]} {key} drift at {end:.9f}s")
    return (abs(peak), amplitude, interior)


def path_result(stream, nonce, slot, trial, fps, summary):
    cuts = sorted(set(range(0, 721, 720 // fps)) | set(EVENTS))
    fixtures = [schedule(nonce, slot, trial, axis) for axis in range(4)]
    peaks = [0.] * 4
    stamps = {}
    roots = 0
    for start, stop in zip(cuts, cuts[1:]):
        raw = stream.read(SAMPLE.size)
        require(len(raw) == SAMPLE.size, "incomplete samples")
        values = SAMPLE.unpack(raw)
        require(values[:4] == (trial, fps, start, stop), "wrong rate/time/sample sequence")
        require(all(math.isfinite(value) for value in values[4:]), "nonfinite sample")
        residuals = inspect_step(values[4:], fixtures, start, stop, summary, peaks)
        roots += sum(row[2] for row in residuals)
        if stop in SHARED_TICKS:
            stamps[stop] = [row[1] for row in residuals]
    return peaks, stamps, len(cuts) - 1, roots


def inspect_step(values, fixtures, start, stop, summary, peaks):
    rows = []
    for axis in range(4):
        data = inspect_axis(axis, values, fixtures[axis], start / 720., stop / 720., summary[axis])
        peaks[axis] = max(peaks[axis], data[0])
        rows.append(data)
    return rows


def cross_rate(paths, peaks, envelopes):
    for axis in range(4):
        maxima = [row[0][axis] for row in paths]
        peaks[axis] = max(peaks[axis], max(maxima) - min(maxima))
        for when in SHARED_TICKS:
            radii = [row[1][when][axis] for row in paths]
            envelopes[axis] = max(envelopes[axis], max(radii) - min(radii))
        require(peaks[axis] < LIMIT and envelopes[axis] < LIMIT, "framerate drift " + CHANNELS[axis])


def verify_run(path, row, nonce, build, summary, peaks, envelopes):
    require(path.stat().st_size == row["size"] <= 1 << 20, "unexpected trace size")
    require(digest(path) == row["sha256"], "trace changed")
    with path.open("rb") as stream:
        code, challenge, source, library, slot, pid = HEADER.unpack(stream.read(HEADER.size))
        require((code, challenge, slot, pid) == (b"ZCAM22V1", nonce, row["slot"], row["pid"]),
                "wrong capture identity/challenge")
        require(source.hex() == build["source_sha256"], "sample source")
        require(library.hex() == build["library_sha256"], "sample binary")
        count = 0
        roots = 0
        for trial in range(3):
            paths = [path_result(stream, nonce, slot, trial, fps, summary) for fps in FPS]
            cross_rate(paths, peaks, envelopes)
            count += sum(item[2] for item in paths)
            roots += sum(item[3] for item in paths)
        require(stream.read(1) == b"", "unexpected trace data")
    return count, roots


def verify(source, root, expected):
    require(len(expected) == 64 and bytes.fromhex(expected).hex() == expected, "bad independent challenge")
    build = check_build(source, root)
    runs = claim(file_at(root, "runs.json"))
    require(runs["challenge"] == expected and len(runs["runs"]) == 3, "old challenge or missing runs")
    nonce = bytes.fromhex(expected)
    pids = set()
    summary = [empty_axis() for _ in CHANNELS]
    peaks = [0.] * 4
    envelopes = [0.] * 4
    count = 0
    roots = 0
    last = build["build_end_ns"]
    for slot, row in enumerate(runs["runs"]):
        require(row["slot"] == slot and type(row["pid"]) is int and row["pid"] > 0, "bad process identity")
        require(row["pid"] not in pids and last <= row["start_ns"] < row["end_ns"], "reused or overlapping run")
        pids.add(row["pid"])
        last = row["end_ns"]
        trace = file_at(root, f"run-{slot}.bin")
        samples, interior = verify_run(trace, row, nonce, build, summary, peaks, envelopes)
        count += samples
        roots += interior
    for axis, name in enumerate(CHANNELS):
        require(summary[axis]["missing_frame_peak"] > LIMIT, "frame-end-only counterexample missing: " + name)
        summary[axis].update(cross_rate_peak=peaks[axis], cross_rate_envelope=envelopes[axis])
    return {"scope": "Linux public camera spring, not Windows/game playback", "intervals": count,
            "channel_samples": count * 4, "interior_signed_peaks": roots, "processes": len(pids),
            "frame_rates": list(FPS), "expected_challenge": expected,
            "channels": dict(zip(CHANNELS, summary)), "build": build["library_sha256"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--expected-challenge", required=True)
    values = parser.parse_args()
    try:
        report = verify(values.source.resolve(), values.evidence.resolve(), values.expected_challenge)
    except (ValueError, OSError, TypeError, KeyError, struct.error) as error:
        parser.exit(2, "Camera witness rejected: " + str(error) + "\n")
    print(json.dumps(report, allow_nan=False, sort_keys=True, indent=2))


if __name__ == "__main__":
    main()

"""【模块职责】记录真实相机在平滑移动锚点、静态边墙和旋转柱旁的逐帧结果。
【上游入口与下游输出】使用已构建现有原生库，只写新压缩记录, 复算连续阻尼和扫掠。
【线程模型与不变量】场景单写，完整记录原始输出，包括被拒帧；无未来控制量。
【安全修改指南】不混同墙体、地面边界和绕柱；不可把冻结或拒绝当平滑通过。
"""
import argparse
import ctypes
import gzip
import json
import math
import os
from pathlib import Path
import sys
import time

from zenith_camera_domain_geometry import Block, ground_margin, squared, triangles
from zenith_cold_inputs import digest, require

RATES = (30, 60, 120, 144, 240)
CASES = ("wall", "edge", "column", "mirror", "near", "far", "free")
RADIUS = .28


def authored(scene):
    if scene in ("edge", "free"):
        return (), {}
    if scene == "wall":
        block = Block((10., 3.5, 1.95), (8., 3.5, .05), 0.)
        return (block,), triangles((block,))
    angle = -.51 if scene == "mirror" else .51
    block = Block((10., 3., 5.), (.09, 4., .16), angle)
    return (block,), triangles((block,))


def anchor(case, time):
    progress = math.sin(math.pi * time / 2.) ** 2
    if case == "free":
        return [10., 1.6, 8.], 0.
    if case in ("column", "mirror", "near", "far"):
        side = -1. if case == "mirror" else 1.
        x = 10. + side * (3. * progress - 1.5)
        depth = {"near": 7., "far": 8.25}.get(case, 7.5)
        return [x, 1.6, depth], side * .07 * math.sin(math.pi * time)
    offset = 2. if case == "wall" else 0.
    return [10., 1.6, offset + 5.5 - 5.13 * progress], 0.


def requested(case, index, rate):
    if case != "free":
        return 4.5
    if rate // 4 <= index < rate:
        return 2.
    return 4.5


def setup(binding, lib):
    native = ctypes.CDLL(str(lib))
    binding.configure(native)
    require(hasattr(native, "kpu_camera_step_ground_domain"), "bounded production ABI absent")
    return native


def row(binding, case, index, rate, room, data):
    old_pose, image, step = data
    point, yaw = anchor(case, index / rate)
    order = binding.parameters(dict(first=point, yaw=yaw, pitch=0., length=requested(case, index, rate),
                                    minimum=.1, maximum=12., focus=0., seconds=1 / rate))
    before = state(old_pose)
    unchanged = bytes(old_pose), bytes(image)
    result = step(room, order, old_pose, image)
    require(result == 1 or unchanged == (bytes(old_pose), bytes(image)), "rejected frame changed output")
    after = state(old_pose)
    return dict(case=case, rate=rate, tick=index, status=result, point=point, yaw=yaw, before=before,
                pose=after, flags=image.flags, target=image.limit, requested=image.desired,
                slide=image.avoidance, casts=image.casts, forward=list(image.forward))


def state(pose):
    return [pose.length, pose.velocity, *pose.eye, pose.yaw, pose.pitch, pose.slide, pose.live]


def track(native, binding, case, rate, legacy, stream):
    _, mesh = authored(case)
    flat = (ctypes.c_float * 30)()
    room = native.kpu_camera_create(binding.geometry(mesh, (flat, 6, 5, 4., 4.)))
    require(room, "camera failed to create simulation scene")
    step = native.kpu_camera_step if legacy else native.kpu_camera_step_ground_domain
    data = binding.Pose(), binding.Frame(), step
    try:
        for index in range(2 * rate + 1):
            sample = row(binding, case, index, rate, room, data)
            stream.write(json.dumps(sample, allow_nan=False, separators=(",", ":")) + "\n")
    finally:
        native.kpu_camera_release(room)


def evolve(length, velocity, target, dt):
    gap = length - target
    inward = gap > 0. or (gap == 0. and velocity > 0.)
    omega = 42. if inward else 5.5
    slope = velocity + omega * gap
    crossing = math.inf
    if slope:
        crossing = -gap / slope
    split = 0. < crossing < dt
    if split:
        gap = 0.
        velocity = slope * math.exp(-omega * crossing)
        dt -= crossing
        omega = 5.5 if inward else 42.
    phase = dt * omega
    exp = math.exp(-phase)
    return (target + exp * ((1 + phase) * gap + dt * velocity),
            exp * (-omega * phase * gap + (1 - phase) * velocity), split)


def boundary_velocity_gap(length, velocity, target, dt):
    offset = length - target
    inward = offset > 0. or (offset == 0. and velocity > 0.)
    omega = 42. if inward else 5.5
    slope = velocity + omega * offset
    if slope == 0.:
        return 0.
    crossing = -offset / slope
    if not 0. < crossing < dt:
        return 0.
    exp = math.exp(-omega * crossing)
    left = exp * (velocity - omega * slope * crossing)
    # At the zero-displacement crossing the right-branch initial derivative equals the carried speed.
    right = exp * slope
    return abs(left - right)


def observe(samples, boxes, rate):
    hard = rejected = clashes = void = crosses = slides = 0
    error = largest_jump = switch_gap = 0.
    for row in samples:
        if row["status"] != 1:
            rejected += 1
            continue
        _, _, *eye = row["pose"][:5]
        point = row["point"]
        old = row["before"]
        void += ground_margin(eye) < 0.
        if boxes:
            distances = [squared(point, eye, box) for box in boxes]
            if old[8]:
                distances.extend(squared(old[2:5], eye, box) for box in boxes)
            clashes += min(distances) < RADIUS ** 2
        slides += abs(row["slide"]) > 1.e-9
        if not old[8]:
            continue
        length, speed, split = evolve(*old[:2], row["target"], 1. / rate)
        residual = max(abs(length - row["pose"][0]), abs(speed - row["pose"][1]))
        if row["flags"] & 4:
            hard += 1
            largest_jump = max(largest_jump, residual)
        else:
            error = max(error, residual)
            crosses += split
            switch_gap = max(switch_gap, boundary_velocity_gap(*old[:2], row["target"], 1. / rate))
    return dict(hard=hard, rejected=rejected, clashes=clashes, void=void, crossings=crosses,
                slides=slides, max_continuous_residual=error, max_hard_residual=largest_jump,
                max_switch_derivative_gap=switch_gap)


def inferred_rate(observed, dt):
    low, high = 0., 60.
    for _ in range(64):
        mid = (low + high) * .5
        if (1. + mid * dt) * math.exp(-mid * dt) > observed:
            low = mid
        else:
            high = mid
    return (low + high) * .5


def fit_response(rows, rate):
    refined = {}
    for shrink, start in ((True, rate // 4), (False, rate)):
        prior = rows[start]["before"]
        target = rows[start]["target"]
        sample = rows[start]["pose"]
        dt = 1. / rate
        # For negligible residual mean velocity, use measured step normalized with exact known initial state.
        omega = 42. if shrink else 5.5
        error = abs(prior[1])
        require(error < 1.e-8, "free-space frequency fit contaminated by nonstationary initial value")
        ratio = (sample[0] - target) / (prior[0] - target)
        actual = inferred_rate(ratio, dt)
        require(abs(actual - omega) < 2.e-5, "actual response frequency drifted")
        refined["inferred_inward" if shrink else "inferred_outward"] = actual
    return refined


def read_rows(stream, case, rate):
    prior = [0.] * 9
    items = []
    for index in range(2 * rate + 1):
        data = stream.readline(8193)
        require(0 < len(data) <= 8192 and data.endswith("\n"), "camera raw frame size/coverage")
        row = json.loads(data)
        require((row["case"], row["rate"], row["tick"]) == (case, rate, index), "sample order")
        require((row["point"], row["yaw"]) == anchor(case, index / rate), "different inputs")
        require(row["before"] == prior and len(row["pose"]) == 9, "broken camera state continuity")
        require(all(math.isfinite(val) for val in row["pose"]), "non-finite native camera state")
        prior = row["pose"]
        items.append(row)
    return items


def summarize(path):
    results = []
    with gzip.open(path, "rt", encoding="utf-8") as stream:
        for case in CASES:
            boxes, _ = authored(case)
            for rate in RATES:
                rows = read_rows(stream, case, rate)
                summary = observe(rows, boxes, rate)
                if case == "free":
                    summary.update(fit_response(rows, rate))
                results.append(dict(case=case, rate=rate, **summary))
        require(not stream.read(1), "trailing capture")
    return results


def unavailable_control(native, binding):
    _, mesh = authored("wall")
    flat = (ctypes.c_float * 30)()
    room = native.kpu_camera_create(binding.geometry(mesh, (flat, 6, 5, 4., 4.)))
    require(room, "negative wall scene")
    results = {}
    try:
        for mode in ("kpu_camera_step", "kpu_camera_step_ground_domain"):
            step = getattr(native, mode)
            pose = binding.Pose()
            frame = binding.Frame()
            order = binding.parameters(dict(first=[10., 1.6, 7.5], yaw=0., pitch=0., length=4.5,
                                            minimum=.1, maximum=12., focus=0., seconds=1. / 240.))
            require(step(room, order, pose, frame) == 1, "negative seed pose")
            before = (bytes(pose), bytes(frame))
            order.first[2] = 2.37
            result = step(room, order, pose, frame)
            after = (bytes(pose), bytes(frame))
            results[mode] = dict(status=result, flags=frame.flags,
                                 before=[part.hex() for part in before], after=[part.hex() for part in after])
    finally:
        native.kpu_camera_release(room)
    return results


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--client", type=Path, required=True)
    cli.add_argument("--lib", type=Path, required=True)
    cli.add_argument("--out", type=Path, required=True)
    cli.add_argument("--challenge", required=True)
    cli.add_argument("--expected-library", required=True)
    args = cli.parse_args()
    sys.path.insert(0, str(args.client.resolve(strict=True) / "tools"))
    import zenith_physics_camera as binding

    require(Path(binding.__file__).resolve() == args.client.resolve() / "tools/zenith_physics_camera.py",
            "wrong active camera binding")
    require(digest(args.lib) == args.expected_library, "wrong exact camera library")
    native = setup(binding, args.lib.resolve(strict=True))
    begun = time.monotonic_ns()
    with gzip.open(args.out, "xt", encoding="utf-8", compresslevel=4) as out:
        for case in CASES:
            for rate in RATES:
                track(native, binding, case, rate, False, out)
    negative = unavailable_control(native, binding)
    print(json.dumps(dict(raw=digest(args.out), library=digest(args.lib), challenge=args.challenge,
                          pid=os.getpid(), start_ns=begun, end_ns=time.monotonic_ns(), negative=negative)))


if __name__ == "__main__":
    main()

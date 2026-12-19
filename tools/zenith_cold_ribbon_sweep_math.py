"""【模块职责】只读复算三万条高速 240Hz 原生刀光的逐帧姿态与三角拓扑。
【上游入口与下游输出】每份 trace 为投影基向量和原生双边时间序列；汇报角度、速度、最小分离量。
【线程模型与不变量】图元不执行，再读原始几何；夹具负控必须破坏相应数值条件后拒绝。
【安全修改指南】结果不覆盖原游戏客户端渲染或未测试的任意曲线域；不接受空集合、NaN 或无穷。
"""
import argparse
from gzip import open as gzopen
import json
from pathlib import Path

import numpy as np

RATE = 240
TRIALS = 10000
KEY_FRAMES = 25
VECTORS = 17
WIDTH = 6 + KEY_FRAMES * VECTORS
TEST_ROWS = 128
ATOL = 1.e-12
ANGLE_LIMIT = 3.5


def expect(criterion, message):
    if not np.all(criterion):
        raise ValueError(message)


def parse(raw):
    values = np.frombuffer(raw, dtype="<f8").reshape((-1, WIDTH))
    expect(np.isfinite(values), "nonfinite original native frame")
    basis = values[:, :6].reshape((-1, 2, 3))
    rows = values[:, 6:].reshape((-1, KEY_FRAMES, VECTORS))
    gram = basis @ np.swapaxes(basis, -1, -2)
    expect(np.abs(gram - np.eye(2)) < ATOL, "invalid two-axis projection")
    return basis, rows


def length(items):
    return np.linalg.norm(items, axis=-1)


def angle(a, b):
    return np.degrees(np.arctan2(length(np.cross(a, b)), np.einsum("...k,...k->...", a, b)))


def transport(t, n):
    base = t[:, :-1]
    next_t = t[:, 1:]
    normal = n[:, :-1]
    inner = np.einsum("...k,...k->...", base, next_t)
    expect(inner > -.999, "antiparallel consecutive frames")
    axis = np.cross(base, next_t)
    horizontal = np.cross(axis, normal)
    return normal + horizontal + np.cross(axis, horizontal) / (1 + inner[:, :, None])


def dynamics(samples):
    expected_time = np.arange(KEY_FRAMES)[None, :] / RATE
    expect(samples[:, :, 15] == expected_time, "not a uniform 240 Hz sample schedule")
    speed = np.min(RATE * np.diff(samples[:, :, 16], axis=1))
    expect(speed > 6., "not a high-speed trajectory")
    direction = samples[:, :, 3:6]
    normal = samples[:, :, 6:9]
    norms = np.stack((length(direction), length(normal)), axis=-1)
    inners = np.einsum("...k,...k->...", direction, normal)
    expect(np.abs(norms - 1.) < ATOL, "frame is not normalized")
    expect(np.abs(inners) < ATOL, "frame is not orthogonal")
    turn = np.max(angle(direction[:, :-1], direction[:, 1:]), axis=1)
    expect(turn > 5., "fixture lacks actual curvature")
    roll = angle(transport(direction, normal), normal[:, 1:])
    raw = angle(normal[:, :-1], normal[:, 1:])
    expect(roll < ANGLE_LIMIT, "Bishop roll jump")
    expect(raw < ANGLE_LIMIT, "discontinuous neighboring normal")
    return float(speed), float(np.max(roll)), float(np.max(raw))


def orient(a, b, c):
    d = b - a
    e = c - a
    return d[..., 0] * e[..., 1] - d[..., 1] * e[..., 0]


def flanks(basis, rows):
    center, left, right = rows[:, :, :3], rows[:, :, 9:12], rows[:, :, 12:15]
    expect(length((left + right) * .5 - center) < ATOL, "left/right edges do not center on the path")
    axis = right - left
    normal = rows[:, :, 6:9]
    width = np.einsum("...k,...k->...", axis, normal)
    expect(width > 0., "collapsed or reversed station")
    scale = np.maximum(1., np.maximum(length(left), length(right)))
    allowance = 32 * np.finfo(np.float64).eps * scale
    expect(length(axis - width[:, :, None] * normal) <= allowance, "strip is not frame-aligned in metres")
    projection = np.swapaxes(basis, -1, -2)
    return left @ projection, right @ projection


def faces(left, right):
    a, b = left[:, :-1], right[:, :-1]
    c, d = left[:, 1:], right[:, 1:]
    area = np.stack((orient(a, d, b), -orient(a, d, c), -orient(b, c, a), orient(b, c, d)))
    expect(area > 1.e-7, "folded/self-crossed triangle strip panel")
    return float(np.min(area))


def separation(left, right):
    i, j = np.triu_indices(KEY_FRAMES, k=1)
    a, b = left[:, i], right[:, i]
    c, d = left[:, j], right[:, j]
    area = np.stack((-orient(a, b, c), -orient(a, b, d), orient(c, d, a), orient(c, d, b)))
    expect(area > 1.e-7, "rotated or intersecting projected stations")
    return float(np.min(area))


def rejection(test, *args):
    try:
        test(*args)
    except ValueError:
        return
    raise ValueError("negative control did not fail")


def controls(left, right, rows, basis):
    l, r = left[:1].copy(), right[:1].copy()
    l[:, [7, 12]] = l[:, [12, 7]]
    r[:, [7, 12]] = r[:, [12, 7]]
    rejection(separation, l, r)
    l, r = left[:1].copy(), right[:1].copy()
    l[:, 7], r[:, 7] = r[:, 7].copy(), l[:, 7].copy()
    rejection(faces, l, r)
    twist = rows[:1].copy()
    twist[:, 7, 6:9] *= -1
    rejection(dynamics, twist)
    time = rows[:1].copy()
    time[:, 7, 15] = time[:, 8, 15]
    rejection(dynamics, time)
    displaced = rows[:1].copy()
    tangent = displaced[:, 7, 3:6] * 1.e-7
    displaced[:, 7, 9:12] -= tangent
    displaced[:, 7, 12:15] += tangent
    rejection(flanks, basis[:1], displaced)


def measure(path):
    minimum = float("inf")
    roll, raw = 0., 0.
    split, panel = minimum, minimum
    offset = 0
    with gzopen(path, "rb") as stream:
        while offset < TRIALS:
            batch = min(TEST_ROWS, TRIALS - offset)
            blob = stream.read(batch * WIDTH * 8)
            expect(len(blob) == batch * WIDTH * 8, "short native ribbon stream")
            basis, rows = parse(blob)
            speed, local_roll, local_raw = dynamics(rows)
            left, right = flanks(basis, rows)
            if offset == 0:
                controls(left, right, rows, basis)
            split = min(split, separation(left, right))
            panel = min(panel, faces(left, right))
            minimum = min(minimum, speed)
            roll, raw = max(roll, local_roll), max(raw, local_raw)
            offset += batch
        expect(stream.read(1) == b"", "unexpected bytes after all trials")
    pairs = offset * (KEY_FRAMES - 1)
    return dict(trials=offset, rate=RATE, frames_per_trial=KEY_FRAMES, adjacent_frame_pairs=pairs,
                minimum_m_s=minimum, max_roll_deg=roll, max_normal_jump_deg=raw,
                projected_min_partition_m2=split, projected_min_face_m2=panel, controls_rejected=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arrays", nargs=3, type=Path)
    args = parser.parse_args()
    result = [measure(item) for item in args.arrays]
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()

"""【模块职责】从刚冷编的镜头库采集每次原生球扫及正常有限地面控制。
【上游入口与下游输出】可信调用方给出库的已验证摘要和三个固定窗口之一，输出原始轨迹。
【线程模型与不变量】每个子进程独占一条轨迹；保存所有尝试，拒绝覆盖已有产物。
【安全修改指南】不接受回执命令；独立复算不能从此模块或证据目录加载动态库。
"""
import ctypes
import gzip
import json
from math import cos, pi, sin
import os
from pathlib import Path
import re
import sys
import time

from zenith_camera_domain_geometry import Block, RECORD, authored, triangles
from zenith_cold_inputs import digest, require


def ground():
    samples = (ctypes.c_float * 30)()
    return samples, 6, 5, 4., 4.


def control(binding, pivot, yaw, pitch, fps):
    return binding.parameters(dict(first=list(pivot), yaw=yaw, pitch=pitch, length=4.5,
                                   minimum=.1, maximum=12., focus=0., seconds=1 / fps))


def sample(binding, native, seed, writer):
    boxes, pivot, yaw, pitch, fps, rate, _ = authored(seed)
    scene = native.kpu_camera_create(binding.geometry(triangles(boxes), ground()))
    require(scene, "OBB scene creation")
    pose = binding.Pose()
    frame = binding.Frame()
    order = control(binding, pivot, yaw, pitch, fps)
    step = native.kpu_camera_step_ground_domain
    try:
        for _ in range(12):
            order.yaw += rate * order.seconds
            status = step(scene, order, pose, frame)
            writer.write(RECORD.pack(status, *pose.eye, frame.flags, frame.casts))
    finally:
        native.kpu_camera_release(scene)


def read_pose(binding, native, step, mesh, order):
    scene = native.kpu_camera_create(binding.geometry(mesh, ground()))
    require(scene, "camera control scene")
    frame = binding.Frame()
    pose = binding.Pose()
    try:
        status = step(scene, order, pose, frame)
        return dict(status=status, eye=list(pose.eye), casts=frame.casts), list(frame.whiskers)
    finally:
        native.kpu_camera_release(scene)


def controls(binding, native):
    bounded = native.kpu_camera_step_ground_domain
    angle = .35
    axis = (-sin(angle), 0., cos(angle))
    pivot = (10., 2.4, 8.)
    center = tuple(at - 3.1 * delta for at, delta in zip(pivot, axis, strict=True))
    block = Block(center, (6., 4., .1), angle)
    wall, lengths = read_pose(binding, native, bounded, triangles((block,)),
                              control(binding, pivot, 0., 0., 60))
    require(wall["status"] == 1, "wall control rejected")
    edge = control(binding, (.6, 1.6, 8.), pi / 2, -.25, 60)
    legacy, _ = read_pose(binding, native, native.kpu_camera_step, {}, edge)
    result, _ = read_pose(binding, native, bounded, {}, edge)
    return dict(casts=wall["casts"], whiskers=lengths, legacy=legacy, bounded=result)


def collect(binding, native, seed, output):
    output.mkdir()
    raw = output / "frames.gz"
    begin = time.monotonic_ns()
    with gzip.open(raw, "xb", compresslevel=4) as writer:
        for index in range(seed, seed + 10000):
            sample(binding, native, index, writer)
    return dict(pid=os.getpid(), start_ns=begin, end_ns=time.monotonic_ns(), first=seed,
                scenes=10000, frames=12, frames_sha256=digest(raw))


def main():
    client, library, expected, nonce, first, output = sys.argv[1:]
    seed = int(first)
    lib = Path(library).resolve(strict=True)
    require(re.fullmatch("[0-9a-f]{64}", nonce) and seed in (1, 10001, 20001), "unknown capture challenge")
    require(digest(lib) == expected, "wrong cold camera library")
    directory = (Path(client) / "tools").resolve(strict=True)
    sys.path.insert(0, str(directory))
    import zenith_physics_camera as binding

    require(Path(binding.__file__).resolve() == directory / "zenith_physics_camera.py", "wrong camera binding")
    native = ctypes.CDLL(str(lib))
    binding.configure(native)
    bounded = native.kpu_camera_step_ground_domain
    bounded.argtypes = native.kpu_camera_step.argtypes
    bounded.restype = native.kpu_camera_step.restype
    result = collect(binding, native, seed, Path(output))
    result.update(controls(binding, native), nonce=nonce, library=expected, capture=digest(Path(__file__)))
    print(json.dumps(result, allow_nan=False))


if __name__ == "__main__":
    main()

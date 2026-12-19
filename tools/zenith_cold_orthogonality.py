"""【模块职责】复算 GV-27 全部原始旋转矩阵的正交误差与行列式。
【上游入口与下游输出】复用 EO-02 同源证物与严格只读复算，报告每个进程。
【线程模型与不变量】不归一化四元数，不只看末帧，不运行证物程序。
【安全修改指南】仅认证 Linux 原生算子，不宣称 Java 或 Windows 已接线。
"""
import math

from zenith_cold_book import authentic
from zenith_cold_inputs import require
import zenith_cold_rotation as rotation

CODE = "GV-27"
EVIDENCE = rotation.EVIDENCE
RAW_EVIDENCE = rotation.RAW_EVIDENCE
LIMIT = 1.e-13


def errors(axes):
    a, b, c = axes
    cross = (b[1] * c[2] - b[2] * c[1], b[2] * c[0] - b[0] * c[2], b[0] * c[1] - b[1] * c[0])
    determinant = abs(rotation.dot(a, cross) - 1.)
    orthogonal = math.sqrt(math.fsum((rotation.dot(x, y) - (i == j)) ** 2
                                    for i, x in enumerate(axes) for j, y in enumerate(axes)))
    require(orthogonal < LIMIT and determinant < LIMIT, "invalid SO(3) frame")
    return orthogonal, determinant


def trajectory(path, count):
    maximum = [0., 0.]
    prefix = []
    with path.open("rb") as stream:
        require(len(stream.read(rotation.HEADER.size)) == rotation.HEADER.size, "truncated rotation header")
        for step in range(1, count + 1):
            sample = rotation.finite_row(stream, rotation.ROW)
            orthogonal, determinant = errors(rotation.matrix(sample))
            maximum[0] = max(maximum[0], orthogonal)
            maximum[1] = max(maximum[1], determinant)
            if step == 50000:
                prefix = maximum.copy()
    return {"samples": count, "first_50000": prefix, "complete": maximum}


def evaluate(context):
    specification = authentic(context.read(rotation.INDEX))
    require(CODE in specification and rotation.STEPS >= 50000, "incomplete GV-27 domain")
    # The EO-02 reader already checks cold build, immutable probe, challenge, PID and raw size.
    origin = rotation.evaluate(context)
    readings = [trajectory(context.bound(name), rotation.STEPS) for name in rotation.RUNS]
    return {"cold_receipt": origin["cold_receipt"], "threshold": LIMIT, "trajectories": readings}

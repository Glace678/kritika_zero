#!/usr/bin/env python3
"""Adversarial 3-D orientation sign parity against Python's exact rational oracle."""

# 【模块职责】独立核对 Java/MinGW 的三维有向体积符号。
# 【上游入口与下游输出】用固定种子生成 10,000 个真实二进制浮点四面体，输出逐项差异。
# 【线程模型与不变量】每个坐标轴仅乘一个正的二次幂，Python 整数求符号，不用任何容差。
# 【安全修改指南】保持原样本数、种子、顺序、符号和两份独立程序；不把它当游戏帧耗时。

import argparse
from collections import Counter
from io import StringIO
import json
import math
from pathlib import Path
import random
import subprocess

SEED = 181_241


def point_sum(left, right):
    return tuple(first + second for first, second in zip(left, right, strict=True))


def multiply(vector, scalar):
    return tuple(value * scalar for value in vector)


def make_points(source, index):
    scale = 2.0 ** (-25 + index % 46)
    anchor = tuple(source.randint(-40_000, 40_000) * scale for _ in range(3))
    first_edge = tuple(source.randint(-10_000, 10_000) * scale for _ in range(3))
    second_edge = tuple(source.randint(-10_000, 10_000) * scale for _ in range(3))
    if index % 7 == 0:
        second_edge = multiply(first_edge, 0.5)
    first_coeff, second_coeff = source.randint(-8, 8) / 4, source.randint(-8, 8) / 4
    planar = point_sum(multiply(first_edge, first_coeff), multiply(second_edge, second_coeff))
    second = point_sum(anchor, first_edge)
    third = point_sum(anchor, second_edge)
    probe = list(point_sum(anchor, planar))
    if index % 3 != 0:
        axis = source.randrange(3)
        direction = math.inf
        if index % 3 == 2:
            direction = -math.inf
        if probe[axis] != 0:
            probe[axis] = math.nextafter(probe[axis], direction)
        else:
            probe[axis] = math.copysign(scale * 2.0 ** -48, direction)
    return (anchor, second, third, tuple(probe))


def exact_sign(points):
    """Positive power-of-two units per axis leave the signed volume unchanged."""
    edges = []
    for coordinates in zip(*points, strict=True):
        ratios = [coordinate.as_integer_ratio() for coordinate in coordinates]
        denominator = max(divisor for _, divisor in ratios)
        anchor, b, c, d = [value * (denominator // divisor) for value, divisor in ratios]
        edges.append((b - anchor, c - anchor, d - anchor))
    (ax, bx, cx), (ay, by, cy), (az, bz, cz) = edges
    determinant = (ay * bz - az * by) * cx + (az * bx - ax * bz) * cy + (ax * by - ay * bx) * cz
    return (determinant > 0) - (determinant < 0)


def encode_case(points):
    coordinates = []
    for point in points:
        coordinates.extend(repr(value) for value in point)
    return " ".join(coordinates)


def run(command, fixture):
    result = subprocess.run(command, input=fixture, capture_output=True, text=True, check=True, timeout=120)
    return [int(value) for value in result.stdout.splitlines()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--classes", required=True)
    parser.add_argument("--native", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    source = random.Random(SEED)
    expected = []
    with StringIO() as lines:
        for index in range(10_000):
            points = make_points(source, index)
            expected.append(exact_sign(points))
            lines.write(encode_case(points) + "\n")
        payload = lines.getvalue()
    java_command = [args.java, "-Xmx384m", "-XX:+PerfDisableSharedMem", "-cp", args.classes,
                    "org.jfzr.physics.geometry.Phase10GeometryPredicates"]
    mismatches = {}
    for language, command in (("java", java_command), ("cpp", [args.native, "--orient"])):
        results = run(command, payload)
        mismatches[language] = [
            index for index, (oracle, actual) in enumerate(zip(expected, results, strict=True)) if oracle != actual
        ]
    report = {"seed": SEED, "cases": len(expected),
              "oracle_signs": dict(Counter(expected)), "mismatches": mismatches}
    args.output.write_text(json.dumps(report, indent=2) + "\n")
    failures = sum(len(indices) for indices in mismatches.values())
    print(f"{len(expected)} rational orientation cases; {failures} sign mismatches")
    return int(bool(failures))


if __name__ == "__main__":
    raise SystemExit(main())

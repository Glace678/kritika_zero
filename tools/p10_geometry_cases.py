#!/usr/bin/env python3
"""Run both compiled kernels on the same independently generated analytic cases."""

import argparse
from collections import Counter
from dataclasses import dataclass
from decimal import Decimal, localcontext
import json
import math
from pathlib import Path
import random
import subprocess
import tempfile

SEED = 0xAE0011
CLEARANCE = Decimal("1e-11")
CASE_NAMES = (
    "nanometre box gaps",
    "box-hull penetration",
    "coplanar hull-segment with duplicate vertices",
    "parallel capsules",
    "1000 m/s box-hull grazing sweeps",
    "rotating box-slab sweeps",
    "rotated box-capsule overlap",
    "sphere grazing/near-miss sweeps",
    "rotating capsule-slab sweeps",
    "rotated octahedron-capsule separation",
)


@dataclass(frozen=True)
class Case:
    scenario: int
    parameter: float
    variation: float
    extent: float
    distance: float
    time: float
    depth: float = 0.0
    clear: bool = False

    def input_line(self):
        return f"{self.scenario} {self.parameter!r} {self.variation!r} {self.extent!r}\n"


def series_trig(angle):
    """Both Taylor series converge rapidly here because all angles are in [0, 1.1]."""
    sine, cosine = angle, Decimal(1)
    odd_term, even_term = angle, Decimal(1)
    negative_square = -(angle * angle)
    for index in range(1, 20):
        even_term *= negative_square / ((2 * index - 1) * (2 * index))
        odd_term *= negative_square / ((2 * index) * (2 * index + 1))
        sine += odd_term
        cosine += even_term
    return sine, cosine


def rotor_time(wall, angular_speed, extent, rounded):
    """Independent high-precision root of max world x support minus wall x."""
    with localcontext() as context:
        context.prec = 34
        speed = Decimal.from_float(angular_speed)
        length = Decimal.from_float(extent)
        wall_min = Decimal.from_float(wall + 0.5) - Decimal("0.5")
        velocity = Decimal(0)
        if extent > 1.2:
            velocity = Decimal(1000)
        low, high = Decimal(0), Decimal(1)
        for _ in range(42):
            middle = (low + high) / 2
            sine, cosine = series_trig(speed * middle)
            if rounded:
                tip = length * sine + Decimal.from_float(0.2)
            else:
                tip = length * sine + Decimal("0.25") * cosine
            if wall_min - tip - velocity * middle > CLEARANCE:
                low = middle
            else:
                high = middle
        return float((low + high) / 2)


def rotor_case(scenario, source):
    rounded = scenario == 8
    angular_speed = source.uniform(0.55, 1.05)
    extent = source.uniform(0.8, 1.6)
    target_angle = source.uniform(0.15, 0.8) * angular_speed
    wall = extent * math.sin(target_angle)
    if rounded:
        wall += 0.2
        start_support = 0.2
    else:
        wall += 0.25 * math.cos(target_angle)
        start_support = 0.25
    if extent > 1.2:
        wall += 1000 * target_angle / angular_speed
    time = rotor_time(wall, angular_speed, extent, rounded)
    return Case(scenario, wall, angular_speed, extent, wall - start_support, time)


def sphere_case(source):
    start = source.uniform(2, 180)
    offset = source.choice((1.0, source.uniform(0.95, 0.9999), source.uniform(1.000001, 1.05)))
    with localcontext() as context:
        context.prec = 34
        x = Decimal.from_float(start)
        y = Decimal.from_float(offset)
        distance = float((x * x + y * y).sqrt() - 1)
        discriminant = (1 + CLEARANCE) ** 2 - y * y
        if discriminant >= 0:
            time = float((x - discriminant.sqrt()) / 1000)
            return Case(7, start, offset, 0, distance, time)
    return Case(7, start, offset, 0, distance, 1, clear=True)


def generate_case(index, source):
    scenario = index % len(CASE_NAMES)
    offset = source.uniform(-0.5, 0.5)
    if scenario == 0:
        gap = source.uniform(1e-9, 3e-9)
        return Case(0, gap, offset, 0, gap, 1, clear=True)
    if scenario == 1:
        depth = source.uniform(0.01, 0.3)
        return Case(1, depth, offset, 0, 0, 0, depth=depth)
    if scenario == 2:
        gap = source.choice((0, source.uniform(1e-9, 3e-8), source.uniform(0.01, 0.25)))
        if gap == 0:
            return Case(2, gap, offset, 0, 0, 0)
        return Case(2, gap, offset, 0, gap, 1, clear=True)
    if scenario == 3:
        gap = source.uniform(-0.2, 0.3)
        if gap < 0:
            return Case(3, gap, offset, 0, 0, 0, depth=-gap)
        return Case(3, gap, offset, 0, gap, 1, clear=True)
    if scenario == 4:
        start = source.uniform(2, 240)
        grazing_y = source.choice((offset, 1.8, -1.8))
        distance = start - 1.5
        return Case(4, start, grazing_y, 0, distance, (distance - float(CLEARANCE)) / 1000)
    if scenario in (5, 8):
        return rotor_case(scenario, source)
    if scenario == 6:
        depth = source.uniform(0.01, 0.3)
        return Case(6, depth, offset * 2, 0, 0, 0, depth=depth)
    if scenario == 7:
        return sphere_case(source)
    gap = source.uniform(0.025, 1.5)
    return Case(9, gap, offset * 3, 0, gap, 1, clear=True)


@dataclass
class Measurement:
    state: int
    distance: float
    lower_bound: float
    hit_state: int
    time: float
    iterations: int
    witness: float
    epa_state: int
    depth: float
    upper_depth: float
    normal_length: float
    euler: int
    nx: float
    ny: float
    nz: float

    @classmethod
    def from_line(cls, line):
        casts = (int, float, float, int, float, int, float, int, float, float, float, int,
                 float, float, float)
        return cls(*(cast(value) for cast, value in zip(casts, line.split(), strict=True)))


def verify_language(case, result):
    numbers = (result.distance, result.lower_bound, result.time, result.depth,
               result.upper_depth, result.normal_length, result.nx, result.ny, result.nz)
    if not all(math.isfinite(number) for number in numbers):
        yield "nonfinite"
    if abs(result.distance - case.distance) >= 1e-11:
        yield "distance oracle"
    if result.state == 2:
        yield "GJK unresolved"
    if result.distance + 1e-11 < result.lower_bound or result.lower_bound > case.distance + 1e-11:
        yield "bounds"
    if (result.hit_state == 1) != case.clear:
        yield "miss or conservative false positive"
    if abs(result.time - case.time) >= 1e-9 or result.time > case.time + 1e-11:
        yield "time oracle"
    if result.iterations > 160:
        yield "CCD iteration cap"
    if case.clear:
        if result.witness != -1:
            yield "false contact witness"
    elif not result.time <= result.witness <= result.time + 7.00001e-10:
        yield "missing/invalid contact bracket"
    elif result.witness < case.time - 1e-11:
        yield "false early contact witness"
    if case.depth > 0:
        if result.epa_state != 0 or result.euler != 2:
            yield "EPA convergence/topology"
        if not result.depth - 1e-7 <= case.depth <= result.upper_depth + 1e-7:
            yield "EPA depth"
        if abs(1 - result.normal_length) > 1e-12:
            yield "EPA normal length"
        alignment = result.nx
        if case.scenario == 6:
            alignment = result.nz
        if alignment <= 1 - 1e-6:
            yield "EPA normal direction"


def same_bits(left, right):
    return left.hex() == right.hex()


def measure(cases, java_output, cpp_output):
    failures = Counter()
    states = Counter()
    maxima = Counter()
    bit_matches = Counter()
    samples = []
    for case, java_line, cpp_line in zip(cases, java_output, cpp_output, strict=True):
        java = Measurement.from_line(java_line)
        native = Measurement.from_line(cpp_line)
        label = CASE_NAMES[case.scenario]
        for language, measurement in (("java", java), ("cpp", native)):
            states[f"{language}.CCD.{measurement.hit_state}"] += 1
            states[f"{language}.GJK.{measurement.state}"] += 1
            if measurement.witness >= 0:
                states[f"{language}.CCD.witness"] += 1
            maxima[f"{language}.time error s"] = max(
                maxima[f"{language}.time error s"], abs(measurement.time - case.time))
            maxima[f"{language}.positive time error s"] = max(
                maxima[f"{language}.positive time error s"], max(0, measurement.time - case.time))
            if case.scenario == 7 and case.variation == 1:
                physical_time = case.parameter / 1000
                maxima[f"{language}.true tangent early stopping s"] = max(
                    maxima[f"{language}.true tangent early stopping s"], physical_time - measurement.time)
            maxima[f"{language}.distance error m"] = max(
                maxima[f"{language}.distance error m"], abs(measurement.distance - case.distance))
            if case.depth > 0:
                states[f"{language}.EPA.{measurement.epa_state}"] += 1
                maxima[f"{language}.EPA depth error m"] = max(
                    maxima[f"{language}.EPA depth error m"], abs(measurement.depth - case.depth))
            add_failures(failures, samples, label, language, case, measurement)
        compare_pair(maxima, bit_matches, failures, java, native, label)
    return {
        "counts": dict(Counter(CASE_NAMES[case.scenario] for case in cases)),
        "rotating_with_1000_m_per_s": sum(case.scenario in (5, 8) and case.extent > 1.2 for case in cases),
        "maxima": dict(maxima),
        "bit_matches": dict(bit_matches),
        "states": dict(states),
        "failures": dict(failures),
        "first_failed_samples": samples,
    }


def add_failures(failures, samples, label, language, case, result):
    for reason in verify_language(case, result):
        failures[f"{language} / {label} / {reason}"] += 1
        if len(samples) < 12:
            samples.append({"language": language, "reason": reason, "case": vars(case), "result": vars(result)})


def compare_pair(maxima, bit_matches, failures, java, native, label):
    for field, tolerance in (("distance", 1e-11), ("time", 1e-9), ("depth", 1e-7), ("witness", 1e-9)):
        left = getattr(java, field)
        right = getattr(native, field)
        difference = abs(left - right)
        maxima[f"Java-C++ {field}"] = max(maxima[f"Java-C++ {field}"], difference)
        if same_bits(left, right):
            bit_matches[field] += 1
        if difference >= tolerance:
            failures[f"Java-C++ / {label} / {field}"] += 1


def run(cases, java, classes, native):
    with tempfile.TemporaryFile(mode="w+t") as fixture:
        fixture.writelines(case.input_line() for case in cases)
        fixture.seek(0)
        java_cmd = [java, "-Xmx384m", "-XX:+PerfDisableSharedMem", "-cp", classes, "Phase10GeometryCases"]
        java_run = subprocess.run(java_cmd, stdin=fixture, capture_output=True, text=True, check=True, timeout=900)
        fixture.seek(0)
        native_run = subprocess.run(
            [native], stdin=fixture, capture_output=True, text=True, check=True, timeout=900)
    return measure(cases, java_run.stdout.splitlines(), native_run.stdout.splitlines())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--classes", required=True)
    parser.add_argument("--native", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--count", type=int, default=50_000)
    args = parser.parse_args()
    if args.count < 1:
        parser.error("count must be positive")
    source = random.Random(SEED)
    cases = [generate_case(index, source) for index in range(args.count)]
    result = run(cases, args.java, args.classes, args.native)
    result.update(seed=SEED, total_cases=len(cases))
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    print(f"{len(cases)} cases; {sum(result['failures'].values())} failed assertions")
    return int(bool(result["failures"]))


if __name__ == "__main__":
    raise SystemExit(main())

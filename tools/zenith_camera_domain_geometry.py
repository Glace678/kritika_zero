"""【模块职责】确定性生成镜头验收场景，并独立复算有限地面和连续球扫。
【上游入口与下游输出】固定种子及压缩原始帧输入，输出逐帧连续几何与范围统计。
【线程模型与不变量】只读纯 Python 数学；不调用原生镜头或读取回执自报结论。
【安全修改指南】旋转 OBB 采用正交逆变换与分段最小二次距离，须保留两段扫掠。
"""
from dataclasses import dataclass
import gzip
from math import cos, isfinite, pi, sin
import random
from struct import Struct

from zenith_cold_inputs import require


RADIUS = .28
RECORD = Struct("<i3dHH")



@dataclass(frozen=True)
class Block:
    center: tuple
    half: tuple
    angle: float

    def world(self, local):
        x, y, z = local
        a, b, c = self.center
        u, v = (cos(self.angle), sin(self.angle))
        return (a + x * u - z * v, b + y, c + x * v + z * u)

    def local(self, point):
        a, b, c = self.center
        x, y, z = (point[0] - a, point[1] - b, point[2] - c)
        u, v = (cos(self.angle), sin(self.angle))
        return (x * u + z * v, y, -x * v + z * u)


def authored(seed):
    randomizer = random.Random(seed)
    px = randomizer.uniform(3.1, 16.9)
    pz = randomizer.uniform(3.1, 12.9)
    edge = seed % 5
    if edge == 0:
        px = randomizer.uniform(0.42, 1.08)
    if edge == 1:
        px = 20 - randomizer.uniform(0.42, 1.08)
    if edge == 2:
        pz = randomizer.uniform(0.42, 1.08)
    if edge == 3:
        pz = 16 - randomizer.uniform(0.42, 1.08)
    side = randomizer.uniform(0.47, 2.9)
    back = randomizer.uniform(0.49, 2.4)
    colx = randomizer.uniform(0.39, 1.45)
    colz = -randomizer.uniform(0.55, 2.95)
    angle = randomizer.uniform(0.14, 1.44)
    cross = Block((px - side - .04, 2., pz), (.04, 3., 6.), 0.)
    backstop = Block((px, 2., pz - back - .05), (6., 3., .05), 0.)
    half_sizes = (randomizer.uniform(.015, .1), 3., randomizer.uniform(.021, .19))
    column = Block((px + colx, 2., pz + colz), half_sizes, angle)
    bounds = (cross, backstop, column)
    fps = randomizer.choice((30, 60, 120, 144, 240))
    rate = randomizer.uniform(2, 6.5)
    if seed % 2 == 0:
        rate = -rate
    heading = randomizer.uniform(-pi, pi)
    if edge < 4 and seed % 3:
        heading = (pi / 2, -pi / 2, 0.0, pi)[edge] + randomizer.uniform(-0.31, 0.31)
    pitch = randomizer.uniform(-0.37, 0.22)
    height = randomizer.uniform(1.35, 2.25)
    return (bounds, (px, height, pz), heading, pitch, fps, rate, edge)


def triangles(blocks):
    xyz, faces = ([], [])
    for obb in blocks:
        start = len(xyz)
        for corner in range(8):
            raw = tuple(((1 if corner & 1 << axis else -1) * length for axis, length in enumerate(obb.half)))
            xyz.append(list(obb.world(raw)))
        for bit in (1, 2, 4):
            west, east = [value for value in (1, 2, 4) if value != bit]
            for base in (start, start + bit):
                faces.append((base, base + west, base + east))
                faces.append((base + west, base + east, base + west + east))
    return dict(positions=xyz, triangles=faces)


def array(bytes_view, count):
    for offset in range(0, count * RECORD.size, RECORD.size):
        yield RECORD.unpack_from(bytes_view, offset)


def squared(source, target, box):
    first = box.local(source)
    last = box.local(target)
    delta = tuple((b - a for a, b in zip(first, last)))
    cuts = [0.0, 1.0]
    for origin, slope, extent in zip(first, delta, box.half):
        if abs(slope) > 1e-17:
            for face in (-extent, extent):
                crossing = (face - origin) / slope
                if 0 < crossing < 1:
                    cuts.append(crossing)
    cuts.sort()
    best = float('inf')
    for left, right in zip(cuts[:-1], cuts[1:]):
        half = (left + right) * 0.5
        gradient = []
        for origin, slope, extent in zip(first, delta, box.half):
            at = origin + slope * half
            if at < -extent:
                gradient.append((origin + extent, slope))
            if at > extent:
                gradient.append((origin - extent, slope))
        bend = sum((slope * slope for _, slope in gradient))
        maximum = left
        if bend > 0:
            extremum = -sum((offset * slope for offset, slope in gradient)) / bend
            maximum = max(left, min(right, extremum))
        best = min(best, sum(((offset + slope * maximum) ** 2 for offset, slope in gradient)))
    return best


def ground_margin(point):
    x, y, z = point
    return min(x, z, 20.0 - x, 16.0 - z, y) - RADIUS


def analyze(path, first, total, frames):
    counts = dict(accepted=0, rejected=0, void=0, collision=0, clips=0, probes_missing=0,
                  domain_min=1000., radial_min=1000., sweep_min=1000., obstructed=0, near_edge_scenes=0)
    with gzip.open(path, 'rb') as contents:
        for seed in range(first, first + total):
            bounds, pivot, _, _, _, _, edge = authored(seed)
            counts['near_edge_scenes'] += edge < 4
            block = contents.read(RECORD.size * frames)
            require(len(block) == RECORD.size * frames, 'missing attempted frames')
            observe(counts, list(array(block, frames)), bounds, pivot)
        require(contents.read(1) == b'', 'unexpected extra frame')
    return counts


def observe(counts, rows, bounds, pivot):
    old = None
    for status, x, y, z, flags, casts in rows:
        if status != 1:
            counts['rejected'] += 1
            continue
        eye = (x, y, z)
        require(all((isfinite(k) for k in eye)), 'nonfinite pose')
        counts['accepted'] += 1
        counts['clips'] += bool(flags & 4)
        counts['obstructed'] += bool(flags & 1)
        counts['probes_missing'] += casts < 18
        radial = min((squared(pivot, eye, block) for block in bounds)) ** 0.5
        sweep = radial
        margin = min(ground_margin(pivot), ground_margin(eye))
        if old is not None:
            sweep = min((squared(old, eye, block) for block in bounds)) ** 0.5
            margin = min(margin, ground_margin(old))
        counts['domain_min'] = min(counts['domain_min'], margin)
        counts['radial_min'] = min(counts['radial_min'], radial)
        counts['sweep_min'] = min(counts['sweep_min'], sweep)
        counts['collision'] += min(radial, sweep) < RADIUS
        counts['void'] += margin < 0.
        old = eye

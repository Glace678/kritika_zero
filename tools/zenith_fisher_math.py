"""【模块职责】独立复算首方陪练的 Fisher、阻尼残差和最小熵。
【上游入口与下游输出】只读数值和普通陪练原始行，输出失败或可复算摘要。
【线程模型与不变量】Decimal 高精度消元替代 Java Cholesky；不执行证物内容。
【安全修改指南】本证物限于虚拟陪练，不覆盖 Boss 实服安全区、压制率或网络触发。
"""
import json
import re

from decimal import Decimal as D
TARGET = D("0.9")
DAMPER = D(".05")
RATIO = D(".45")
ZERO = D(0)
ONE = D(1)
THREE = D(3)
TOL = D("2e-14")
UPDATE = re.compile(
    r"UPDATE (\d+) (\[[^\[\]]+\]) (\[\[.+?\]\]) (\[[^\[\]]+\]) (\[[^\[\]]+\]) "
    r"([^ ]+) (\[[^\[\]]+\]) ([^ ]+)"
)


def entropy(values):
    return -sum((x * x.ln() for x in values if x > ZERO), ZERO)


def plus_identity(matrix):
    output = []
    for i, row in enumerate(matrix):
        output.append([value + int(i == j) * DAMPER for j, value in enumerate(row)])
    return output


def solve(matrix, gradients):
    # Three-variable Gauss–Jordan solve, independent of the implementation's triangular solver.
    system = [list(row) + [item] for row, item in zip(matrix, gradients, strict=True)]
    for pivot in range(3):
        swap = max(range(pivot, 3), key=lambda row: abs(system[row][pivot]))
        system[pivot], system[swap] = system[swap], system[pivot]
        diag = system[pivot][pivot]
        system[pivot] = [value / diag for value in system[pivot]]
        for axis in range(3):
            if axis != pivot:
                factor = system[axis][pivot]
                system[axis] = [value - factor * probe for value, probe in
                                zip(system[axis], system[pivot], strict=True)]
    return [row[-1] for row in system]


def math_step(p, chosen):
    # E[∇log π] = 0; the canonical categorical covariance equals diag(p) - ppᵀ.
    f = []
    for i, x in enumerate(p):
        f.append([int(i == j) * x - x * y for j, y in enumerate(p)])
    g = [(int(i == chosen) - x) * p[chosen] for i, x in enumerate(p)]
    delta = solve(plus_identity(f), g)
    exp = [x * (RATIO * change).exp() for x, change in zip(p, delta, strict=True)]
    candidate = [x / sum(exp) for x in exp]
    return f, g, delta, candidate


def values(raw):
    return json.loads(raw, parse_float=D, parse_int=D)


def difference(left, right):
    return max(abs(a - b) for a, b in zip(left, right, strict=True))


def step(chosen, records):
    prior, fisher, g, delta = [values(row) for row in records[:4]]
    mix, final, h = D(records[4]), values(records[5]), D(records[6])
    assert all(x >= ZERO for x in prior + final) and abs(sum(prior) - ONE) <= TOL
    assert abs(sum(final) - ONE) <= TOL and h >= TARGET and ZERO <= mix <= ONE
    expected_f, expected_g, expected_delta, candidate = math_step(prior, chosen)
    largest = max(difference(a, b) for a, b in zip(expected_f, fisher, strict=True))
    assert largest < TOL and difference(expected_g, g) < TOL and difference(expected_delta, delta) < TOL
    mixed = [(ONE - mix) * x + mix / THREE for x in candidate]
    independent_entropy = entropy(final)
    assert difference(final, mixed) < TOL and abs(independent_entropy - h) < TOL
    assert independent_entropy >= TARGET
    if mix > ZERO:
        assert entropy(candidate) < TARGET + TOL and abs(h - TARGET) < TOL
        prior_mix = max(ZERO, mix - D("1e-10"))
        assert entropy([(ONE - prior_mix) * x + prior_mix / THREE for x in candidate]) < TARGET
    else:
        assert entropy(candidate) >= TARGET - TOL
    products = [sum(x * y for x, y in zip(row, delta, strict=True)) for row in plus_identity(expected_f)]
    residual = difference(products, expected_g)
    assert residual < TOL
    return final, independent_entropy, residual, mix > ZERO, difference(g, delta)


class ReferenceRng:
    """Independently verify the first-party fixture's public SplittableRandom stream."""

    MASK = (1 << 64) - 1

    def __init__(self, seed):
        self.state = seed

    def next(self):
        self.state = (self.state + 0x9E3779B97F4A7C15) & self.MASK
        return self.state

    def uniform(self):
        word = self.next()
        word = ((word ^ (word >> 30)) * 0xBF58476D1CE4E5B9) & self.MASK
        word = ((word ^ (word >> 27)) * 0x94D049BB133111EB) & self.MASK
        return ((word ^ (word >> 31)) >> 11) / (1 << 53)

    def direction(self):
        while True:
            word = self.next()
            word = ((word ^ (word >> 33)) * 0x62A9D9ED799705F5) & self.MASK
            word = ((word ^ (word >> 28)) * 0xCB24D0A5C88C35B3) & self.MASK
            sample = word >> 33
            choice = sample % 3
            if sample + 2 - choice < (1 << 31):
                return choice


def fixture(seed):
    rng = ReferenceRng(seed)
    edge = (
        ("single-active", [1., 0., 0.]), ("rare", [1., 5e-324, 1e-250]),
        ("two-support", [0., .5, .5]), ("strong-bias", [.999, .0009, .0001]),
    )
    for action in range(3):
        for tag, prior in edge:
            yield tag, action, prior
    for _ in range(256):
        cubes = [rng.uniform() ** 9 for _ in range(3)]
        yield "mixed", rng.direction(), [x / sum(cubes) for x in cubes]


def observation(row, expected):
    tag, action, *payload = row.split("\t")
    expected_tag, expected_action, expected_prior = expected
    assert tag == expected_tag and int(action) == expected_action
    prior = [float(word) for word in values(payload[0])]
    assert difference(prior, expected_prior) < 2e-15
    return step(int(action), payload)


def numeric(path, seed):
    header, *rows = path.read_text().splitlines()
    tag, pid = header.split("\t")
    assert tag == "PID" and int(pid) > 0
    rejected = {row.split("\t")[1] for row in rows if row.startswith("REJECT\t")}
    assert rejected == {"nan", "infinite", "negative", "incorrect-mass",
                        "only-one-defined-action", "missing", "unknown-direction"}
    assert len(rows) == 275
    result = [observation(row, expected) for row, expected in zip(rows[7:], fixture(seed), strict=True)]
    return {"pid": int(pid), "samples": len(result), "controls": len(rejected),
            "max_residual": float(max(value[2] for value in result)),
            "projected": sum(value[3] for value in result),
            "max_difference_vs_euclidean": float(max(value[4] for value in result)),
            "min_entropy": str(min(value[1] for value in result))}


def room(path, inputs, seed):
    measures = []
    trace = []
    prior = [ONE / THREE] * 3
    lines = iter(path.read_text().splitlines())
    warnings = []
    directions = set()
    no_observe = 0
    casts_total = 0
    rng = ReferenceRng(seed)
    for index, cue in enumerate(inputs):
        marker, first, event, lane, weights = next(lines).split(" ", 4)
        assert marker == "WARN" and int(first) == index * 48 and int(event) - int(first) == 24
        token = int(lane)
        assert token in (-1, 0, 1) and difference(prior, values(weights)) < TOL
        draw = D(rng.uniform())
        expected = -1
        if draw >= prior[0]:
            expected = int(draw >= prior[0] + prior[1])
        assert token == expected
        trace.append((marker, first, event, lane))
        for ordinal, user_word in enumerate(cue, 1):
            tag, tick, user, request, actual, casts, ms, scores, evades, hp = next(lines).split(" ")
            assert tag == "FRAME" and int(tick) == index * 48 + ordinal and int(user) == user_word
            assert request == actual and int(casts) >= casts_total
            casts_total = int(casts)
            if ordinal == 24:
                assert int(ms) >= 400_000_000 and int(request) == 16 + {0: 0, 1: 4, -1: 8}[token]
                warnings.append(int(ms))
            else:
                assert int(request) == int(ms) == 0
            trace.append((tag, tick, user, request, actual, casts, scores, evades, hp))
        result = next(lines)
        if cue[0] == 0:
            assert result.startswith("NO_OBSERVATION ") and abs(D(result.split()[1]) - entropy(prior)) < TOL
            no_observe += 1
        else:
            matched = UPDATE.fullmatch(result)
            assert matched is not None
            chosen = int(matched[1])
            direction = {0: 1, 4: 2, 8: 0}[cue[0] & 12]
            assert chosen == direction and difference(prior, values(matched[2])) < TOL
            directions.add(direction)
            prior, h, residual, projected, distance = step(chosen, matched.groups()[1:])
            measures.append((h, residual, projected, distance))
        if cue[0] == 0:
            trace.append(("NO_OBSERVATION",))
        else:
            trace.append(("UPDATE", chosen))
    assert next(lines, None) is None and no_observe == 3 and casts_total > 0
    assert len(measures) == 9 and any(row[2] for row in measures) and len(directions) == 1
    direction = next(iter(directions))
    assert prior[direction] > D(".55")
    return {"updates": len(measures), "frames": len(inputs) * 48, "no_observation": no_observe,
            "warning_ns_min": min(warnings), "casts": casts_total, "observed_lane": direction - 1,
            "final_found_lane_weight": float(prior[direction]),
            "max_residual": float(max(x[1] for x in measures)),
            "entropy_min": float(min(x[0] for x in measures))}, trace

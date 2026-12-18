"""【模块职责】采集并只读复算原生 240Hz Bishop 与单调五次惯性化证物。
【上游入口与下游输出】指定本地冷编、双仓与认可条款；生成三进程数值数组及可移交复算摘要。
【线程模型与不变量】捕获与验证分离，逐条有界读取；验证不运行证物或加载其中的原生库。
【安全修改指南】只可捕获自己刚冷编的本地可信库，不能用此结果替代实机姿态链或渲染验证。
"""
from hashlib import sha256
import math
import os
from pathlib import Path
import struct
import subprocess
import sys
import time

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import window
from zenith_cold_inputs import digest, original, require


CODE = "EO-04"
ROOT = "clean/ribbon/"
INDEX = "clean/requirements.json"
TRACE = ROOT + "runs.json"
LIB = COLD + "compiled/" + NATIVE.output
RUNS = tuple(ROOT + f"run-{i}.bin" for i in range(3))
LOGS = tuple(ROOT + f"run-{i}.err" for i in range(3))
COLD_FILES = (BUILD, COLD + "logs/native.json", COLD + "logs/native.out", COLD + "logs/native.err", LIB)
EVIDENCE = (INDEX, TRACE, *RUNS, BUILD, COLD + "logs/native.json", LIB)
RAW_EVIDENCE = (INDEX, TRACE, *RUNS, *LOGS, *COLD_FILES)
SEEDS = 10000
HZ = 240
FRAMES = 120
LIMIT = 1.e-12
GRID = tuple(i / 16 for i in range(17))
HEADER = struct.Struct("<8s32s32sBII")
POSE = struct.Struct("<4d")
RIBBON = struct.Struct("<40d")


def fixture(challenge, slot, trial):
    block = sha256(challenge + bytes([slot]) + trial.to_bytes(4, "little")).digest()
    values = [number / 65535 for number in struct.unpack("<16H", block)]
    x = .002 + 3.138 * values[0]
    duration = .08 + .03 * values[1]
    speed = -14 * values[2] * x / duration
    points = [(0., 0., 0.), (.2, values[3], -.4 * values[4]),
              (.6, -.32 * values[5], .1 + values[6]), (1., .4 * values[7], .3 * values[8])]
    return (x, speed, duration), points, 1 + int(values[9] * (FRAMES - 2))


def duration(pose):
    x, v, requested = pose
    if -v * requested <= 8 * x:
        return requested
    return 8 * x / -v


def times(span, requested):
    center = .4 * span
    probes = [math.nextafter(center, 0.), center, math.nextafter(center, requested)]
    return sorted([u * span for u in GRID] + probes + [requested])


def native_sample(library, spec, when):
    import ctypes as ct
    out = (ct.c_double * 4)()
    require(library.kpu_blend(*spec, when, out), "native blend rejected valid fixture")
    return POSE.pack(*out)


def ribbon_points(library, points, edge):
    import ctypes as ct
    from zenith_physics_motion import trajectory
    rows = trajectory(library, [list(point) for point in points], [0., 0., 1.], HZ, FRAMES, .025)
    edge_values = []
    for row in rows[edge:edge + 2]:
        edge_values.extend(value for seq in (row.center, row.tangent, row.normal, row.left, row.right)
                           for value in seq)
        edge_values.extend((row.time, row.distance))
    require(len(rows) == FRAMES + 1 and ct.sizeof(rows) > 0, "missing native ribbon frames")
    return RIBBON.pack(*edge_values, *rows[0].center, *rows[-1].center)


def worker(client, native, slot, challenge):
    import ctypes as ct
    sys.path.insert(0, str(client / "tools"))
    from zenith_physics import bind
    library = bind(native).library
    library.kpu_blend.argtypes = [ct.c_double] * 4 + [ct.POINTER(ct.c_double)]
    library.kpu_blend.restype = ct.c_int
    output = sys.stdout.buffer
    output.write(HEADER.pack(b"ZEO04N01", challenge, bytes.fromhex(digest(native)), slot, os.getpid(), SEEDS))
    for trial in range(SEEDS):
        spec, points, edge = fixture(challenge, slot, trial)
        for when in times(duration(spec), spec[2]):
            output.write(native_sample(library, spec, when))
        output.write(ribbon_points(library, points, edge))


def coefficients(x, v, span, acceleration):
    # Solve the three endpoint equations in the power basis independently of the native factored form.
    speed = span * v
    quadratic = .5 * acceleration * span * span
    return (x, speed, quadratic, -10 * x - 6 * speed - 3 * quadratic,
            15 * x + 8 * speed + 3 * quadratic, -6 * x - 3 * speed - quadratic)


def poly(values, t):
    y = 0.
    for value in reversed(values):
        y = y * t + value
    return y


def compare_pose(row, previous, expected, coeff, when, result):
    x, dx, ddx, measured_duration = row
    require(all(math.isfinite(value) for value in row), "nonfinite pose")
    require(measured_duration == expected and 0 <= x <= previous and dx <= 0., "not monotone")
    u = when / expected
    if u >= 1.:
        residual = max(abs(x), abs(dx), abs(ddx))
        result["terminal"] = max(result["terminal"], residual)
        require(residual < LIMIT, "native endpoint derivative residual")
    else:
        residual = abs(x - poly(coeff, u))
        result["power_basis"] = max(result["power_basis"], residual)
        require(residual < LIMIT, "inconsistent quintic")
        d = tuple(i * c for i, c in enumerate(coeff) if i)
        dd = tuple(i * c for i, c in enumerate(d) if i)
        require(abs(dx * expected - poly(d, u)) < LIMIT, "inconsistent first derivative")
        require(abs(ddx * expected * expected - poly(dd, u)) < LIMIT, "inconsistent second derivative")
    return x


def pose_rows(stream, spec, result):
    span = duration(spec)
    x, v, requested = spec
    if span < requested:
        result["fixed_window_impossible"] += 1
    previous = x
    for when in times(span, requested):
        row = POSE.unpack(stream.read(POSE.size))
        if when == 0.:
            require(row[0] == x and abs(row[1] - v) < LIMIT, "lost initial position or velocity")
            coeff = coefficients(x, v, span, row[2])
        previous = compare_pose(row, previous, span, coeff, when, result)


def dot(a, b):
    return math.fsum(left * right for left, right in zip(a, b, strict=True))


def cross(a, b):
    return (a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])


def vector_error(a, b):
    return max(abs(x - y) for x, y in zip(a, b, strict=True))


def frame(values, tick):
    center, tangent, normal = values[:3], values[3:6], values[6:9]
    left, right, instant, arc = values[9:12], values[12:15], values[15], values[16]
    require(instant == tick / HZ and arc >= 0., "wrong ribbon step")
    errors = [abs(dot(axis, axis) - 1.) for axis in (tangent, normal)]
    errors += [abs(dot(tangent, normal))]
    midpoint = tuple((a + b) * .5 for a, b in zip(left, right, strict=True))
    errors += [vector_error(midpoint, center)]
    across = tuple(b - a for a, b in zip(left, right, strict=True))
    width = math.sqrt(dot(across, across))
    require(width > 0., "zero ribbon width")
    errors += [vector_error(tuple(value / width for value in across), normal)]
    return tangent, normal, arc, max(errors)


def transport(tangent, normal, next_tangent):
    axis = cross(tangent, next_tangent)
    first = cross(axis, normal)
    second = cross(axis, first)
    denominator = 1. + dot(tangent, next_tangent)
    require(denominator > .001, "invalid witness tangent pair")
    return tuple(a + b + c / denominator for a, b, c in zip(normal, first, second, strict=True))


def ribbon_row(stream, points, edge, result):
    values = RIBBON.unpack(stream.read(RIBBON.size))
    require(all(math.isfinite(x) for x in values), "nonfinite ribbon")
    a, n, arc, first = frame(values[:17], edge)
    b, actual, end_arc, second = frame(values[17:34], edge + 1)
    require(arc < end_arc, "nonincreasing original arc")
    residual = vector_error(transport(a, n, b), actual)
    endpoints = max(vector_error(points[0], values[34:37]), vector_error(points[-1], values[37:40]))
    require(max(first, second, residual, endpoints) < LIMIT, "Bishop/edge residual")
    result["transport"] = max(result["transport"], residual)
    result["frame"] = max(result["frame"], first, second, endpoints)


def recompute(path, expected_header, challenge, slot):
    steps = len(GRID) + 4
    size = HEADER.size + SEEDS * (steps * POSE.size + RIBBON.size)
    require(path.stat().st_size == size, "truncated/extra numerical witness")
    result = dict(terminal=0., power_basis=0., fixed_window_impossible=0, transport=0., frame=0.)
    with path.open("rb") as stream:
        require(HEADER.unpack(stream.read(HEADER.size)) == expected_header, "wrong raw run header")
        for trial in range(SEEDS):
            spec, points, edge = fixture(challenge, slot, trial)
            pose_rows(stream, spec, result)
            ribbon_row(stream, points, edge, result)
        require(stream.read(1) == b"", "extra numeric rows")
    require(0 < result["fixed_window_impossible"] < SEEDS, "missing impossible-window controls")
    return result


def challenge_for(context, book):
    value = {"purpose": "zenith-ribbon-v1", "clause": CODE, "source": context.source,
             "cold_receipt": context.proof[BUILD], "contract": book[CODE]["sha256"]}
    return normalized(value)


def evaluate(context):
    book = authentic(context.read(INDEX))
    challenge = bytes.fromhex(challenge_for(context, book))
    library, prior = cold_product(context)
    row = context.read(TRACE)
    require(row["cold_receipt"] == context.proof[BUILD] and same(row["library"], library), "other cold build")
    require(row["challenge"] == challenge.hex() and len(row["runs"]) == 3, "wrong suite or challenge")
    source = Path(__file__).resolve()
    require(row["probe"] == original(source), "wrong ribbon witness source")
    seen = set()
    values = []
    for slot, record in enumerate(row["runs"]):
        path = context.bound(RUNS[slot])
        prior = window(record, path, prior, seen)
        log = context.bound(LOGS[slot])
        require(same(record["stderr"], original(log)) and log.stat().st_size == 0, "ribbon stderr")
        head = (b"ZEO04N01", challenge, bytes.fromhex(library["sha256"]), slot, record["pid"], SEEDS)
        values.append(recompute(path, head, challenge, slot))
    return {"cold_receipt": context.proof[BUILD], "runs": values, "fixtures_per_process": SEEDS,
            "trail_hz": HZ, "runtime": "Linux native numerical ABI; not in-game rendering"}


def capture_window(context, outer):
    runs = context.read(TRACE)["runs"]
    require(type(runs) is list and len(runs) == len(RUNS), "missing ribbon runs")
    require(outer["pid"] == runs[0]["pid"], "wrong ribbon leader")
    require(outer["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= outer["end_ns"],
            "ribbon capture outside observation")


def launch(directory, client, native, slot, challenge):
    script = Path(__file__).resolve()
    cmd = [sys.executable, "-B", "-I", str(script), "--worker", str(client), str(native),
           str(slot), challenge.hex()]
    prefix = directory.parent.parent
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(directory)}
    with (prefix / RUNS[slot]).open("xb") as out, (prefix / LOGS[slot]).open("xb") as err:
        start = time.monotonic_ns()
        with subprocess.Popen(cmd, cwd=directory, env=env, stdout=out, stderr=err) as job:
            try:
                job.wait(timeout=180)
            except subprocess.TimeoutExpired:
                job.kill()
                job.wait()
                raise
        end = time.monotonic_ns()
    require(job.returncode == 0, "native ribbon capture failed")
    return dict(pid=job.pid, start_ns=start, end_ns=end, exit=job.returncode,
                output=original(prefix / RUNS[slot]), stderr=original(prefix / LOGS[slot]))


def collect(context):
    library, finished = cold_product(context)
    require(time.monotonic_ns() >= finished, "different monotonic clock")
    challenge = challenge_for(context, authentic(context.read(INDEX)))
    native = context.bound(LIB)
    directory = context.base / ROOT
    directory.mkdir()
    client = context.roots["client"]
    nonce = bytes.fromhex(challenge)
    runs = [launch(directory, client, native, slot, nonce) for slot in range(3)]
    require(same(original(native), library), "cold library drift")
    return {"library": library, "cold_receipt": context.proof[BUILD], "challenge": challenge,
            "probe": original(Path(__file__).resolve()), "runs": runs}


if __name__ == "__main__" and len(sys.argv) == 6 and sys.argv[1] == "--worker":
    # -I ignores the script import path. Restore only the trusted verifier's sibling modules.
    worker(Path(sys.argv[2]), Path(sys.argv[3]), int(sys.argv[4]), bytes.fromhex(sys.argv[5]))

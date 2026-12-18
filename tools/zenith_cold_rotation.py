"""【模块职责】从冷编旋转 ABI 采集逐步状态，复算 EO-02 的动量、收敛阶和解析雅可比。
【上游入口与下游输出】共享原生采集器调用 collect；矩阵 evaluate 只读状态和可信源码。
【线程模型与不变量】三个新进程串行运行；验证不加载证物程序或执行其命令。
【安全修改指南】保持 80 位八阶参考与生产代码独立，不得用 sparse checkpoints 代替逐步守恒。
"""
import ctypes
import importlib.util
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


CODE = "EO-02"
ROOT = "clean/rotation/"
INDEX = "clean/requirements.json"
TRACE = ROOT + "runs.json"
LIB = COLD + "compiled/" + NATIVE.output
PROBE = ROOT + "jacobian_probe"
COMPILE = ROOT + "compile.log"
RUNS = tuple(ROOT + f"run-{i}.bin" for i in range(3))
LOGS = tuple(ROOT + f"run-{i}.err" for i in range(3))
COLD_FILES = (BUILD, COLD + "logs/native.json", COLD + "logs/native.out", COLD + "logs/native.err", LIB)
EVIDENCE = (INDEX, TRACE, PROBE, *RUNS, BUILD, COLD + "logs/native.json", LIB)
RAW_EVIDENCE = tuple(dict.fromkeys((*EVIDENCE, COMPILE, *LOGS, *COLD_FILES)))
HEADER = struct.Struct("<8s32s32sBI")
ROW = struct.Struct("<7d")
JAC = struct.Struct("<14d")
STEPS = 100000
SCALES = (1, 2, 4)
IT = (1.25, 1.75, 2.25)
P0 = (.75, -.625, 1.125)
INITIAL = (1., 0., 0., 0., *P0)
RADII = (0., 1.e-18, 1.e-10, math.nextafter(1.e-4, 0.), 1.e-4, math.nextafter(1.e-4, 1.), .001, .01, .1, .55)
POINTS = tuple((r, 0., 0.) for r in RADII) + tuple((r / 3, r / 2, r / 4) for r in RADII[1:])


def native_advance(path):
    library = ctypes.CDLL(str(path))
    step = library.kpu_rotation_step
    step.argtypes = (ctypes.POINTER(ctypes.c_double), ctypes.POINTER(ctypes.c_double), ctypes.c_double)
    step.restype = ctypes.c_int
    return step


def state_rows(write, advance, count, stride, dt):
    state = (ctypes.c_double * 7)(*INITIAL)
    inertia = (ctypes.c_double * 3)(*IT)
    for tick in range(count * stride):
        require(advance(state, inertia, dt) == 1, "native Newton rejected valid state")
        if (tick + 1) % stride == 0:
            write(ROW.pack(*state))


def worker(lib, probe, slot, nonce):
    out = sys.stdout.buffer
    out.write(HEADER.pack(b"ZEO02N01", nonce, bytes.fromhex(digest(lib)), slot, os.getpid()))
    advance = native_advance(lib)
    state_rows(out.write, advance, STEPS, 1, 1 / 120)
    for scale in SCALES:
        state_rows(out.write, advance, 32, scale, 1 / (16 * scale))
    points = "\n".join(" ".join(map(repr, point)) for point in POINTS) + "\n"
    result = subprocess.run([str(probe)], input=points, text=True, capture_output=True, timeout=20, check=True)
    require(not result.stderr, "Jacobian probe stderr")
    lines = result.stdout.splitlines()
    require(len(lines) == len(POINTS), "wrong Jacobian reply")
    for line in lines:
        out.write(JAC.pack(*map(float, line.split())))


def matrix(q):
    w, x, y, z = q[:4]
    return ((1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)),
            (2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)),
            (2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)))


def dot(a, b):
    return math.fsum(x * y for x, y in zip(a, b, strict=True))


def finite_row(stream, shape):
    payload = stream.read(shape.size)
    require(len(payload) == shape.size, "truncated rotation row")
    row = shape.unpack(payload)
    require(all(math.isfinite(x) for x in row), "nonfinite rotation data")
    return row


def conservation(stream):
    peak = orth = 0.
    for _ in range(STEPS):
        sample = finite_row(stream, ROW)
        axes = matrix(sample)
        magnitude = math.dist(tuple(dot(axis, sample[4:]) for axis in axes), P0) / math.hypot(*P0)
        error = math.sqrt(sum((dot(a, b) - (i == j))**2
                              for i, a in enumerate(axes) for j, b in enumerate(axes)))
        peak = max(peak, magnitude)
        orth = max(orth, error)
    require(peak < 1.e-12 and orth < 1.e-13, "native rotation invariants")
    return peak, orth


def reference(client):
    path = client / "tools/zenith_physics_tests/gauss_reference.py"
    specification = importlib.util.spec_from_file_location("zenith_reviewed_gauss_reference", path)
    module = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(module)
    raw = module.reference()
    require(raw["dps"] == 80 and raw["order"] == 8 and len(raw["fine_states"]) == 32, "Gauss reference")
    require(0 < float(raw["max_reference_difference"]) < 1.e-15, "unstable reference")
    return [tuple(map(float, row)) for row in raw["fine_states"]]


def jacobian_truth():
    from mpmath import mp

    with mp.workdps(80):
        return [full_jacobian(mp, point) for point in POINTS]


def full_map(mp, x, y, z):
    hat = mp.matrix([[0, -z, y], [z, 0, -x], [-y, x, 0]])
    angle = mp.sqrt(x * x + y * y + z * z)
    a = mp.sinc(angle)
    b = mp.sinc(angle / 2)**2 / 2
    rotation = mp.eye(3) + a * hat + b * hat * hat
    inertia = mp.diag([mp.mpf("1.375"), mp.mpf(".875"), mp.mpf(".375")])
    skew = rotation * inertia - inertia * rotation.T
    return [a, b, skew[2, 1], skew[0, 2], skew[1, 0]]


def full_jacobian(mp, point):
    f = tuple(map(mp.mpf, point))
    truth = full_map(mp, *f)
    for axis in range(3):
        order = tuple(int(axis == k) for k in range(3))
        for component in range(2, 5):
            def value(*params):
                return full_map(mp, *params)[component]
            truth.append(mp.diff(value, f, order))
    return tuple(map(float, truth))


def compare(stream, truth, jacobian):
    peak, orth = conservation(stream)
    errors = [max(math.dist(finite_row(stream, ROW), state) for state in truth) for _ in SCALES]
    require(all(error > 0 for error in errors), "zero/spoofed refinement error")
    orders = [math.log2(a / b) for a, b in zip(errors, errors[1:])]
    require(all(math.isfinite(x) and x >= 1.98 for x in orders), "rotation convergence order")
    jmax = max(math.dist(finite_row(stream, JAC), row) for row in jacobian)
    require(jmax < 1.e-13 and stream.read(1) == b"", "bad analytic Jacobian or trailing data")
    return {"orders": orders, "momentum": peak, "orthogonality": orth, "jacobian": jmax}


def challenge_for(context):
    contract = authentic(context.read(INDEX))[CODE]["sha256"]
    return normalized({"purpose": "zenith-rotation-v1", "source": context.source,
                       "cold_receipt": context.proof[BUILD], "contract": contract})


def source_book(context):
    roots = context.roots
    base = roots["client"] / "tools/zenith_physics_tests"
    files = (Path(__file__).resolve(), base / "gauss_reference.py",
             roots["server"] / "tools/zenith_rotation_probe.cpp")
    return {p.name: original(p) for p in files}


def replay(context, raw, prior, nonce, library, truth, jacobian):
    seen = set()
    prior = window(raw["compilation"], context.bound(COMPILE), prior, seen)
    values = []
    for slot, row in enumerate(raw["runs"]):
        path = context.bound(RUNS[slot])
        prior = window(row, path, prior, seen)
        log = context.bound(LOGS[slot])
        require(same(row["stderr"], original(log)) and log.stat().st_size == 0, "rotation stderr")
        require(path.stat().st_size == HEADER.size + ROW.size * (STEPS + 96) + JAC.size * len(POINTS),
                "truncated/extra rotation states")
        with path.open("rb") as source:
            expected = (b"ZEO02N01", nonce, bytes.fromhex(library["sha256"]), slot, row["pid"])
            require(HEADER.unpack(source.read(HEADER.size)) == expected, "wrong rotation source header")
            values.append(compare(source, truth, jacobian))
    return values


def evaluate(context):
    for name in RAW_EVIDENCE:
        context.bound(name)
    native, prior = cold_product(context)
    nonce = challenge_for(context)
    raw = context.read(TRACE)
    require(raw["cold_receipt"] == context.proof[BUILD] and same(raw["library"], native), "other cold build")
    require(raw["challenge"] == nonce and len(raw["runs"]) == 3, "wrong rotation challenge")
    require(same(raw["sources"], source_book(context)), "rotation sources changed")
    require(same(raw["probe"], original(context.bound(PROBE))), "Jacobian probe changed")
    truth = reference(context.roots["client"])
    result = replay(context, raw, prior, bytes.fromhex(nonce), native, truth, jacobian_truth())
    return {"steps": STEPS, "reference_digits": 80, "gauss_order": 8, "gauss_nodes": 4,
            "checks": result, "cold_receipt": context.proof[BUILD]}


def capture_window(context, outer):
    runs = context.read(TRACE)["runs"]
    require(len(runs) == 3 and outer["pid"] == runs[0]["pid"], "wrong rotation leader")
    require(outer["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= outer["end_ns"],
            "rotation capture outside observation")


def launch(cmd, directory, out, err):
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(directory), "PYTHONDONTWRITEBYTECODE": "1"}
    start = time.monotonic_ns()
    with out.open("xb") as stdout:
        if err is None:
            proc = spawn(cmd, directory, env, stdout, subprocess.STDOUT)
        else:
            with err.open("xb") as stderr:
                proc = spawn(cmd, directory, env, stdout, stderr)
    row = {"pid": proc.pid, "start_ns": start, "end_ns": time.monotonic_ns(),
           "exit": proc.returncode, "output": original(out)}
    if err is not None:
        row["stderr"] = original(err)
    return row


def spawn(cmd, directory, env, out, err):
    with subprocess.Popen(cmd, cwd=directory, env=env, stdout=out, stderr=err) as proc:
        try:
            proc.wait(timeout=120)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            raise
    require(proc.returncode == 0, "native rotation capture failed")
    return proc


def collect(context, compiler):
    native, finished = cold_product(context)
    require(time.monotonic_ns() >= finished, "different monotonic clock")
    require(same(original(compiler), context.read(BUILD)["compilers"]["g++"]), "compiler drift")
    directory = context.base / ROOT
    directory.mkdir()
    lib = context.bound(LIB)
    nonce = challenge_for(context)
    roots = context.roots
    flags = ["-std=c++20", "-O3", "-ffp-contract=off", "-fno-fast-math", "-fno-associative-math"]
    cmd = [str(compiler), *flags, "-I", str(roots["client"] / "zenith/physics"),
           str(roots["server"] / "tools/zenith_rotation_probe.cpp"), "-o", "jacobian_probe"]
    build = launch(cmd, directory, context.base / COMPILE, None)
    probe = context.base / PROBE
    worker_cmd = [sys.executable, "-IB", str(Path(__file__).resolve()), "--worker", str(lib), str(probe)]
    runs = [launch([*worker_cmd, str(slot), nonce], directory, context.base / RUNS[slot],
                   context.base / LOGS[slot]) for slot in range(3)]
    require(same(original(lib), native), "rotation library changed during capture")
    return {"cold_receipt": context.proof[BUILD], "library": native, "challenge": nonce,
            "probe": original(probe), "sources": source_book(context), "compilation": build, "runs": runs}


if __name__ == "__main__" and len(sys.argv) == 6 and sys.argv[1] == "--worker":
    worker(Path(sys.argv[2]), Path(sys.argv[3]), int(sys.argv[4]), bytes.fromhex(sys.argv[5]))

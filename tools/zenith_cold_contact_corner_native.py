"""【模块职责】对两体接触内核的方向性和二十刚体压挤执行真实冷验。
【上游入口与下游输出】编译当前冻结源码、采原始轨迹、逐步复算动能与角速率。
【线程模型与不变量】独立进程串行；只读复算不执行回执命令，不改生产内核。
【安全修改指南（供人类与轻量 AI 阅读）】自写数值场景不是原版网络、地图或 Win11 接线。
"""
from gzip import GzipFile, open as gzip_open
from hashlib import sha256
import json
from math import dist, fsum, hypot, isfinite
from shutil import copyfileobj
import time
from struct import Struct


from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import window
from zenith_cold_inputs import digest, original, require
from zenith_cold_rotation import launch


CODE = "GV-26"
INDEX = "clean/requirements.json"
ROOT = "clean/contact-corner/"
TRACE = ROOT + "runs.json"
LIB = COLD + "compiled/" + NATIVE.output
STOCK = "tools/zenith_physics_tests/contact_check.cpp"
DRIVER = "tools/zenith_physics_tests/corner_capture.cpp"
FLAGS = ("-std=c++20", "-O3", "-Wall", "-Wextra", "-Werror", "-ffp-contract=off", "-fno-fast-math",
         "-fno-associative-math")
NATIVE_LOG = COLD + "logs/native.json"
COLD_FILES = (BUILD, NATIVE_LOG, COLD + "logs/native.out", COLD + "logs/native.err", LIB)
COMPILE_LOG = (ROOT + "stock-build.log", ROOT + "capture-build.log")
EXEC = (ROOT + "stock", ROOT + "capture")
SNIPPET = ROOT + "contact_fixture.inc"
CORNERS = tuple(ROOT + f"corner-{i}.bin.gz" for i in range(3))
SLIDES = tuple(ROOT + f"slide-{i}.json" for i in range(3))
NEG = ROOT + "external-kick.bin.gz"
STDERR = tuple(item + ".err" for item in (*CORNERS, *SLIDES, NEG))
EVIDENCE = (INDEX, TRACE, *CORNERS, *SLIDES, NEG, SNIPPET, *EXEC, BUILD, NATIVE_LOG, LIB)
RAW_EVIDENCE = (*EVIDENCE, *COMPILE_LOG, *STDERR, COLD + "logs/native.out", COLD + "logs/native.err")


HEAD = Struct("<4s64sII")
INVERSE = Struct("<2f")
FRAME = Struct("<4I3Qd")
BODY = Struct("<3f6d")
ISOTROPY = ("bridge", "translation", "solid_horizontal", "solid_inclined", "room_float", "box_limit")


def magnitude_squared(a, b, c):
    return a * a + b * b + c * c


def read_run(path, steps, nonce):
    rows = []
    digest = sha256()
    with gzip_open(path, "rb") as stream:
        tag, obs, active, recorded = read_row(stream, HEAD, digest)
        require(tag == b"K20H" and active == 20 and recorded == steps, "wrong body population/length")
        require(obs == nonce.encode("ascii"), "contact challenge not captured by native process")
        weights = [read_row(stream, INVERSE, digest) for _ in range(active)]
        require(all(mass == 1. and rotation > 0. for mass, rotation in weights), "unexpected masses or inertia")
        positions = None
        seen = 0
        for index in range(steps + 1):
            tick, contacts, participants, asleep, unresolved, warm, rollbacks, native_energy = read_row(
                stream, FRAME, digest
            )
            require(index == tick and asleep == 0 and contacts < 8192 and participants < (1 << 20),
                    "incorrect frame/unsupported environment")
            raw = [read_row(stream, BODY, digest) for _ in range(active)]
            if positions is None:
                positions = [body[:3] for body in raw]
            energy, summed, linear, angular, excursion = values(raw, positions, weights)
            seen |= participants
            require(native_energy == energy, "native kinetic energy failed independent component sum")
            rows.append((tick, contacts, participants, unresolved, warm, rollbacks,
                         energy, summed, linear, angular, excursion,
                         min(body[1] for body in raw), max(body[1] for body in raw)))
        require(not stream.read(1), "trailing bytes after the declared trajectory")
    return rows, digest.hexdigest(), seen


def read_row(stream, fields, digest):
    raw = stream.read(fields.size)
    require(len(raw) == fields.size, "missing timeline record")
    digest.update(raw)
    return fields.unpack(raw)


def ordered_sum(items):
    total = 0.
    for item in items:
        total += item
    return total


def values(raw, positions, weights):
    energies = []
    linear = angular = excursion = 0.
    for body, start, (mass, inertia) in zip(raw, positions, weights, strict=True):
        require(all(map(isfinite, body)), "nonfinite rigid state")
        x, y, z, vx, vy, vz, wx, wy, wz = body
        energies.append(.5 * (magnitude_squared(vx, vy, vz) / mass + magnitude_squared(wx, wy, wz) / inertia))
        linear = max(linear, hypot(vx, vy, vz))
        angular = max(angular, hypot(wx, wy, wz))
        excursion = max(excursion, dist(start, (x, y, z)))
    return ordered_sum(energies), fsum(energies), linear, angular, excursion


def gains(rows, column):
    track = [row[column] for row in rows]
    return max(now - last for now, last in zip(track[1:], track))


def stock(path):
    data = json.loads(path.read_bytes())
    checked = {}
    for name in ISOTROPY:
        curve = data[f"{name}_distances_m"]
        require(len(curve) == 360 and all(isfinite(x) and x > 0 for x in curve), "wrong azimuth sample")
        mean = ordered_sum(curve) / 360
        error = max(abs(x - mean) / mean for x in curve)
        require(error == data[f"{name}_relative_error"], "reported directional error disagrees")
        checked[name] = error
    require(all(checked[name] < 1.e-4 for name in ISOTROPY if name != "box_limit")
            and checked["box_limit"] > .08, "directional witness or anisotropic control failed")
    return data, checked


def summarize(rows, stock):
    it = iter(rows)
    first = next(it)
    energy = [first[6]]
    contact_count = first[1]
    contact_steps = int(first[1] > 0)
    prev_energy, prev_summed = first[6], first[7]
    max_delta_j = fsum_max_delta_j = None
    max_linear, max_angular, max_excursion = first[8], first[9], first[10]
    min_y, max_y = first[11], first[12]
    for row in it:
        row_energy, row_summed = row[6], row[7]
        energy.append(row_energy)
        contact_count += row[1]
        contact_steps += row[1] > 0
        delta_j = row_energy - prev_energy
        fsum_delta_j = row_summed - prev_summed
        if max_delta_j is None or delta_j > max_delta_j:
            max_delta_j = delta_j
        if fsum_max_delta_j is None or fsum_delta_j > fsum_max_delta_j:
            fsum_max_delta_j = fsum_delta_j
        prev_energy, prev_summed = row_energy, row_summed
        if row[8] > max_linear:
            max_linear = row[8]
        if row[9] > max_angular:
            max_angular = row[9]
        if row[10] > max_excursion:
            max_excursion = row[10]
        if row[11] < min_y:
            min_y = row[11]
        if row[12] > max_y:
            max_y = row[12]
    last = rows[-1]
    require(energy == stock["corner_energy_J"], "extended witness differs from earlier production fixture")
    require(contact_count == stock["corner_contact_count"]
            and contact_steps == stock["corner_contact_steps"], "wrong contact totals")
    require(max_delta_j <= 0. and energy[-1] < energy[0], "unforced kinetic energy increased")
    require(stock["corner_warm"] == last[4] and stock["corner_unresolved"] == last[3],
            "contact internal counters differ")
    return dict(
        body_count=20, active_participants=20, frames=5000, seconds=5000 / 120,
        initial_j=energy[0], final_j=energy[-1], max_delta_j=max_delta_j, fsum_max_delta_j=fsum_max_delta_j,
        max_linear_m_s=max_linear, max_angular_rad_s=max_angular,
        max_excursion_m=max_excursion, min_y_m=min_y,
        max_y_m=max_y, contacts=stock["corner_contact_count"],
        contact_steps=stock["corner_contact_steps"], warm_contacts=last[4], unresolved=last[3],
        order_rollbacks=last[5], maximum_asleep=0, gravity=False, velocity_caps=False)


def challenge(context):
    clause = authentic(context.read(INDEX))[CODE]["sha256"]
    return normalized(dict(purpose="p14-gv26-solid-corner-v1", source=context.source,
                           build=context.proof[BUILD], clause=clause))


def trusted_sources(context):
    root = context.roots["client"]
    names = (STOCK, DRIVER, "engine_physics_next/solid.hpp", "engine_physics_next/surface_frame.hpp")
    return {name: original(root / name) for name in names}


def fixture_snippet(context):
    # The stock file's fixture helpers remain byte-for-byte upstream; only its standalone main is omitted.
    text = (context.roots["client"] / STOCK).read_bytes()
    source, marker, _ = text.rpartition(b"\nint main()")
    require(bool(marker) and b"void cornerTick(" in source, "unexpected trusted contact fixture")
    return source + b"\n"


def compile_pair(context, compiler, directory, lib):
    require(same(original(compiler), context.read(BUILD)["compilers"]["g++"]), "unexpected g++")
    root = context.roots["client"]
    includes = ["-I", str(root / "engine_physics_next"), "-I", str(directory)]
    link = [str(lib), "-Wl,-rpath," + str(lib.parent)]
    result = []
    for slot, source in enumerate((STOCK, DRIVER)):
        cmd = [str(compiler), *FLAGS, *includes, str(root / source), *link, "-o", str(context.base / EXEC[slot])]
        if slot == 1:
            cmd.insert(1, "-Wno-unused-function")
        result.append(launch(cmd, directory, context.base / COMPILE_LOG[slot], None))
    return result


def capture_compressed(context, directory, executable, out, nonce, external=False):
    # Keep at most one uncompressed, fixed-size native state stream in private scratch.
    scratch = directory / "working.raw"
    argv = [str(executable), nonce]
    if external:
        argv.append("external-kick")
    row = launch(argv, directory, scratch, context.base / (out + ".err"))
    target = context.base / out
    allowed = HEAD.size + 20 * INVERSE.size + (3 if external else 5001) * (FRAME.size + 20 * BODY.size)
    require(row["output"]["size"] == allowed, "unexpected raw contact size")
    with scratch.open("rb") as source, target.open("xb") as file:
        with GzipFile(filename="", mode="wb", compresslevel=1, fileobj=file, mtime=0) as archive:
            copyfileobj(source, archive, 262144)
    scratch.unlink()
    row["raw"] = row["output"]
    row["output"] = original(target)
    return row


def collect(context, compiler):
    lib_info, done = cold_product(context)
    require(done <= time.monotonic_ns(), "different native monotonic clock")
    directory = context.base / ROOT
    directory.mkdir()
    snippet = context.base / SNIPPET
    with snippet.open("xb") as stream:
        stream.write(fixture_snippet(context))
    nonce = challenge(context)
    library = context.bound(LIB)
    compilers = compile_pair(context, compiler, directory, library)
    runs = []
    slides = []
    for corner, azimuths in zip(CORNERS, SLIDES, strict=True):
        runs.append(capture_compressed(context, directory, context.base / EXEC[1], corner, nonce))
        slides.append(launch([str(context.base / EXEC[0])], directory, context.base / azimuths,
                             context.base / (azimuths + ".err")))
    negative = capture_compressed(context, directory, context.base / EXEC[1], NEG, nonce, external=True)
    require(same(original(library), lib_info), "native product changed during GV-26")
    return dict(cold_receipt=context.proof[BUILD], library=lib_info, challenge=nonce,
                sources=trusted_sources(context),
                build=compilers, executables=[original(context.base / path) for path in EXEC],
                runs=runs, slides=slides, negative=negative)


def verify_process(context, name, row, previous, seen):
    path = context.bound(name)
    end = window(row, path, previous, seen)
    err = context.bound(name + ".err")
    require(same(original(err), row["stderr"]) and err.stat().st_size == 0, "contact capture stderr")
    return end, path


def compare_corner(row, path, nonce, expected):
    data, actual_sha, seen = read_run(path, 5000, nonce)
    require(actual_sha == row["raw"]["sha256"] and seen == (1 << 20) - 1, "not all 20 actual contacts")
    values = summarize(data, expected)
    values.update(full_trajectory=actual_sha)
    return values


def evaluate(context):
    for name in RAW_EVIDENCE:
        context.bound(name)
    library, prior = cold_product(context)
    raw = context.read(TRACE)
    nonce = challenge(context)
    require(same(raw["library"], library) and raw["cold_receipt"] == context.proof[BUILD],
            "contact proof not from designated native cold build")
    require(raw["challenge"] == nonce and same(raw["sources"], trusted_sources(context)), "contact source drift")
    require(context.bound(SNIPPET).read_bytes() == fixture_snippet(context), "not the exact original fixture")
    require(len(raw["build"]) == 2 and len(raw["runs"]) == 3 and len(raw["slides"]) == 3, "missing GV-26 runs")
    require(raw["executables"] == [original(context.bound(path)) for path in EXEC], "contact executable drift")
    seen = set()
    for path, row in zip(COMPILE_LOG, raw["build"], strict=True):
        prior = window(row, context.bound(path), prior, seen)
    result = []
    for i, (corner_row, slide_row) in enumerate(zip(raw["runs"], raw["slides"], strict=True)):
        prior, data = verify_process(context, CORNERS[i], corner_row, prior, seen)
        prior, path = verify_process(context, SLIDES[i], slide_row, prior, seen)
        stock_values, errors = stock(path)
        values = compare_corner(corner_row, data, nonce, stock_values)
        values.update(isotropy_relative=errors)
        result.append(values)
    require(result[0] == result[1] == result[2], "independent corner witnesses disagree")
    _, negative = verify_process(context, NEG, raw["negative"], prior, seen)
    control, digest_value, _ = read_run(negative, 2, nonce)
    negative_gain = gains(control, 6)
    require(digest_value == raw["negative"]["raw"]["sha256"] and negative_gain > 10.,
            "external work negative control missed")
    return dict(**result[0], processes=7, negative_gain_j=negative_gain, cold_receipt=context.proof[BUILD],
                scope="Linux author-created rigid body math; not original game NPC, TCP or Windows")


def capture_window(context, row):
    trace = context.read(TRACE)
    require(len(trace["runs"]) == 3 and row["pid"] == trace["runs"][0]["pid"], "wrong contact process leader")
    require(row["start_ns"] <= trace["build"][0]["start_ns"] and trace["negative"]["end_ns"] <= row["end_ns"],
            "contact witnesses outside observed measurement")

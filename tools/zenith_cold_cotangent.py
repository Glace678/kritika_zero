"""【模块职责】复算 EO-05 候选的余切光顺、质量、权重、8D 锁边与 Blender CPU 输出。
【上游入口与下游输出】读取同源三进程原始数组、基础网格、渲染像素与工具凭证，生成数值子项。
【线程模型与不变量】仅按固定数组目录和大小读取；不运行采集器、Blender 或证物指定的命令。
【安全修改指南】平均半径、单点偏差与 GPU/实机是不同指标，禁止把一个成功视为另一个成功。
"""
from collections import Counter
import json
from math import prod
from pathlib import Path
import zipfile

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES, window
from zenith_cold_inputs import digest, original, require


CODE = "EO-05"
BUILD = "clean/build.json"
INDEX = "clean/requirements.json"
ROOT = "clean/cotangent/"
TRACE = ROOT + "runs.json"
CAPTURE = ROOT + "capture.py.txt"
RINGS = (8, 9, 10, 11, 12)
SEEDS = (1405, 2405, 3405)
NATIVE = ("zenith/mesh/cotangent.py", "zenith/mesh/refine.py", "zenith/mesh/qem8.py",
          "tools/zenith_mesh_blender.py", "zenith/mesh/analytic.py")
ROLES = ("arrays.npz", "source.npz", "refined.npz", "blender.png", "blender.json", "blender.out")
RUN_FILES = tuple(ROOT + f"run-{slot}/" + name for slot in range(3) for name in ROLES)
LOGS = tuple(ROOT + f"run-{slot}.err" for slot in range(3))
EVIDENCE = (BUILD, INDEX, TRACE, CAPTURE, *RUN_FILES)
RAW_EVIDENCE = (INDEX, TRACE, CAPTURE, *RUN_FILES, *LOGS, *COLD_FILES)
DENSE_TOL = 1.e-11
RADIUS_LIMIT = .05
FLOOR = 1.e-4


def input_model(client):
    hashes = {}
    for name in NATIVE:
        item = client / name
        require(item.is_file() and item.resolve(strict=True) == item, "indirect mesh source")
        hashes[name] = digest(item)
    return normalized(hashes)


def challenge(context):
    contract = authentic(context.read(INDEX))[CODE]["sha256"]
    return normalized({"purpose": "EO05-cotan-v1", "source": context.source, "build": context.proof[BUILD],
                       "clause": contract})


def np_entry(archive, member):
    import numpy as np

    with archive.open(member) as data:
        require(np.lib.format.read_magic(data) == (1, 0), "unsupported numerical array header")
        shape, _, dtype = np.lib.format.read_array_header_1_0(data, max_header_size=1024)
        count = prod(shape)
        require(1 <= len(shape) <= 4 and count > 0 and dtype.kind in "ifu", "unsupported array type")
        require(count * dtype.itemsize == member.file_size - data.tell(), "mesh array extent mismatch")


def load_npz(path, names, limit):
    import numpy as np

    limit *= 1024
    require(0 < path.stat().st_size <= limit, "invalid mesh array size")
    with zipfile.ZipFile(path) as archive:
        files = archive.infolist()
        expected = {name + ".npy" for name in names}
        require(len(files) == len(names) and {row.filename for row in files} == expected,
                "unexpected mesh members")
        require(sum(row.file_size for row in files) <= limit, "oversized mesh arrays")
        for member in files:
            np_entry(archive, member)
    with np.load(path, allow_pickle=False, max_header_size=1024) as bundle:
        arrays = {name: bundle[name] for name in names}
    for array in arrays.values():
        require(array.dtype.kind in "ifu" and np.isfinite(array).all(), "unsafe or nonfinite mesh numbers")
    return arrays


def fixture(points, faces, count=None):
    require(points.ndim == 2 and points.shape[1] == 3 and 3 <= len(points) <= 512, "mesh vertex shape")
    require(faces.ndim == 2 and faces.shape[1] == 3 and 1 <= len(faces) <= 1024, "mesh triangle shape")
    if count is not None:
        require(len(points) == count and len(faces) == 2 * count - 4, "wrong analytic topology size")
    require(faces.dtype.kind in "iu" and faces.min() >= 0 and faces.max() < len(points), "mesh indices")


def geometry(points, faces):
    import numpy as np

    fixture(points, faces)
    weights = np.zeros((len(points), len(points)))
    mass = np.zeros(len(points))
    for vertex_ids in faces:
        corners = points[vertex_ids]
        twice_area = np.linalg.norm(np.cross(corners[1] - corners[0], corners[2] - corners[0]))
        require(twice_area > 1.e-12, "degenerate matrix triangle")
        mass[vertex_ids] += twice_area / 6
        for i in range(3):
            a, b = (i + 1) % 3, (i + 2) % 3
            weight = (corners[a] - corners[i]) @ (corners[b] - corners[i]) / (2 * twice_area)
            va, vb = vertex_ids[a], vertex_ids[b]
            weights[va, vb] += weight
            weights[vb, va] += weight
    edges = {tuple(sorted((int(a), int(b)))) for tri in faces for a, b in zip(tri, np.roll(tri, 1))}
    for a, b in edges:
        weights[a, b] = weights[b, a] = max(FLOOR, weights[a, b])
    return weights, mass, edges


def normalize(points, weights, masses):
    import numpy as np

    degree = weights.sum(axis=1)
    stiffness = np.diag(degree) - weights
    scale = np.max(degree / masses) * masses
    normal = stiffness / scale[:, None]
    part = normal @ (points - np.average(points, axis=0, weights=masses))
    moment_hi = np.sum(scale[:, None] * part**2)
    moment_lo = np.sum(points * (stiffness @ points))
    require(moment_lo > 0., "undefined Taubin passband")
    return normal, min(.075, moment_hi / moment_lo)


def steps(points, normal, strength, band, two_pass=True):
    import numpy as np

    output = np.empty((21, *points.shape), dtype=np.float64)
    output[0] = points
    second = -strength / (1 - strength * band)
    for tick in range(1, 21):
        piece = output[tick - 1] - strength * (normal @ output[tick - 1])
        if two_pass:
            piece = piece - second * (normal @ piece)
        output[tick] = piece
    return output


def seeded_sphere(points, faces, ring, seed):
    import numpy as np

    phase = np.random.default_rng(seed).uniform(0, 2 * np.pi)
    irregular = .35 + (.07 * ring) % .35
    theta = np.pi * np.arange(1, ring)[:, None] / ring
    wedge = theta + irregular * np.sin(2 * theta) / ring
    azimuth = np.pi * np.arange(2 * ring)[None, :] / ring
    skew = azimuth + irregular * np.sin(3 * azimuth + .8 * wedge + phase) / (2 * ring)
    xy = np.sin(wedge)
    cloud = np.stack((xy * np.cos(skew), xy * np.sin(skew), np.broadcast_to(np.cos(wedge), skew.shape)), axis=-1)
    target = np.concatenate(([[0, 0, 1]], cloud.reshape(-1, 3), [[0, 0, -1]]))
    require(np.max(abs(target - points)) < 2.e-15, "not the locked sphere source")
    edges = Counter()
    for face in faces:
        for a, b in zip(face, np.roll(face, 1)):
            edges[tuple(sorted((int(a), int(b))))] += 1
    require(all(count == 2 for count in edges.values()) and len(edges) == 3 * len(points) - 6,
            "not the closed sphere fixture")


def sphere_case(data, ring, seed):
    import numpy as np

    p, f, measured, recorded_mass, negative = (data[f"{key}{ring}"] for key in ("p", "f", "seq", "mass", "u"))
    fixture(p, f, 2 + (ring - 1) * 2 * ring)
    seeded_sphere(p, f, ring, seed)
    require(measured.shape == (21, *p.shape) and negative.shape == p.shape, "truncated twenty rounds")
    require(np.max(abs(np.linalg.norm(p, axis=1) - 1.)) < 1.e-14, "not a unit sphere")
    w, m, _ = geometry(p, f)
    require(recorded_mass.shape == m.shape and np.max(abs(m - recorded_mass)) < DENSE_TOL, "wrong masses")
    require(m.max() / m.min() > 1.6, "missing nonuniform topology")
    laplace, band = normalize(p, w, m)
    step_error = float(np.max(abs(steps(p, laplace, .5, band) - measured)))
    require(step_error < DENSE_TOL and np.linalg.norm(p - measured[-1]) > 1.e-5, "wrong actual Taubin steps")
    edge = (w > 0).astype(float)
    umbrella = np.eye(len(p)) - edge / edge.sum(axis=1)[:, None]
    require(np.max(abs(steps(p, umbrella, .5, .075, two_pass=False)[-1] - negative)) < DENSE_TOL,
            "wrong uniform negative")
    radius = np.linalg.norm(measured, axis=2)
    means = radius.mean(axis=1)
    mean_drift = float(abs(means[-1] - means[0]) * 100)
    shrink = float(max(0., means[0] - means[-1]) * 100)
    pointwise = float(np.max(abs(radius[-1] - radius[0])) * 100)
    raw_negative = float((means[0] - np.linalg.norm(negative, axis=1).mean()) * 100)
    require(mean_drift < RADIUS_LIMIT and raw_negative > 8., "radius contraction contract")
    return {"ring": ring, "mean_radius": means.tolist(), "mean_drift_percent": mean_drift,
            "shrink_percent": shrink, "pointwise_max_percent": pointwise,
            "umbrella_percent": raw_negative, "trajectory_error": step_error}


def weights_and_noise(data):
    import numpy as np

    points, faces, smoothed = (data[key] for key in ("rough", "rough_f", "polished"))
    fixture(points, faces)
    graph, mass, _ = geometry(points, faces)
    operator, band = normalize(points, graph, mass)
    require(np.max(abs(steps(points, operator, .5, band)[-1] - smoothed)) < DENSE_TOL, "wrong sharp-field steps")
    sigmas = [float(np.linalg.norm(row, axis=1).std()) for row in (points, smoothed)]
    require(sigmas[0] > .03 and sigmas[1] < .8 * sigmas[0], "no high-frequency attenuation")
    init, result, pins = data["weight_initial"], data["weight_final"], data["weight_pins"].astype(bool)
    p, f = data["weight_p"], data["weight_f"]
    fixture(p, f)
    require(init.shape == result.shape == (len(p), 3) and pins.shape == (len(p),), "skin shape")
    require(0 < pins.sum() < len(p) and np.array_equal(init[pins], result[pins]), "diffusion changed pins")
    require(np.min(result) >= 0. and np.max(abs(result.sum(axis=1) - 1.)) < DENSE_TOL, "invalid skin simplex")
    w, m, _ = geometry(p, f)
    h = (np.diag(w.sum(axis=1)) - w) / np.sqrt(m[:, None])
    energies = [float(np.sum((h @ row)**2)) for row in (init, result)]
    require(energies[0] > 0 and energies[1] < .8 * energies[0], "no true diffusion")
    return {"radial_noise_sigma": sigmas, "weight_energies": energies, "pins": int(pins.sum())}


def locked_qem(data):
    import numpy as np

    first, last = data["qem_before_f"], data["qem_after_f"]
    initial, final = data["qem_before_p"], data["qem_after_p"]
    fixture(initial, first)
    fixture(final, last)
    require(initial.shape == final.shape and 0 < len(last) < len(first), "no actual QEM collapse")
    edge_counts = Counter(tuple(sorted((int(a), int(b))))
                          for face in first for a, b in zip(face, np.roll(face, 1)))
    boundary = {edge for edge, count in edge_counts.items() if count == 1}
    seam = {edge for edge in edge_counts if initial[edge[0], 0] == initial[edge[1], 0] == 0.}
    pre = boundary | seam
    post = {tuple(sorted((int(a), int(b)))) for face in last for a, b in zip(face, np.roll(face, 1))}
    lock = set(map(tuple, data["locks"].tolist()))
    require(len(lock) == 49 and lock == pre and lock <= post, "QEM removed the original locked edges")
    ids = sorted({vertex for edge in lock for vertex in edge})
    require(np.array_equal(initial[ids], final[ids]), "QEM moved a locked endpoint")
    embedding, actual = data["embedded"], data["quadric"]
    require(embedding.shape == (3, 3, 8) and actual.shape == (3, 9, 9), "not an 8D homogeneous quadric")
    difference = 0.
    for vertices, matrix in zip(embedding, actual, strict=True):
        basis = (vertices[1:] - vertices[0]).T
        twist, _, _ = np.linalg.svd(basis, full_matrices=False)
        normal_projector = np.eye(8) - twist @ twist.T
        shifted = np.column_stack((np.eye(8), -vertices[0]))
        expected = shifted.T @ normal_projector @ shifted
        difference = max(difference, float(np.max(abs(matrix - expected))))
    require(difference < DENSE_TOL and len(last) == 52, "wrong 8D quadric/locked lower bound")
    require(data["boundary"].tolist() == [FLOOR, 1.0], "missing obtuse/degenerate controls")
    return {"locked": len(lock), "faces_before": len(first), "faces_after": len(last), "quadric_error": difference,
            "obtuse_edge_floor": FLOOR, "degenerate_rejected": True}


def records():
    leaves = tuple(f"{stem}{n}" for n in RINGS for stem in ("p", "f", "seq", "mass", "u"))
    extra = ("rough", "rough_f", "polished", "weight_initial", "weight_final", "weight_pins", "weight_p",
             "weight_f", "qem_before_f", "qem_after_f", "qem_before_p", "qem_after_p",
             "locks", "embedded", "quadric", "boundary")
    return leaves + extra


def blender(context, files, stamp, seen):
    import numpy as np
    from PIL import Image

    row = context.read(files["blender.json"])
    require(row["version"] == "4.3.2" and row["engine"] == "CYCLES", "wrong Blender engine")
    pid = row["pid"]
    require(type(pid) is int and pid > 0 and pid not in seen, "duplicate Blender process")
    seen.add(pid)
    require(type(row["renderNs"]) is int and row["renderNs"] > 0 and row["dimensions"] == [1440, 780],
            "invalid Blender timing/size")
    for role, name in (("source", "source.npz"), ("rounded", "refined.npz")):
        path = context.bound(files[name])
        require(row[role]["meshInputSha256"] == digest(path), "different Blender original geometry")
        data = load_npz(path, ("positions", "indices", "normals", "weights"), 512)
        fixture(data["positions"], data["indices"])
        fits = row[role]["points"] == len(data["positions"]) and row[role]["triangles"] == len(data["indices"])
        require(fits, "different rendered topology")
    image = context.bound(files["blender.png"])
    require(digest(image) == row["pngSha256"] and 0 < image.stat().st_size <= 3 * 1024 ** 2,
            "different Blender pixel object")
    with Image.open(image) as source:
        require(source.format == "PNG" and source.size == (1440, 780), "wrong Blender decoded image")
        pixels = np.asarray(source.convert("RGB"), dtype=np.int16)
    outside = np.concatenate((pixels[0], pixels[-1], pixels[:, 0], pixels[:, -1]))
    background = np.median(outside, axis=0)
    changed = np.linalg.norm(pixels - background, axis=2) > 25
    panes = [int(changed[:, :720].sum()), int(changed[:, 720:].sum())]
    raw = context.bound(files["blender.out"])
    require(0 < raw.stat().st_size <= 128 * 1024, "Blender stdout bound")
    console = raw.read_text(encoding="utf-8")
    original_rows = [json.loads(line) for line in console.splitlines() if line.startswith('{"scope":')]
    require(len(original_rows) == 1 and same(original_rows[0], row), "Blender stdout differs from its receipt")
    require("Blender 4.3.2" in console and "Saved:" in console and min(panes) > 10_000,
            "no Blender CPU output")
    require(stamp["blender_sha256"] == context.proof[files["blender.json"]], "unbound Blender receipt")
    return {"pid": pid, "pixel_counts": panes, "original_time_ns": row["renderNs"]}


def evaluate(context):
    _, prior = cold_product(context)
    trace = context.read(TRACE)
    require(trace["claim_sha256"] == challenge(context), "wrong cotangent cold challenge")
    require(trace["model_sha256"] == input_model(context.roots["client"]), "unrelated cotangent source")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "unrelated cotangent verifier")
    source = context.bound(CAPTURE)
    require(0 < source.stat().st_size <= 64 * 1024 and same(trace["capture"], original(source)),
            "unrelated array producer source")
    blender_reader = context.roots["client"] / "tools/zenith_mesh_blender.py"
    require(same(trace["blender_script"], original(blender_reader)), "unrelated Blender producer source")
    require(type(trace["runs"]) is list and len(trace["runs"]) == len(SEEDS), "missing geometry runs")
    seen, blender_seen, results = set(), set(), []
    for slot, stamp in enumerate(trace["runs"]):
        files = {name: ROOT + f"run-{slot}/" + name for name in ROLES}
        path = context.bound(files["arrays.npz"])
        prior = window(stamp, path, prior, seen)
        require(stamp["seed"] == SEEDS[slot], "wrong fixed original fixture")
        log = context.bound(LOGS[slot])
        require(same(stamp["stderr"], original(log)) and log.stat().st_size == 0, "geometry capture failed")
        data = load_npz(path, records(), 2048)
        spheres = [sphere_case(data, ring, SEEDS[slot]) for ring in RINGS]
        report = {"sphere": spheres, "weight": weights_and_noise(data), "qem": locked_qem(data),
                  "blender": blender(context, files, stamp, blender_seen)}
        results.append(report)
    return {"scope": "analytic radius mean and original Blender CPU raster; not Windows/game/pointwise bound",
            "cold_receipt": context.proof[BUILD], "runs": results}

"""【模块职责】从原始掩码和未量化结果复算 EO-07 全像素精确欧氏距离。
【上游入口与下游输出】只读当前双仓和固定格式的三组证物，返回逐像素误差；采集另走固定入口。
【线程模型与不变量】每组独立、原始像素不经压缩或舍入；验证不运行上传代码或第三方程序。
【安全修改指南】数值契约不验收商业原脸、浏览器 Float32、L16 或 D3D9；不要把这些项计入零误差。
"""
from hashlib import sha256
import math
from pathlib import Path
import struct


from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES, window
from zenith_cold_inputs import digest, original, require


CODE = "EO-07"
BUILD = "clean/build.json"
INDEX = "clean/requirements.json"
ROOT = "clean/face/"
TRACE = ROOT + "runs.json"
RUNS = tuple(ROOT + f"run-{i}.bin" for i in range(3))
LOGS = tuple(ROOT + f"run-{i}.err" for i in range(3))
EVIDENCE = (BUILD, INDEX, TRACE, *RUNS)
RAW_EVIDENCE = (INDEX, TRACE, *RUNS, *LOGS, *COLD_FILES)
SOURCES = ("zenith/mesh/edt.py", "zenith/mesh/uv_atlas.py")
HEADER = struct.Struct("<8s32s32sBI")
PHASES = 24


def source_model(client):
    hashes = {}
    for name in SOURCES:
        item = client / name
        require(item.is_file() and item.resolve(strict=True) == item, "indirect face operator source")
        hashes[name] = digest(item)
    return normalized(hashes)


def challenge_for(context):
    requirement = authentic(context.read(INDEX))[CODE]["sha256"]
    labels = {"purpose": "zenith-fh-face-v1", "clause": CODE, "source": context.source,
              "cold_receipt": context.proof[BUILD], "contract": requirement}
    return bytes.fromhex(normalized(labels))


def direction_masks(nonce, slot):
    import numpy as np

    # 文档要求的是数值契约。采用自写锐边头形并调光向，不附带游戏原纹理。
    draw = sha256(nonce + bytes([slot])).digest()
    yy, xx = np.indices((40, 40), dtype=np.int32) - 20
    body = (xx * xx * (12 + draw[0] % 8) + yy * yy * 14) <= 3200
    cut = (xx >= 9) & (yy >= 5 + draw[1] % 4)
    masks = []
    for i in range(PHASES):
        angle = i * math.tau / PHASES
        dx = round(1000 * math.cos(angle))
        dy = round(1000 * math.sin(angle))
        plane = dx * xx + dy * yy >= draw[2 + i] * 10 - 1100
        masks.append(body & ~cut & plane)
    return np.asarray(masks)


def fixtures(nonce, slot):
    import numpy as np

    masks = list(direction_masks(nonce, slot))
    vertical, horizontal = np.indices((33, 41))
    sharp = ((vertical >= 7) & (horizontal > 14)) | ((vertical >= 2) & (horizontal > 31))
    sparse = np.zeros((33, 41), dtype=bool)
    sparse[0, -1] = True
    narrow = sparse[0:1]
    tall = sparse[:, -1:]
    masks.extend((sharp, ~sharp.T, sparse, ~sparse, narrow, tall))
    return masks


def brute(mask):
    import numpy as np

    coords = np.indices(mask.shape, dtype=np.int32).reshape(2, -1).T
    target = mask.reshape(-1)
    require(target.any() and not target.all(), "empty signed class")
    result = np.empty(len(target), dtype=np.float64)
    comparisons = 0
    for sign in (False, True):
        select = np.flatnonzero(target == sign)
        sites = coords[target != sign]
        comparisons += len(sites) * len(select)
        for start in range(0, len(select), 96):
            part = select[start:start + 96]
            difference = coords[part, None] - sites[None]
            squares = difference[..., 0] ** 2 + difference[..., 1] ** 2
            expected = np.sqrt(squares.min(axis=1).astype(np.float64))
            result[part] = expected if sign else -expected
    return result.reshape(mask.shape), comparisons


def recompute(path, nonce, model, slot, pid):
    import numpy as np

    masks = fixtures(nonce, slot)
    expected_size = HEADER.size + 2 + sum(mask.size * 9 for mask in masks)
    require(path.stat().st_size == expected_size, "truncated or extra FH evidence")
    count = 0
    pixels = 0
    maximum = 0.
    with path.open("rb") as stream:
        expected = (b"ZFHEDT01", nonce, bytes.fromhex(model), slot, pid)
        require(HEADER.unpack(stream.read(HEADER.size)) == expected, "wrong mask model or challenge")
        require(stream.read(2) == b"\x01\x01", "missing empty/full rejection")
        for expected_mask in masks:
            count_pixels = expected_mask.size
            data = stream.read(count_pixels)
            mask = np.frombuffer(data, dtype="u1").reshape(expected_mask.shape)
            require(np.array_equal(mask, expected_mask), "wrong procedural mask")
            raw = stream.read(count_pixels * 8)
            actual = np.frombuffer(raw, dtype="<f8").reshape(mask.shape)
            valid = np.isfinite(actual).all() and np.array_equal(actual > 0, expected_mask)
            require(valid, "invalid signed field")
            target, comparisons = brute(expected_mask)
            error = float(np.max(np.abs(actual - target)))
            require(error == 0.0 and error < 1.e-6, "wrong exact FH pixel")
            count += comparisons
            pixels += count_pixels
            maximum = max(maximum, error)
        require(stream.read(1) == b"", "trailing face payload")
    return {"masks": len(masks), "angles": PHASES, "pixels": pixels,
            "brute_pairs": count, "max_error_px": maximum, "uniform_rejected": 2}


def capture_window(context, outer):
    runs = context.read(TRACE)["runs"]
    require(type(runs) is list and len(runs) == len(RUNS), "missing FH runs")
    require(outer["pid"] == runs[0]["pid"], "wrong FH leader")
    require(outer["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= outer["end_ns"],
            "FH capture outside observation")


def evaluate(context):
    _, prior = cold_product(context)
    model = source_model(context.roots["client"])
    nonce = challenge_for(context)
    trace = context.read(TRACE)
    require(trace["cold_receipt"] == context.proof[BUILD], "different FH cold receipt")
    require(trace["model"] == model and trace["challenge"] == nonce.hex(), "wrong mask model or challenge")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "different FH verifier")
    runs = trace["runs"]
    require(type(runs) is list and len(runs) == len(RUNS), "missing FH runs")
    seen = set()
    results = []
    for slot, row in enumerate(runs):
        path = context.bound(RUNS[slot])
        prior = window(row, path, prior, seen)
        log = context.bound(LOGS[slot])
        require(same(original(log), row["stderr"]) and log.stat().st_size == 0, "FH process stderr")
        results.append(recompute(path, nonce, model, slot, row["pid"]))
    return {"scope": "exact numeric Float64 FH only; not commercial face, Float32, L16 or real-time rendering",
            "cold_receipt": context.proof[BUILD], "model": model, "runs": results}

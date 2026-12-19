"""【模块职责】独立解码并复算工坊无损分块 8K 快门证物。
【上游入口与下游输出】冷验收传入三张固定原创校准 PNG；只读返回像素与接缝核对结果。
【线程模型与不变量】不执行证物中的指令；PNG 尺寸先校验，按条带比较，限制输入总尺寸。
【安全修改指南（供人类与轻量 AI 阅读）】不接受游戏安装素材；场景或渲染器变更须重新独立核实校准参考。
"""

from contextlib import ExitStack
from hashlib import sha256
from pathlib import Path

from zenith_cold_audit import same
from zenith_cold_inputs import original, require


CODE = "GV-137"
ROOT = "clean/shutter/"
TRACE = ROOT + "runs.json"
GRIDS = ((512, 96), (727, 101), (337, 61))
PHOTOS = tuple(ROOT + f"grid-{width}-{band}.png" for width, band in GRIDS)
REPORTS = tuple(ROOT + f"grid-{width}-{band}.json" for width, band in GRIDS)
EVIDENCE = (TRACE, *PHOTOS, *REPORTS)
SOURCES = (
    "model_viewer_upgrade/p9_workshop.py",
    "model_viewer_upgrade/zenith_shutter.py",
    "zenith/optics/dense_motion.py",
    "zenith/optics/tiled_photo.py",
)
SIZE = (7680, 4320)
TOTAL_LIMIT = 17 * 1024 * 1024
REFERENCE_RGB = "97be4a8871445ee061654d7551b4aab230e3d77c96c533404a93859e42d816da"


def open_png(stack, path):
    from PIL import Image

    with Image.open(path, formats=("PNG",)) as probe:
        expected = ("PNG", "RGB", SIZE, 1)
        require((probe.format, probe.mode, probe.size, probe.n_frames) == expected, "not lossless RGB 8K")
        require("transparency" not in probe.info, "unexpected PNG transparency")
        probe.verify()
    frame = stack.enter_context(Image.open(path, formats=("PNG",)))
    frame.load()
    return frame


def boundaries():
    cols = {pos for width, _ in GRIDS for pos in range(width, SIZE[0], width)}
    rows = {SIZE[1] - pos for _, height in GRIDS for pos in range(height, SIZE[1], height)}
    return sorted(cols), sorted(rows)


def equal_seams(frames, boxes):
    for box in boxes:
        expected = frames[0].crop(box).tobytes()
        require(all(frame.crop(box).tobytes() == expected for frame in frames[1:]), "8K tile seam differs")


def compare(paths):
    require(len(paths) == 3 and len(set(paths)) == 3, "missing distinct 8K witness files")
    require(sum(path.stat().st_size for path in paths) <= TOTAL_LIMIT, "shutter evidence size limit")
    width, height = SIZE
    cols, rows = boundaries()
    with ExitStack() as stack:
        frames = [open_png(stack, path) for path in paths]
        equal_seams(frames, ((i - 1, 0, i + 1, height) for i in cols))
        equal_seams(frames, ((0, i - 1, width, i + 1) for i in rows))
        digest = sha256()
        for top in range(0, height, 32):
            box = (0, top, width, min(top + 32, height))
            data = frames[0].crop(box).tobytes()
            require(all(frame.crop(box).tobytes() == data for frame in frames[1:]), "8K non-seam pixels differ")
            digest.update(data)
    return {"verticalSeams": len(cols), "horizontalSeams": len(rows),
            "decodedBytesPerImage": width * height * 3, "rgbSha256": digest.hexdigest()}


def intervals(rows):
    require(type(rows) is list and len(rows) == 3, "expected three shutter processes")
    previous, pids = 0, set()
    for row, grid in zip(rows, GRIDS, strict=True):
        pid, start, end = row["pid"], row["start_ns"], row["end_ns"]
        require(row["grid"] == list(grid), "wrong shutter observation order")
        require(type(pid) is int and pid > 0 and pid not in pids, "wrong shutter process")
        require(type(start) is int and type(end) is int and end > start > previous, "invalid shutter window")
        require(row["exit"] == 0 and row["display"] == [], "not a successful headless render")
        previous = end
        pids.add(pid)
    return rows


def capture_window(context, outer):
    rows = intervals(context.read(TRACE)["runs"])
    require(outer["pid"] == rows[0]["pid"], "wrong binary export process")
    require(outer["start_ns"] <= rows[0]["start_ns"], "shutter began before verification window")
    require(rows[-1]["end_ns"] <= outer["end_ns"], "shutter ended after verification window")


def confirm_reports(context, rows, result):
    for row, filename, path, grid in zip(rows, REPORTS, PHOTOS, GRIDS, strict=True):
        report = context.read(filename)
        png = context.bound(path)
        require(same(row["image"], original(png)), "shutter output changed")
        require([report["width"], report["height"]] == list(SIZE), "wrong measured raster")
        require([report["tileWidth"], report["bandHeight"]] == list(grid), "wrong measured tile")
        require(report["subpixelGrid"] == [2, 2] and report["rgbSha256"] == result["rgbSha256"],
                "render log differs from independent image decode")


def evaluate(context):
    client = context.roots["client"]
    trace = context.read(TRACE)
    require(trace["source"] == context.source, "wrong shutter source epoch")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "wrong shutter verifier")
    for name in SOURCES:
        require(same(trace["inputs"][name], original(client / name)), "wrong shutter input source")
    rows = intervals(trace["runs"])
    result = compare([context.bound(path) for path in PHOTOS])
    require(result["rgbSha256"] == REFERENCE_RGB, "wrong original calibration image")
    confirm_reports(context, rows, result)
    times = [(row["end_ns"] - row["start_ns"]) / 1e9 for row in rows]
    return {**result, "seconds": times, "scope": "Linux software Workshop, not game materials or GPU capture"}

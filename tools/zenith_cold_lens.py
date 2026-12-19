"""【模块职责】独立复核 GV-135 的镜头焦平面与前景渗色，不认可截图说明或自报通过位。
【上游入口与下游输出】绑定生产镜头、原创夹具、Chromium 和三次真实像素读回，重算误差。
【线程模型与不变量】只读，证物哈希与进程区间必须一致；从不加载或执行证物里的代码。
【安全修改指南（供人类与轻量 AI 阅读）】此项仅是 Linux 工坊薄透镜，不代表物理相机、游戏或 D3D9。
"""
import argparse
from hashlib import sha256
import json
from pathlib import Path

from zenith_cold_inputs import digest, require


CODE = "GV-135"
ROOT = "optics/thin-lens/"
# Reviewed optical module variants. The second changes only Oklab; ThinLens source bytes and
# three real Chromium reads match the pinned optical calibration. Unknown modules still fail.
LENS_MODULE = "model_viewer_upgrade/zenith_optics.js"
LENS_MODULE_V2 = "8a0157d91ab58bc4999e32e33bd5cc0357f08175c2e4ae05e45105fa3edbc385"
# HDR 选项只在独立夜景启用；三次 Chromium 默认 D24 / RGBA8 原校准逐像素相同。
LENS_MODULE_V3 = "91f791e6a2b724b8d39d5093f56cd351ae31484c2db71e96e44de4429b9decc5"
SOURCES = {
    "model_viewer_upgrade/zenith_optics.js": "baf3d26927824a3d293064b51b4dbab0f5795616f1410b12238ac4d81e73b591",
    "tools/zenith_lens_webgl_fixture.html": "0268f2afb73defed8bd4348775782e1a88d190f10de23f5b3755eded5f7b95eb",
    "tools/zenith_lens_webgl_capture.py": "a2808c975038f5374e23902331b14c69152cb0849f2a008cf8ae4f1591c90f68",
}
RAW = ("1.json", "2.json", "3.json")
PIXELS = "67bd8767f99154a40c6eddf81a2442d501dcb24f14ab69797e79071efb668ea8"
EVIDENCE = tuple(ROOT + name for name in RAW)
ROUTES = {
    "/after.js": SOURCES["model_viewer_upgrade/zenith_optics.js"],
    "/fixture.html": SOURCES["tools/zenith_lens_webgl_fixture.html"],
    "/before.js": "a221dade0410a277a2bac594e963a2b42791f7ed9ad30f9042783e3ccc040d7b",
}
BROWSER = "0439941c32889526ea77360a5c9bce63ab008bf13244aed5fb0c775d373b7ef4"
FOCUS_PLANES = ("focus", "outerFocus", "distantFocus")
SHARP = [0, 0, 0, 0, 255, 255, 255, 255]
SURFACES = {"nearBlur": 8, "farBlur": 8, "flat": 169, "slope": 169, "oblique": 169}
BORDERS = {"stairs": 192, "thin": 48, "thinSteep": 48, "leftBorder": 48, "rightBorder": 48}


def rgb(row, name, count):
    pixels = row[name]
    require(isinstance(pixels, list) and len(pixels) == count, "unexpected probe dimensions: " + name)
    require(all(type(pixel) is int and 0 <= pixel <= 255 for pixel in pixels), "invalid RGB8 sample: " + name)
    return pixels


def depths(samples):
    require(samples["format"] == {"depthBits": 24, "redBits": 8}, "not D24/RGBA8")
    require(samples["dimensions"] == [512, 64] and samples["error"] == 0, "bad WebGL frame")
    require(samples["version"].startswith("WebGL 2.0") and "SwiftShader" in samples["renderer"], "wrong renderer")


def leakage(samples):
    results = {name: rgb(samples, name, count) for name, count in BORDERS.items()}
    # The black foreground is on the left for a forward step and on the right for a reverse step.
    results["edge"] = rgb(samples, "edge", 8)[:4]
    results["reverse"] = [255 - px for px in rgb(samples, "reverse", 8)[4:]]
    return {name: max(px) / 255 for name, px in results.items()}


def radius_in_pixels(distance, focus):
    focal_mm, sensor_mm, stop = 50, 36, 2.8
    distance_ratio = abs(focus - distance) / (distance * (focus - focal_mm))
    return focal_mm ** 2 / stop * distance_ratio * 512 / (2 * sensor_mm)


def focus_checks(before, after):
    radii = []
    for k, distance in zip(FOCUS_PLANES, (1050, 1080, 1360), strict=True):
        require(rgb(before, k, 8) == SHARP and rgb(after, k, 8) == SHARP, "focus plane lost detail: " + k)
        radii.append(radius_in_pixels(distance, distance))
    require(radii == [0.0] * 3, "in-focus radius is not zero")
    require(radius_in_pixels(1050, 1400) > 1 and radius_in_pixels(1080, 985) > 0.5, "no defocus control")
    return radii


def preserve(before, after):
    for name, length in SURFACES.items():
        a, b = rgb(before, name, length), rgb(after, name, length)
        require(a == b and any(16 < pixel < 240 for pixel in b), "planar blur lost: " + name)
    near_mix = rgb(after, "reverse", 8)[3]
    require(16 < near_mix < 90, "valid blurred foreground on the far side was lost")
    return near_mix


def measure(row, routes=ROUTES):
    verified_browser = row["chromium"] == "156.0.8078.149" and row["browser_sha256"] == BROWSER
    require(verified_browser, "wrong browser executable")
    require(row["sandbox"] is True and row["served_sha256"] == routes, "unbound browser inputs")
    before, after = (row["results"][side] for side in ("before", "after"))
    depths(before)
    depths(after)
    require(before["renderer"] == after["renderer"], "renderer changed across paired pictures")
    radii = focus_checks(before, after)
    old, new = leakage(before), leakage(after)
    require(all(err > .04 for err in old.values()), "old image did not resolve all tested edges")
    require(all(err < .005 for err in new.values()), "background bleed meets or exceeds 0.5 percent")
    foreground = preserve(before, after)
    return dict(focus_radii_px=radii, before=old, after=new, retained_foreground_blend=foreground)


def reviewed_inputs(module):
    expected = dict(SOURCES)
    options = (SOURCES[LENS_MODULE], LENS_MODULE_V2, LENS_MODULE_V3)
    require(module in options, "lens source changed: " + LENS_MODULE)
    expected[LENS_MODULE] = module
    return expected


def verify(client, files):
    require(set(files) == set(RAW), "incomplete thin-lens witness")
    expected_sources = reviewed_inputs(digest(client / LENS_MODULE))
    for name, expected in expected_sources.items():
        require(digest(client / name) == expected, "lens source changed: " + name)
    routes = {**ROUTES, "/after.js": expected_sources[LENS_MODULE]}
    previous, pids, results = 0, set(), []
    for name in RAW:
        path = files[name]
        require(path.stat().st_size < 32768, "wrong lens observation size: " + name)
        row = json.loads(path.read_bytes())
        pixels = json.dumps(row["results"], sort_keys=True, separators=(",", ":")).encode()
        require(sha256(pixels).hexdigest() == PIXELS, "pixels differ from independently reproduced raster")
        pid, start, end = row["pid"], row["start_ns"], row["end_ns"]
        require(type(pid) is int and pid > 0 and pid not in pids, "duplicated capture process")
        require(type(start) is int and type(end) is int and end > start > previous, "invalid capture interval")
        previous = end
        pids.add(pid)
        results.append(measure(row, routes))
    first = results[0]
    require(all(result == first for result in results), "lens raw measurements disagree across processes")
    return {"renderer": "sandbox Chromium WebGL2 SwiftShader", "scope": "offline production workshop",
            "edge_samples_per_process": sum(BORDERS.values()) + 8, "runs": results}


def capture_window(context, outer):
    rows = [context.read(ROOT + name) for name in RAW]
    require(outer["pid"] == rows[0]["pid"], "wrong lens process")
    require(outer["start_ns"] <= rows[0]["start_ns"], "lens began before verification window")
    require(rows[-1]["end_ns"] <= outer["end_ns"], "lens ended after verification window")


def recheck(context):
    bound = {name: context.bound(ROOT + name) for name in RAW}
    return verify(context.roots["client"], bound)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("client", type=Path)
    cli.add_argument("witness", type=Path)
    args = cli.parse_args()
    print(json.dumps(verify(args.client, {name: args.witness / name for name in RAW}), sort_keys=True))


if __name__ == "__main__":
    main()

"""【模块职责】在已冻结的工作树收集工坊相机的 GV-135 与 GV-137 两项实际冷验收证物。
【上游入口与下游输出】只用自有几何、预先验证的 Chromium 和固定旧对照，写第三方不可见的原始证物。
【线程模型与不变量】三个进程顺序运行，各自新入口和临时目录；验证不执行证物里的任何命令。
【安全修改指南（供人类与轻量 AI 阅读）】保留异常的原始日志；不能把软件渲染称为游戏或 Windows 真机。
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
from time import time_ns

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import read_catalog
from zenith_cold_inputs import digest, original, require
from zenith_cold_matrix import Context
import zenith_cold_lens as lens
from zenith_cold_run import write
import zenith_cold_shutter as shutter


BUILD = "clean/build.json"
HEADLESS_KEYS = ("DISPLAY", "WAYLAND_DISPLAY", "MIR_SOCKET", "XAUTHORITY")


def run(arguments, output, env):
    with output.open("xb") as out, output.with_suffix(".stderr").open("xb") as err:
        start = time_ns()
        process = subprocess.Popen(arguments, stdout=out, stderr=err, env=env)
        try:
            code = process.wait(timeout=180)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=10)
            raise
    return dict(pid=process.pid, start_ns=start, end_ns=time_ns(), exit=code)


def record_lens(context, opts, env):
    path = context.base / lens.ROOT
    path.mkdir(mode=0o700, parents=True)
    cli = context.roots["client"] / "tools/zenith_lens_webgl_capture.py"
    rows = []
    for leaf in lens.RAW:
        target = path / leaf
        command = [sys.executable, "-B", cli, "--chromium", opts.chromium, "--before", opts.before]
        row = run(command, target, env)
        require(row["exit"] == 0, "thin lens capture failed")
        pixels = json.loads(target.read_bytes())
        require(row["pid"] == pixels["pid"] and row["start_ns"] <= pixels["start_ns"], "lens process mismatch")
        require(row["end_ns"] >= pixels["end_ns"], "lens process ended outside the observation")
        rows.append(pixels)
    return rows


def record_shutter(context, env):
    path = context.base / shutter.ROOT
    path.mkdir(mode=0o700, parents=True)
    client = context.roots["client"]
    entry = client / "model_viewer_upgrade/p9_workshop.py"
    rows = []
    for width, band in shutter.GRIDS:
        target = path / f"grid-{width}-{band}.png"
        command = [sys.executable, "-B", entry, "--photo8k", target, "--photo-tile", str(width),
                   "--photo-band", str(band), "--photo-calibration"]
        row = run(command, target.with_suffix(".json"), env)
        require(row["exit"] == 0, "isolated shutter render failed")
        row.update(grid=[width, band], display=[key for key in HEADLESS_KEYS if key in env], image=original(target))
        rows.append(row)
    inputs = {name: original(client / name) for name in shutter.SOURCES}
    write(context.base / shutter.TRACE, dict(runs=rows, source=context.source, inputs=inputs,
                                              verifier=original(Path(shutter.__file__).resolve())))
    return rows


def check(context, module, rows, spec, build):
    raw = bind(context.base, module.EVIDENCE)
    locality = Context(context.base, context.roots, raw, context.source, {})
    if module is lens:
        values = lens.recheck(locality)
    else:
        values = shutter.evaluate(locality)
    number = module.CODE
    contract = read_catalog(spec)["rows"][number]
    result = dict(name=number, contract=contract["sha256"], source=context.source, build=build, exit=0,
                  measured=True, pid=rows[0]["pid"], start_ns=rows[0]["start_ns"], end_ns=rows[-1]["end_ns"],
                  evidence_hashes=raw, values=values)
    write(context.base / "clean/checks" / (number + ".json"), result)


def options():
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "spec", "evidence", "chromium", "before"):
        cli.add_argument("--" + name, required=True, type=Path)
    return cli.parse_args()


def main():
    args = options()
    roots = {side: getattr(args, side).resolve(strict=True) for side in ("server", "client")}
    base = args.evidence.resolve(strict=True)
    env = {key: value for key, value in os.environ.items() if key not in HEADLESS_KEYS}
    env.update(OPENBLAS_NUM_THREADS="1")
    source = {side: fingerprint(path) for side, path in roots.items()}
    build = json.loads((base / BUILD).read_bytes())
    require(source == build["source"], "cold mirror does not match build")
    context = Context(base, roots, {}, source, {})
    stamp = digest(base / BUILD)
    check(context, lens, record_lens(context, args, env), args.spec, stamp)
    check(context, shutter, record_shutter(context, env), args.spec, stamp)
    require(source == {side: fingerprint(path) for side, path in roots.items()}, "source changed during capture")
    print(json.dumps({"captured": [lens.CODE, shutter.CODE], "build": stamp}, sort_keys=True))


if __name__ == "__main__":
    main()

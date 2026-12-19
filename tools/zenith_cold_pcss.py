"""【模块职责】在固定软件渲染见证上独立重算 GV-110 的接触硬化与纹素锁定。
【上游入口与下游输出】读取原始浮点深度和像素，不执行证物、不写资产。
【线程模型与不变量】单线程；全部读回和实际实现按摘要绑定，只覆盖程序化正交光场。
【安全修改指南（供人类与轻量 AI 阅读）】此结果不包含游戏级联、商用素材、D3D9 或真实显卡。
"""
import argparse
import json
from math import cos, sin, sqrt
from pathlib import Path

from zenith_cold_inputs import digest, require


ROOT = "optics/pcss/"
SHADER = "837947a7a1a006fee4e835575b9d83e438a5beaca146c9fd28b101153afa8ce4"
SOURCES = {
    "tools/zenith_optics_shadow.py": "b51e53bc750963760089c3223195e37adc6f1078d2f777aaef3f5d93ecbb7a73",
    "zenith/optics/contracts.py": "20b78e345a346faf38bd0ec7cc5170543e5b9b4af86f60ecf2b3b8f6316153a3",
    "zenith/optics/egl32.py": "fe67d244d17a295560c4afb49d4f85a2fd08b96a25c4d734b668b907f531e281",
    "zenith/optics/gles_pixels.py": "f05145b9f243d964eaf27b9f2a30651cb65902e91d0e9f155657f5c521b232c5",
    "zenith/optics/optics_math.hlsl": "18ee587f8cc4721f97bec37d27acfadde452cb66e98f0893df8633afa7d8aec8",
    "zenith/optics/shadow_math.hlsl": "081709070a8647a810550b3f1c9d3d50f00f6297c939cdd41f7ed88c69893dfe",
    "zenith/optics/shadow_pixels.hlsl": "7c6699b99c6e552bf5881335cdb9e0be2857998e44ed8cd86330d9cc29132da1",
    "zenith/optics/temporal_reference.py": "311d0b4cc55fd6f4017ecc12f007b678f3679a74cc897c6a393580dfbc3b350b"
}
# This revision changes temporal fragment statistics, not the rgba adapter imported by PCSS.
# All six old/new llvmpipe captures kept the identical pinned raw NPZ.
TEMPORAL = "zenith/optics/temporal_reference.py"
TEMPORAL_CENTERED = "994570c09cfed96955a4ab5dba794be5a405b085965f6d38b5e41bae4690f0c0"
PINNED = {
    "1/arrays.npz": "7cb26f0ce4174d08618d61d1f51a19b7998531a1ca6c25654ae4fc716590a3e0",
    "1/result.json": "a27357a17ebb793aa2d074635b08ac8fb579e8d770581b50a006e6960e9b6751",
    "2/arrays.npz": "7cb26f0ce4174d08618d61d1f51a19b7998531a1ca6c25654ae4fc716590a3e0",
    "2/result.json": "1af852988a86441c90b9225d2a3939b63bce6f8867fdff869b0acd0994ca7ac3",
    "3/arrays.npz": "7cb26f0ce4174d08618d61d1f51a19b7998531a1ca6c25654ae4fc716590a3e0",
    "3/result.json": "831327817730f5b4528ec283ed7c6e4abbea01545bed38c044060b301a0c0789",
    "capture.py": "8a8c9b14b555cdfef7d53536350b672a395132637973ba34bbb88752a4e480b9"
}
EVIDENCE = tuple(ROOT + name for name in PINNED)


def tap(np, depth, positions, offsets, scale):
    coords = positions[..., None, :2] + scale[..., None, None] * offsets
    index = np.clip(np.floor(coords).astype(int), 0, 127)
    return depth[index[..., 1], index[..., 0]]


def oracle(np, depth, positions):
    offsets = []
    for i in range(32):
        distance = sqrt((i + .5) / 32)
        theta = 2.399963229728653 * i + .356
        offsets.append([distance * cos(theta), distance * sin(theta)])
    offsets = np.asarray(offsets)
    cutoff = positions[..., 2, None] - .001
    searched = tap(np, depth, positions, offsets, np.asarray(8.0))
    blockers = (searched > 0) & (searched < cutoff)
    count = np.count_nonzero(blockers, axis=-1)
    contacts = count > 0
    avg = np.sum(np.where(blockers, searched, 0), axis=-1) / np.maximum(count, 1)
    radius = np.where(contacts, (positions[..., 2] - avg) / np.where(contacts, avg, 1), 0)
    queried = tap(np, depth, positions, offsets, radius / .125)
    lit = np.mean((queried <= 0) | (queried >= cutoff), axis=-1)
    return np.stack([np.where(contacts, lit, 1), radius, avg, count], axis=-1)


def measure(np, file):
    with np.load(file, allow_pickle=False) as raw:
        depth, positions = raw["depth"], raw["markers"]
        draws = {name: raw[name] for name in ("actual", "fixed", "loose", "empty")}
    require(depth.shape == (128, 128) and positions.shape == (22, 64, 4), "wrong PCSS sampling domain")
    require(positions.dtype == depth.dtype == np.dtype("<f4"), "wrong PCSS input format")
    for pixels in draws.values():
        require(pixels.shape == (22, 64, 2, 4) and pixels.dtype == np.dtype("<f4"), "wrong readback")
        require(np.isfinite(pixels).all(), "nonfinite PCSS results")
    actual = draws["actual"]
    rgba = actual[..., 0, :]
    reference = oracle(np, depth, positions.astype(float))
    error = float(np.max(np.abs(rgba - reference)))
    require(error < 1e-6, "PCSS sample mismatch")
    lane = rgba[:, 32, 1]
    require(np.all(lane[:2] == 0) and np.all(np.diff(lane[1:]) > 0), "PCSS penumbra not monotonic")
    anchor = np.floor(positions[..., :2] - 64 + .5) * .125
    require(np.array_equal(actual[..., 1, :2], anchor) and np.all(actual[..., 1, 2] == 0), "shadow swim")
    unsnapped = float(draws["loose"][..., 1, 2].min())
    fixed = int(np.count_nonzero(draws["fixed"][..., 0, 0] != rgba[..., 0]))
    require(unsnapped > .08 and fixed > 100, "missing PCSS negative controls")
    require(np.all(draws["empty"][..., 0, :] == [1, 0, 0, 0]), "empty blocker was not illuminated")
    partial = (rgba[..., 0] > 0) & (rgba[..., 0] < 1)
    near, far = int(partial[2].sum()), int(partial[-1].sum())
    require(near == 0 and far > near, "no rendered contact hardening")
    return dict(error=error, radii=lane.tolist(), near_partial=near, far_partial=far, fixed_wrong=fixed,
                unsnapped_drift=unsnapped, snapped_drift=0.0)


def verify(client, files):
    try:
        import numpy as np
    except ImportError as error:
        raise ValueError("GV-110 requires NumPy") from error
    require(set(files) == set(PINNED), "incomplete PCSS witness")
    for name, expected in PINNED.items():
        require(files[name].stat().st_size < 1 << 20 and digest(files[name]) == expected, "wrong PCSS evidence")
    for name, expected in SOURCES.items():
        observed = digest(client / name)
        if name == TEMPORAL and observed == TEMPORAL_CENTERED:
            continue
        require(observed == expected, "PCSS source changed: " + name)
    pids, values = set(), []
    for index in (1, 2, 3):
        row = json.loads(files[f"{index}/result.json"].read_bytes())
        pid = row["pid"]
        require(type(pid) is int and pid > 0 and pid not in pids, "wrong PCSS process")
        require(row["shader_sha256"] == SHADER and "llvmpipe" in row["renderer"], "wrong PCSS backend")
        pids.add(pid)
        values.append(measure(np, files[f"{index}/arrays.npz"]))
    return {"runs": values, "renderer": "llvmpipe", "scope": "software orthographic contact shadow"}


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    result = verify(context.roots["client"], files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed PCSS evidence")
    return result


def main():
    cli = argparse.ArgumentParser(description="Recompute GV-110 from captured software shadow renders")
    cli.add_argument("client", type=Path)
    cli.add_argument("witness", type=Path)
    args = cli.parse_args()
    print(json.dumps(verify(args.client, {name: args.witness / name for name in PINNED}), sort_keys=True))


if __name__ == "__main__":
    main()

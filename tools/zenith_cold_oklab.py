"""【模块职责】重算 EO-10 的原始排序耦合、独立逆矩阵及 GLSL 软件读回。
【上游入口与下游输出】矩阵读固定私有见证，输出误差和负控，不运行见证或写源码。
【线程模型与不变量】单线程；固定实现摘要与原始读回绑定，未知来源绝不计作本轮。
【安全修改指南（供人类与轻量 AI 阅读）】新路径须重采软件证据；不是游戏/硬件画质验证。
"""
import argparse
from hashlib import sha256
from itertools import permutations
import json
from pathlib import Path
import re

from zenith_cold_inputs import digest, require


ROOT = "optics/oklab/"
SEEDS = (47, 127, 443)
RENDERER = "llvmpipe (LLVM 19.1.7, 256 bits)"
M1 = (
    (.4122214708, .5363325363, .0514459929),
    (.2119034982, .6806995451, .1073969566),
    (.0883024619, .2817188376, .6299787005),
)
M2 = (
    (.2104542553, .7936177850, -.0040720468),
    (1.9779984951, -2.4285922050, .4505937099),
    (.0259040371, .7827717662, -.8086757660),
)
VERTEX_SHADER = "af1370ec3f68668ab343c6273f4da2a32d141d5cf45709d07acb09f5f22b284e"
SOURCES = {
    "model_viewer_upgrade/zenith_optics.js": "baf3d26927824a3d293064b51b4dbab0f5795616f1410b12238ac4d81e73b591",
    "model_viewer_upgrade/zenith_view.js": "40239fc50ce0c2bb81d7448961f51eb85a314d7cf0cf26421c5346b21cd635c6",
    "model_viewer_upgrade/zenith.html": "20f1df96b317aabda17a026ec009654efee475d13365333142cb832305743633",
}
PINNED = {
    "js-127.json": "fa4bf96fe29c48e75af6668c5737b7380ada66b23e5f8b208642c22e55f46c78",
    "js-443.json": "cc4b973091c06334acf4fe9bf1cb3704465ebd87197919e0a50cbd90597a6ba3",
    "js-47.json": "4c614a098018898c1bfdf267cafb4537f7f55f34ca7a16d8e1061dce7efd96ae",
    "gles-127.json": "348314edc3027bf59653fd30c1d5e56d456cfa50a1134196cc3c8fa0243b8156",
    "gles-443.json": "3e56d5502def6d1357b797690da900dfc1ed1176d93fe1db27d173705787ad0a",
    "gles-47.json": "0b72db34fa2740daf80a3ff1b56d54b837d6174ef0497be116718ebb48ea5212",
    "gles-127.npz": "b8e8b1fbb81e4ccf53d3cfe50ae834e806e4f10f941772baf3457b22951c1ddc",
    "gles-443.npz": "8c619fe112368f5230c731bb36cc59b559177197a0ef1e6efbf1d6cd4fe97f7b",
    "gles-47.npz": "cff6f743e7f75328f06a99d5812e2db30cca400844e00932173327c0e4367781",
    "sample.mjs": "5a2b63a1dbe3391ade52a39bab35ca3d97f7f0e6d916c913eedf0d1fd9d5348d",
    "gles.py": "cc371658c1ccaba47a8d58a49ce8ed9f59fdb95375f659332d5f2b64ed86f88b",
}
EVIDENCE = tuple(ROOT + name for name in PINNED)


def err(np, a, b):
    result = float(np.max(np.abs(np.asarray(a) - np.asarray(b))))
    require(np.isfinite(result), "nonfinite Oklab error")
    return result


def lab(np, rgb):
    return np.cbrt(np.asarray(rgb) @ np.transpose(M1)) @ np.transpose(M2)


def check_sources(client):
    for name, expected in SOURCES.items():
        require(digest(client / name) == expected, "Oklab production source changed")
    code = (client / "model_viewer_upgrade/zenith_optics.js").read_text()
    snippets = re.findall(r"export const OKLAB_SHADER = `([^\x60]+)`;", code)
    require(len(snippets) == 1, "missing Oklab shader")
    require(sha256(snippets[0].encode()).hexdigest() == VERTEX_SHADER, "wrong Oklab shader")
    return snippets[0]


def sliced(np, left, right, row):
    axis = np.asarray(row["axis"])
    require(axis.shape == (3,) and abs(np.linalg.norm(axis) - 1) < 2e-15, "wrong slice axis")
    start_value, end_value = left @ axis, right @ axis
    start = np.argsort(start_value, kind="stable")
    end = np.argsort(end_value, kind="stable")
    require([item["index"] for item in row["start"]] == list(start), "wrong source order")
    require([item["index"] for item in row["end"]] == list(end), "wrong destination order")
    require(err(np, [item["sample"] for item in row["start"]], start_value[start]) < 3e-15, "source projection")
    require(err(np, [item["sample"] for item in row["end"]], end_value[end]) < 3e-15, "target projection")
    optimum = min(float(np.square(start_value - end_value[list(order)]).sum()) for order in permutations(range(3)))
    displacement = end_value[end] - start_value[start]
    mismatch = abs(float(np.square(displacement).sum()) - optimum)
    negative_gap = float(np.square(start_value - end_value).sum()) - optimum
    return axis, start, displacement, mismatch, negative_gap


def transport(np, mixture):
    require(mixture["identity"] == mixture["a"], "zero transport changed original palette")
    left, right = lab(np, mixture["a"]), lab(np, mixture["b"])
    require(left.shape == right.shape == (3, 3), "wrong palette domain")
    amount = mixture["amount"]
    require(0 < amount < 1 and len(mixture["slices"]) == 13, "wrong sliced palette")
    expected = left.copy()
    gram = np.zeros((3, 3))
    optimal, negative = 0.0, 0.0
    for row in mixture["slices"]:
        axis, start, displacement, mismatch, gap = sliced(np, left, right, row)
        gram += np.outer(axis, axis)
        expected[start] += (displacement * amount * (3 / 13))[:, None] * axis
        optimal = max(optimal, mismatch)
        negative = max(negative, gap)
    require(err(np, gram, np.eye(3) * (13 / 3)) < 2e-15, "incomplete projection frame")
    recovered = np.power(expected @ np.linalg.inv(M2).T, 3) @ np.linalg.inv(M1).T
    return err(np, np.clip(recovered, 0, 1), mixture["output"]), optimal, negative


def shader_check(np, files, seed, rgb, reference, expected_shader=VERTEX_SHADER):
    receipt = json.loads(files[f"gles-{seed}.json"].read_bytes())
    require(receipt["renderer"] == RENDERER and receipt["sha256"] == expected_shader, "wrong software Shader")
    require(type(receipt["pid"]) is int and receipt["pid"] > 0, "wrong GLES process")
    with np.load(files[f"gles-{seed}.npz"], allow_pickle=False) as bundle:
        floats = bundle["floats"]
        shader_lab = bundle["shader_lab"]
        shader_back = bundle["shader_back"]
    for array in (floats, shader_lab, shader_back):
        require(array.dtype == np.dtype("<f4") and array.shape == rgb.shape, "wrong readback shape")
    require(np.array_equal(floats, rgb.astype("<f4")), "wrong real GPU upload input")
    forward = err(np, shader_lab, reference)
    inverse = err(np, shader_back, rgb)
    require(forward < 1e-6 and inverse < 3e-6, "GLES Oklab error")
    return receipt["pid"], forward, inverse


def read_run(np, files, seed, shader, expected_shader=VERTEX_SHADER):
    row = json.loads(files[f"js-{seed}.json"].read_bytes())
    require(row["seed"] == seed and row["shader"] == shader, "wrong JS source capture")
    require(type(row["pid"]) is int and row["pid"] > 0, "wrong JS process")
    rgb = np.asarray(row["rgb"])
    require(rgb.shape == (1541, 3) and len(row["mixtures"]) == 64, "wrong color count")
    require(np.min(rgb) >= 0 and np.max(rgb) <= 1, "invalid linear color")
    expected = lab(np, rgb)
    fwd = err(np, row["labs"], expected)
    rev = err(np, row["inverse"], rgb)
    require(fwd < 3e-15 and rev < 3e-7, "Oklab reference error")
    moves, residuals, gaps = zip(*(transport(np, mixture) for mixture in row["mixtures"]))
    require(max(moves) < 3e-7 and max(residuals) < 1e-14 and max(gaps) > .01, "sliced palette controls failed")
    pid, gs_forward, gs_inverse = shader_check(np, files, seed, rgb, expected, expected_shader)
    return (row["pid"], pid), {
        "points": len(rgb), "slices": 64 * 13, "js_forward": fwd, "js_inverse": rev,
        "shader_forward": gs_forward, "shader_inverse": gs_inverse,
        "reconstruction": max(moves), "sliced_optimum": max(residuals), "negative_gap": max(gaps),
    }


def verify(client, files):
    try:
        import numpy as np
    except ImportError as error:
        raise ValueError("EO-10 requires NumPy") from error
    require(set(files) == set(PINNED), "incomplete Oklab witness")
    for name, expected in PINNED.items():
        path = files[name]
        require(path.is_file() and path.stat().st_size < 8 << 20, "invalid Oklab input size")
        require(digest(path) == expected, "wrong Oklab evidence: " + name)
    shader = check_sources(client)
    results = [read_run(np, files, seed, shader) for seed in SEEDS]
    for column in (0, 1):
        require(len({pids[column] for pids, _ in results}) == 3, "no independent Oklab runs")
    return {"shader_sha256": VERTEX_SHADER, "software_renderer": RENDERER, "runs": [row for _, row in results]}


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    outcome = verify(context.roots["client"], files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed during Oklab proof")
    return outcome


def main():
    cli = argparse.ArgumentParser(description="Independently recompute EO-10 Oklab and sliced transport")
    cli.add_argument("client", type=Path)
    cli.add_argument("witness", type=Path)
    args = cli.parse_args()
    files = {name: args.witness / name for name in PINNED}
    print(json.dumps(verify(args.client, files), sort_keys=True))


if __name__ == "__main__":
    main()

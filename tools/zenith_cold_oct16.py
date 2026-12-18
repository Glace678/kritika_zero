"""【模块职责】独立冷算 EO-06：正式客户端编码器与 GLSL 软件顶点读回的角误差。
【上游入口与下游输出】读取冻结的三组输入、SNORM16 和读回，不执行回执或编译器。
【线程模型与不变量】顺序只读；九个私有证物固定摘要，解析等面积分布与量化独立对比。
【安全修改指南（供人类与轻量 AI 阅读）】新采集须重新审核原始证物与源码，只能证明此算法。
"""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re

from zenith_cold_inputs import digest, require


ROOT = "geometry/oct16/"
SHA = "2afc0402ef554dead93027c372c9e5a766f9e7ac"
ENCODER = "zenith/mesh/oct.py"
VIEW = "model_viewer_upgrade/zenith_view.js"
SOURCES = {
    ENCODER: "23d670b692a0f92d65fbf78a2dbc6685605ba053fd4e939a16a3c3dd995a30f7",
    VIEW: "db862f03a0750ce1a0d52cdf4bb5e2576d7c2b1769d53083be18bbcf459dd991",
}
SHADER = "81b57f5d1a22b2cac7b5a4127a32f44b93939b4234f85e6dcb2c7c3cfd326e42"
RENDERER = "llvmpipe (LLVM 19.1.7, 256 bits)"
RUNS = (34855, 68412, 99727)
PINNED = {
    "check.py": "2f8235076b57e456d5580b2f998bf5c5c083a2a1c1157a72fa91ce515454249a",
    "client-sha.txt": "2558c49d1e307f24b04098b6788f0a045552f72d1cdecc88cb026594ce1f11d8",
    "sources.sha256": "86011e39354f585074821d507884b70837c3a5dc329073de366ffa483fd516a9",
    "34855/arrays.npz": "34a35518b5e0f55cabead0c4090aad9fcd1ce16c0b3bc8cec8ff466a42596e03",
    "68412/arrays.npz": "caf44f145535a30d53e25b912cb7782351f5f2daf622b7078dc353eb991b6764",
    "99727/arrays.npz": "1d1c517b153f72ab3e155b808c99e85f4df346068bd2d0eed030043cfa7964ae",
    "34855/result.json": "eea28e879832acdfd11edfb1724a7a8c108220dd32e2824335c3119f883da4ba",
    "68412/result.json": "2b5f1ce06c291de5ea86499cd0496ffeeae3f693ebfcef064acd812de3d73077",
    "99727/result.json": "387a0766b84a877fdf30fbf1ca85c355f83b80177f159104e3340290a4cebaac",
}
EVIDENCE = tuple(ROOT + name for name in PINNED)


def check_sources(client, files):
    require(files["client-sha.txt"].read_text().strip() == SHA, "wrong captured client tree")
    for name, expected in SOURCES.items():
        require(digest(client / name) == expected, "Oct16 client source changed")
    js = (client / VIEW).read_text()
    snippets = re.findall(r"vec3 octDirection\(vec2 code\) \{[^}]+\}", js)
    require(len(snippets) == 1 and sha256(snippets[0].encode()).hexdigest() == SHADER, "Oct16 shader changed")
    require("octDirection(outlineCode)" in js, "Oct16 shader is not wired")
    require("new Int16Array(mesh.oct), 2, gl.SHORT, true" in js, "Oct16 vertex format changed")


def angles(np, expected, decoded):
    require(np.isfinite(decoded).all(), "nonfinite shader output")
    lengths = np.linalg.norm(decoded, axis=1)
    require(np.max(np.abs(lengths - 1)) < 2e-6, "non-unit shader output")
    cross = np.linalg.norm(np.cross(expected, decoded), axis=1)
    dot = np.einsum("ij,ij->i", expected, decoded)
    return np.rad2deg(np.arctan2(cross, dot))


def reference(np, seed):
    n = 100000
    row = np.arange(n)
    height = (n - 2 * row - 1) / n
    phase = np.random.default_rng(seed).uniform()
    azimuth = np.remainder(row * ((np.sqrt(5) - 1) / 2) + phase, 1) * (2 * np.pi)
    radius = np.sqrt(1 - height**2)
    sphere = np.stack((radius * np.cos(azimuth), radius * np.sin(azimuth), height), axis=1)
    phi = np.arange(32) * (2 * np.pi / 32)
    axes = np.concatenate((np.eye(3), -np.eye(3)))
    edge = []
    for height_offset in (0, 1e-7, -1e-7):
        edge.extend((np.cos(angle), np.sin(angle), height_offset) for angle in phi)
    return np.concatenate((sphere, axes, edge))


def codes(np, directions):
    x, y, z = directions.T / np.abs(directions).sum(axis=1)
    fold = z < 0
    first = np.where(fold, (1 - np.abs(y)) * np.where(x < 0, -1, 1), x)
    second = np.where(fold, (1 - np.abs(x)) * np.where(y < 0, -1, 1), y)
    return np.rint(np.stack((first, second), axis=1) * 32767).astype("<i2")


def read_run(np, files, seed):
    process = json.loads(files[f"{seed}/result.json"].read_bytes())
    require(process["seed"] == seed and type(process["pid"]) is int and process["pid"] > 0, "wrong process")
    require(process["renderer"] == RENDERER and process["productionShaderSha256"] == SHADER, "wrong shader run")
    with np.load(files[f"{seed}/arrays.npz"], allow_pickle=False) as arrays:
        expected = reference(np, seed)
        inputs = arrays["directions"]
        require(inputs.dtype == np.dtype("<f8") and inputs.shape == (100102, 3), "wrong direction domain")
        require(np.max(np.abs(inputs - expected)) < 1e-12, "wrong analytic directions")
        pairs = arrays["pairs"]
        require(pairs.dtype == np.dtype("<i2") and np.array_equal(pairs, codes(np, expected)), "wrong encoder")
        coarse = np.rint(np.rint(pairs.astype(float) * (127 / 32767)) * (32767 / 127)).astype("<i2")
        require(np.array_equal(coarse, arrays["coarse"]), "wrong negative code")
        decoded, negative = arrays["decoded"], arrays["negative"]
        for array in (decoded, negative):
            require(array.dtype == np.dtype("<f4") and array.shape == inputs.shape, "wrong shader readback shape")
        require(sha256(decoded.tobytes()).hexdigest() == process["digest"], "wrong vertex readback")
    err = angles(np, expected, decoded)
    bad = float(angles(np, expected, negative).max())
    worst = float(err.max())
    require(worst < 0.045 < bad, "Oct16 threshold or negative control failed")
    lower = expected[:100000, 2] < 0
    return process["pid"], {
        "equal_area": 100000, "boundary": 102, "lower": int(lower.sum()),
        "max_degrees": worst, "boundary_max_degrees": float(err[100000:].max()),
        "lower_max_degrees": float(err[:100000][lower].max()), "negative_max_degrees": bad,
    }


def verify(client, files):
    try:
        import numpy as np
    except ImportError as error:
        raise ValueError("EO-06 requires NumPy") from error
    require(set(files) == set(PINNED), "incomplete Oct16 witness")
    for name, expected in PINNED.items():
        path = files[name]
        require(path.is_file() and path.stat().st_size <= 8 << 20, "invalid Oct16 evidence file")
        require(digest(path) == expected, "wrong Oct16 evidence: " + name)
    check_sources(client, files)
    results = [read_run(np, files, seed) for seed in RUNS]
    require(len({pid for pid, _ in results}) == 3, "no independent Oct16 processes")
    return {
        "software_renderer": RENDERER, "frozen_client_tree": SHA, "shader_sha256": SHADER,
        "runs": [row for _, row in results],
    }


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    result = verify(context.roots["client"], files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed during Oct16 proof")
    return result


def main():
    cli = argparse.ArgumentParser(description="Recompute sealed EO-06 Oct16 software vertex evidence")
    cli.add_argument("client", type=Path)
    cli.add_argument("witness", type=Path)
    args = cli.parse_args()
    files = {name: args.witness / name for name in PINNED}
    print(json.dumps(verify(args.client, files), sort_keys=True))


if __name__ == "__main__":
    main()
